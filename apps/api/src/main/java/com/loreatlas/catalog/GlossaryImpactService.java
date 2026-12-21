package com.loreatlas.catalog;

import static com.loreatlas.catalog.EditorialStore.*;
import static com.loreatlas.catalog.GlossaryService.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class GlossaryImpactService {
    public record Input(String glossaryVersion,List<String> termIds) {}
    public record Result(List<Integer> ordinals,List<Integer> lockedOrdinals) {}

    private final EditorialStore store;

    public GlossaryImpactService(EditorialStore store) { this.store=store; }

    private static List<TermMatch> matches(GlossaryMatcher matcher,Segment row) {
        var found=new ArrayList<TermMatch>();
        matcher.scan(new SourceId(row.chapter(),row.block()),row.source(),found);
        return found;
    }

    private static boolean changed(List<TermMatch> old,List<TermMatch> next) {
        if (old.size()!=next.size()) return true;
        for (int i=0;i<next.size();i++) {
            var a=old.get(i);
            var b=next.get(i);
            if (a.start()!=b.start() || a.end()!=b.end() || !Objects.equals(a.translation(),b.translation()))
                return true;
        }
        return false;
    }

    public Result preview(String actor,String id,Input input) {
        var job=store.authorize(actor,id,false,false);
        valid(input!=null && input.termIds!=null && input.termIds.size()<=64 &&
                input.termIds.stream().allMatch(t->t!=null && t.matches("[a-z0-9][a-z0-9-]{0,119}")));
        var selected=new HashSet<>(input.termIds);
        valid(selected.size()==input.termIds.size());
        var requested=new GlossaryMatcher(store.glossaries.read(actor,input.glossaryVersion),job.work(),job.universe());
        Map<String,GlossaryMatcher> matchers=new LinkedHashMap<>();
        matchers.put(input.glossaryVersion,requested);
        List<Integer> ordinals=new ArrayList<>(), locked=new ArrayList<>();
        for (int page=0;;page+=64) {
            var rows=store.range(job,page,page+63);
            for (var row:rows) {
                if (row.source()==null || row.state().text()==null) continue;
                var version=row.state().glossary();
                if (version.equals(input.glossaryVersion) && selected.isEmpty()) continue;
                if (matchers.size()>=8) matchers.clear();
                var active=matchers.computeIfAbsent(version,k->
                        new GlossaryMatcher(store.glossaries.read(actor,k),job.work(),job.universe()));
                var before=matches(active,row);
                var next=matches(requested,row);
                boolean affected=selected.isEmpty() ? changed(before,next) :
                        !Collections.disjoint(row.terms(),selected) ||
                        java.util.stream.Stream.concat(before.stream(),next.stream())
                                .flatMap(m->m.termIds().stream()).anyMatch(selected::contains);
                if (affected) (row.state().locked() ? locked : ordinals).add(row.ordinal());
            }
            if (rows.size()<64) break;
            store.access.require(actor,id,false);
        }
        store.access.require(actor,id,false);
        return new Result(ordinals,locked);
    }
}
