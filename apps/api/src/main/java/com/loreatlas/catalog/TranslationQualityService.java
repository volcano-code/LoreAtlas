package com.loreatlas.catalog;

import static com.loreatlas.catalog.EditorialStore.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Deterministic review cues, never a substitute for a bilingual reader. */
@Service
public class TranslationQualityService {
    public record Finding(String code,String severity,String message,String reason) {}
    record Assessment(String scope,List<Finding> findings) {
        boolean blocked() {
            return findings.stream().anyMatch(f->f.severity.equals("error") && f.reason==null);
        }
    }
    private static final Pattern NUMBER=Pattern.compile("[0-9]+(?:[.,][0-9]+)*");
    private static final Pattern PLACEHOLDER=Pattern.compile(
            "\\$?\\{\\{?[^{}\\r\\n]{1,100}}}?|%(?:\\d+\\$)?[dsf]|<[/]?[A-Za-z][^<>\\r\\n]{0,80}>");
    private final EditorialStore store;

    public TranslationQualityService(EditorialStore store) { this.store=store; }

    private static List<String> tokens(String value,Pattern pattern) {
        return pattern.matcher(value).results().map(m->m.group()).sorted().toList();
    }

    static String reasonKey(String id,int ordinal,long version,String code) {
        return id+":"+ordinal+":dismiss:"+version+":"+code;
    }

    private Finding dismissal(Job job,Segment segment,Finding finding) {
        Long version=segment.state().dismissals().get(finding.code);
        if (version==null) return finding;
        var rows=store.db.queryForList("""
                SELECT encrypted_reason FROM translation_reviews
                WHERE job_id=? AND ordinal=? AND version=? AND code=?
                """,byte[].class,job.id(),segment.ordinal(),version,finding.code);
        if (rows.isEmpty()) return finding;
        String reason=store.access.decrypt(rows.getFirst(),reasonKey(job.id(),segment.ordinal(),version,finding.code));
        return new Finding(finding.code,finding.severity,finding.message,reason);
    }

    Assessment check(Job job,Segment row,AlignmentService.Mapping mapping) {
        List<Segment> span=List.of(row);
        var src=mapping.sourceIds();
        var dst=mapping.targetIds();
        if (!dst.isEmpty() && (!src.equals(dst) || src.size()>1))
            span=store.range(job,Math.min(src.getFirst(),dst.getFirst()),Math.max(src.getLast(),dst.getLast()));
        var sources=span.stream().filter(s->src.contains(s.ordinal())).toList();
        var targets=span.stream().filter(s->dst.contains(s.ordinal())).toList();
        String original=sources.stream().map(Segment::source).filter(Objects::nonNull).collect(Collectors.joining("\n"));
        String text=targets.stream().map(s->s.state().text()).filter(Objects::nonNull).collect(Collectors.joining("\n"));
        String glossary=row.state().glossary();
        var issues=new ArrayList<Finding>();
        if (dst.isEmpty()) issues.add(new Finding("alignment","error","原段尚无对应译段，请检查对齐。",null));
        else if (original.isBlank() || text.isBlank())
            issues.add(new Finding("empty","error","原文或译文缺失。",null));
        else {
            if (!tokens(original,NUMBER).equals(tokens(text,NUMBER)))
                issues.add(new Finding("number","error","译文数字与原文不一致。",null));
            if (!tokens(original,PLACEHOLDER).equals(tokens(text,PLACEHOLDER)))
                issues.add(new Finding("placeholder","error","请核对占位符和标签。",null));
            if (original.length()>30 && text.length()*10<original.length())
                issues.add(new Finding("short","warning","译文明显偏短，可能存在漏译。",null));
            if (text.length()>2*original.length()+24)
                issues.add(new Finding("long","warning","译文明显偏长，可能存在增译。",null));
            if (original.equalsIgnoreCase(text) && original.length()>12)
                issues.add(new Finding("unchanged","warning","译文与原文相同，请核对是否需要翻译。",null));
            var expected=new HashSet<String>();
            if (glossary.equals(job.glossary())) sources.forEach(s->expected.addAll(s.terms()));
            var snapshot=store.glossaries.read(job.actor(),glossary);
            var matcher=new GlossaryMatcher(snapshot,job.work(),job.universe());
            boolean ambiguous=false;
            for (var source:sources) {
                if (source.source()==null) continue;
                var matches=new ArrayList<GlossaryService.TermMatch>();
                matcher.scan(new GlossaryService.SourceId(source.chapter(),source.block()),source.source(),matches);
                for (var match:matches) {
                    if (match.translation()==null) ambiguous=true;
                    else expected.addAll(match.termIds());
                }
            }
            if (ambiguous) issues.add(new Finding("conflict","warning","同级词条存在多种译法，请人工确认。",null));
            if (snapshot.terms().stream().anyMatch(t->expected.contains(t.id()) && !text.contains(t.translation())))
                issues.add(new Finding("term","error","专名与当前词表译名不一致。",null));
            if (targets.stream().map(s->s.state().glossary()).distinct().count()>1)
                issues.add(new Finding("context","warning","同组译段使用了不同版本的词表，请检查上下文。",null));
        }
        // A grouped paragraph may be edited from either side. Any change invalidates stale decisions.
        String scope=AccountService.digest(src+"|"+dst+"|"+glossary+"|"+text);
        if (scope.equals(row.state().dismissalScope()))
            issues.replaceAll(issue->dismissal(job,row,issue));
        return new Assessment(scope,issues);
    }
}
