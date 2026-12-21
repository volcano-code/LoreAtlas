package com.loreatlas.catalog;

import static com.loreatlas.catalog.GlossaryService.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PersonalGlossaryService {
    public record Input(String baseVersion,String csv,Boolean dryRun) {
        @Override public String toString() { return "Input[redacted]"; }
    }
    public record Preview(String version,int added,int changed,int unchanged,List<String> conflicts) {}
    private record Key(String name,String universe) {}
    private record Row(String original,String translation,String universe) {}

    private final JdbcTemplate db;
    private final GlossaryService glossaries;

    public PersonalGlossaryService(JdbcTemplate db,GlossaryService glossaries) {
        this.db=db;
        this.glossaries=glossaries;
    }

    static void check(boolean ok) {
        if (!ok) throw ApiException.invalid("Expected original,translation,universe CSV");
    }

    public List<String> versions(String actor) {
        return db.queryForList("""
                SELECT version_id FROM glossary_versions WHERE owner_account_id=?
                ORDER BY published_at DESC,version_id DESC LIMIT 256
                """,String.class,actor);
    }

    // Fields cannot contain controls. Accept quoted commas and RFC 4180 escaped quotes.
    private static List<String> fields(String line) {
        List<String> result=new ArrayList<>();
        int start=0;
        while (true) {
            check(result.size()<3);
            var value=new StringBuilder();
            if (line.startsWith("\"",start)) {
                start++;
                while (true) {
                    check(start<line.length());
                    char c=line.charAt(start++);
                    if (c=='"') {
                        if (!line.startsWith("\"",start)) break;
                        start++;
                    }
                    value.append(c);
                }
            } else {
                while (start<line.length() && line.charAt(start)!=',') {
                    check(line.charAt(start)!='"');
                    value.append(line.charAt(start++));
                }
            }
            String cell=value.toString().strip();
            check(cell.length()<=120 && cell.chars().noneMatch(Character::isISOControl));
            result.add(cell);
            if (start==line.length()) break;
            check(line.charAt(start++)==',');
        }
        check(result.size()==3);
        return result;
    }

    private static Key key(String name,String universe) {
        return new Key(name.toLowerCase(Locale.ROOT),universe);
    }

    @Transactional
    public Preview csv(String actor,Input input) {
        check(input!=null && input.dryRun!=null && input.csv!=null && input.csv.length()<=65536);
        var base=glossaries.read(actor,input.baseVersion);
        var lines=input.csv.replaceFirst("^\uFEFF","").lines().filter(s->!s.isBlank()).toList();
        check(lines.size()>=2 && lines.size()<=257 &&
                fields(lines.getFirst()).equals(List.of("original","translation","universe")));
        var conflicts=new LinkedHashSet<String>();
        var rows=new LinkedHashMap<Key,Row>();
        for (String line:lines.subList(1,lines.size())) {
            var cells=fields(line);
            check(!cells.get(0).isBlank() && !cells.get(1).isBlank()
                    && Set.of("","30k","40k","fantasy","aos").contains(cells.get(2)));
            var row=new Row(cells.get(0),cells.get(1),cells.get(2).isEmpty()?null:cells.get(2));
            Row prior=rows.putIfAbsent(key(row.original,row.universe),row);
            if (prior!=null && !prior.translation.equals(row.translation)) conflicts.add(row.original);
        }

        var terms=new ArrayList<>(base.terms());
        int added=0,changed=0,unchanged=0;
        for (var entry:rows.entrySet()) {
            Row row=entry.getValue();
            List<Term> same=terms.stream().filter(t->t.workId()==null
                    && Objects.equals(t.universe(),row.universe)
                    && (t.original().equalsIgnoreCase(row.original)
                        || t.aliases().stream().anyMatch(s->s.equalsIgnoreCase(row.original)))).toList();
            if (same.isEmpty()) {
                String id="csv-"+AccountService.digest(actor+"|"+row.universe+"|"+entry.getKey().name);
                terms.add(new Term(id,row.original,List.of(),row.translation,row.universe,null,null,List.of(),"working"));
                added++;
            } else if (same.size()!=1 || !same.getFirst().original().equalsIgnoreCase(row.original)) {
                conflicts.add(row.original);
            } else {
                Term t=same.getFirst();
                if (t.translation().equals(row.translation)) unchanged++;
                else {
                    terms.set(terms.indexOf(t),new Term(t.id(),t.original(),t.aliases(),row.translation,
                            t.universe(),t.faction(),null,t.sourceIds(),"working"));
                    changed++;
                }
            }
        }
        check(terms.size()<=256 && terms.stream().map(Term::id).distinct().count()==terms.size());
        String version=null;
        if (!input.dryRun && conflicts.isEmpty()) {
            version=added+changed==0 ? base.version()
                    : glossaries.saveImport(actor,base,terms,base.preferredIds()).version();
        }
        return new Preview(version,added,changed,unchanged,List.copyOf(conflicts));
    }

    private static String escape(String value) {
        if (value==null) return "";
        if (value.matches("^[=+@＝＋＠－-].*")) value="'"+value;
        return "\""+value.replace("\"","\"\"")+"\"";
    }

    static String export(Snapshot glossary) {
        var result=new StringBuilder("\uFEFForiginal,translation,universe\r\n");
        for (Term term:glossary.terms()) result.append(escape(term.original())).append(',')
                .append(escape(term.translation())).append(',').append(escape(term.universe())).append("\r\n");
        return result.toString();
    }
}
