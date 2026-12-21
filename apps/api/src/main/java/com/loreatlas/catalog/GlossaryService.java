package com.loreatlas.catalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly=true, isolation=Isolation.READ_COMMITTED)
public class GlossaryService {
    public record Term(String id, String original, List<String> aliases, String translation,
                       String universe, String faction, String workId, List<String> sourceIds, String status) {}
    public record Publication(String version, List<Term> terms) {}
    public record Preference(String baseVersion, List<String> preferredIds) {}
    public record Snapshot(String version, String baseVersion, List<Term> terms, List<String> preferredIds) {}
    public record SourceId(Integer spineIndex, Integer blockId) {}
    public record Lookup(String glossaryVersion, List<SourceId> sourceIds) {}
    public record TermMatch(SourceId sourceId, int start, int end, String status,
                            String translation, List<String> termIds) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DocumentContentService documents;
    private final DocumentCipher cipher;

    public GlossaryService(JdbcTemplate db, ObjectMapper json, DocumentContentService documents,DocumentCipher cipher) {
        this.cipher=cipher;
        this.db=db;
        this.json=json;
        this.documents=documents;
    }

    private static void check(boolean valid) {
        if (!valid) throw ApiException.invalid("Invalid glossary request");
    }

    private static boolean slug(String value) {
        return value!=null && value.matches("[a-z0-9][a-z0-9-]{0,119}");
    }

    private static boolean label(String value) {
        return value!=null && !value.isBlank() && value.length()<=120 && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl);
    }

    private String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (JsonProcessingException e) { throw ApiException.invalid("Invalid glossary data"); }
    }

    public Snapshot read(String actor,String version) {
        check(slug(version));
        var snapshots=db.query("""
            SELECT g.base_version,g.payload,base.payload AS parent,i.encrypted_terms
            FROM glossary_versions g LEFT JOIN glossary_versions base ON base.version_id=g.base_version
            LEFT JOIN glossary_imports i ON i.version_id=g.version_id
            WHERE g.version_id=? AND (g.owner_account_id IS NULL OR g.owner_account_id=?)
            """,(rs,n)->{
                String base=rs.getString("base_version");
                try {
                    var encrypted=rs.getBytes("encrypted_terms");
                    if (encrypted!=null) {
                        byte[] bytes=cipher.decrypt(encrypted,"personal-v1:"+actor+":"+version);
                        return json.readValue(bytes,Snapshot.class);
                    }
                    var terms=List.of(json.readValue(rs.getString(base==null?"payload":"parent"),Term[].class));
                    List<String> choices=base==null ? List.of() : List.of(json.readValue(rs.getString("payload"),String[].class));
                    return new Snapshot(version,base,terms,choices);
                } catch (IOException e) { throw new IllegalStateException("Invalid stored glossary"); }
            },version,actor);
        if (snapshots.isEmpty()) throw new ApiException(404,"GLOSSARY_NOT_FOUND","Glossary unavailable");
        return snapshots.getFirst();
    }

    @Transactional
    public Snapshot publish(Publication input) {
        check(slug(input.version) && !input.version.startsWith("personal-")
                && input.terms!=null && !input.terms.isEmpty() && input.terms.size()<=256);
        db.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE",Integer.class);
        Set<String> ids=new HashSet<>(), evidence=new HashSet<>();
        for (var t:input.terms) {
            check(t!=null && slug(t.id) && ids.add(t.id) && label(t.original) && label(t.translation)
                    && ("working".equals(t.status) || "reviewed".equals(t.status))
                    && (t.faction==null || slug(t.faction))
                    && (t.universe==null || Set.of("30k","40k","aos","fantasy").contains(t.universe))
                    && t.aliases!=null && t.aliases.size()<=12 && t.aliases.stream().allMatch(GlossaryService::label)
                    && new HashSet<>(t.aliases).size()==t.aliases.size()
                    && t.sourceIds!=null && !t.sourceIds.isEmpty() && t.sourceIds.size()<=16
                    && t.sourceIds.stream().allMatch(GlossaryService::slug)
                    && new HashSet<>(t.sourceIds).size()==t.sourceIds.size());
            if (t.workId!=null) check(slug(t.workId) && t.universe!=null && db.queryForObject(
                    "SELECT COUNT(*) FROM works WHERE id=? AND category=?",Integer.class,t.workId,t.universe)==1);
            evidence.addAll(t.sourceIds);
        }
        check(evidence.size()<=256);
        for (var source:evidence) check(db.queryForObject(
                "SELECT COUNT(*) FROM sources WHERE id=? AND metadata_allowed=TRUE",Integer.class,source)==1);
        try {
            db.update("INSERT INTO glossary_versions(version_id,payload) VALUES(?,?)",input.version,encode(input.terms));
        } catch (DuplicateKeyException e) {
            throw new ApiException(409,"GLOSSARY_EXISTS","Published versions cannot be replaced");
        }
        return read(null,input.version);
    }

    @Transactional
    public Snapshot prefer(String actor, Preference input) {
        check(actor!=null && input.preferredIds!=null && !input.preferredIds.isEmpty() && input.preferredIds.size()<=64
                && input.preferredIds.stream().allMatch(GlossaryService::slug));
        var base=read(actor,input.baseVersion);
        var ordered=new TreeSet<>(input.preferredIds);
        check(ordered.size()==input.preferredIds.size()
                && base.terms.stream().map(Term::id).toList().containsAll(ordered));
        if (base.preferredIds.equals(List.copyOf(ordered))) return base;
        if (base.baseVersion!=null)
            return saveImport(actor,base,base.terms,List.copyOf(ordered));
        String payload=encode(ordered);
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",String.class,actor);
        var existing=db.queryForList("""
                SELECT version_id FROM glossary_versions WHERE owner_account_id=? AND base_version=? AND payload=?
                """,String.class,actor,input.baseVersion,payload);
        if (!existing.isEmpty()) return read(actor,existing.getFirst());
        if (db.queryForObject("SELECT COUNT(*) FROM glossary_versions WHERE owner_account_id=?",Integer.class,actor)>=256)
            throw new ApiException(409,"GLOSSARY_LIMIT","Personal glossary limit reached");
        String id="personal-"+UUID.randomUUID();
        db.update("INSERT INTO glossary_versions(version_id,owner_account_id,base_version,payload) VALUES(?,?,?,?)",
                id,actor,input.baseVersion,payload);
        return read(actor,id);
    }

    @Transactional
    Snapshot saveImport(String actor,Snapshot base,List<Term> terms,List<String> preferred) {
        String root=base.baseVersion==null ? base.version : base.baseVersion;
        String payload="import-"+AccountService.digest(encode(List.of(actor,root,terms,preferred)));
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",String.class,actor);
        var existing=db.queryForList("""
                SELECT version_id FROM glossary_versions WHERE owner_account_id=? AND base_version=? AND payload=?
                """,String.class,actor,root,payload);
        if (!existing.isEmpty()) return read(actor,existing.getFirst());
        if (db.queryForObject("SELECT COUNT(*) FROM glossary_versions WHERE owner_account_id=?",Integer.class,actor)>=256)
            throw new ApiException(409,"GLOSSARY_LIMIT","Personal glossary limit reached");
        String id="personal-"+UUID.randomUUID();
        var snapshot=new Snapshot(id,root,terms,preferred);
        byte[] encrypted=cipher.encrypt(encode(snapshot).getBytes(StandardCharsets.UTF_8),"personal-v1:"+actor+":"+id);
        db.update("INSERT INTO glossary_versions(version_id,owner_account_id,base_version,payload) VALUES(?,?,?,?)",
                id,actor,root,payload);
        db.update("INSERT INTO glossary_imports(version_id,encrypted_terms) VALUES(?,?)",id,encrypted);
        return snapshot;
    }

    public List<TermMatch> resolveTerms(String actor,String revisionId,List<SourceId> sourceIds,String glossaryVersion) {
        check(actor!=null && sourceIds!=null && !sourceIds.isEmpty() && sourceIds.size()<=32
                && new HashSet<>(sourceIds).size()==sourceIds.size());
        for (var source:sourceIds) check(source!=null && source.spineIndex!=null && source.blockId!=null
                && source.spineIndex>=0 && source.spineIndex<2000 && source.blockId>=0 && source.blockId<200000
                && source.spineIndex.equals(sourceIds.getFirst().spineIndex));
        Snapshot snapshot=read(actor,glossaryVersion);
        var chapter=documents.chapter(actor,revisionId,sourceIds.getFirst().spineIndex);
        var scopes=db.query("SELECT work_id,glossary_universe FROM document_revisions WHERE id=?",
                (rs,n)->new GlossaryMatcher(snapshot,rs.getString(1),rs.getString(2)),revisionId);
        if (scopes.isEmpty()) throw DocumentLifecycleService.unavailable();
        List<TermMatch> result=new ArrayList<>();
        int remaining=65536;
        for (var source:sourceIds) {
            check(source.blockId<chapter.paragraphs().size());
            String text=chapter.paragraphs().get(source.blockId);
            remaining-=text.length();
            check(remaining>=0);
            scopes.getFirst().scan(source,text,result);
        }
        documents.permit(actor,revisionId);
        return result;
    }
}
