package com.loreatlas.catalog;

import static com.loreatlas.catalog.EditorialStore.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TranslationExportService {
    public record File(String filename,String content,String mediaType) {
        @Override public String toString() { return "File[redacted]"; }
    }
    private final EditorialStore store;
    private final ReadingStateService reading;
    private final AlignmentService alignments;

    public TranslationExportService(EditorialStore store,ReadingStateService reading,AlignmentService alignments) {
        this.store=store;
        this.reading=reading;
        this.alignments=alignments;
    }

    @Transactional
    public File export(String actor,String id,String format) {
        valid(format!=null && Set.of("translation","bilingual","glossary","notes").contains(format));
        var job=store.authorize(actor,id,true,true);
        String prefix="loreatlas-"+format+"-"+id;
        File file;
        if ("glossary".equals(format)) {
            String csv=PersonalGlossaryService.export(store.glossaries.read(actor,job.glossary()));
            file=new File(prefix+".csv",csv,"text/csv;charset=utf-8");
        } else {
            String content=render(job,"notes".equals(format),"bilingual".equals(format));
            file=new File(prefix+".txt",content,"text/plain;charset=utf-8");
        }
        store.access.require(actor,id,true);
        return file;
    }

    private void notes(Job job,StringBuilder out) {
        if (!store.access.permitted(job.actor(),job.revision(),DocumentGrantService.Use.SYNC) ||
            store.db.queryForObject("SELECT COUNT(*) FROM reading_states WHERE account_id=? AND revision_id=?",
                    Integer.class,job.actor(),job.revision())==0) return;
        for (var item:reading.get(job.actor(),job.revision()).annotations()) {
            if (!"note".equals(item.kind())) continue;
            var anchor=item.anchor();
            out.append("\n阅读笔记 · 第 ").append(anchor.spineIndex()+1).append(" 章 · 第 ")
                    .append(anchor.blockId()+1).append(" 段\n").append(item.text()).append('\n');
        }
    }

    private static void checkSize(StringBuilder out) {
        if (out.length()>8*1024*1024)
            throw new ApiException(413,"EXPORT_LIMIT","Export a smaller selection");
    }

    private static void appendTarget(StringBuilder out,Segment row) {
        var state=row.state();
        String origin=switch (state.origin()) {
            case "accept" -> "采纳重译";
            case "edit" -> "人工改译";
            default -> "机器初译";
        };
        out.append("译段 #").append(row.ordinal()+1).append(" · ").append(origin)
                .append(" · 修订 ").append(state.version())
                .append(" · 词表 ").append(state.glossary()).append('\n');
        out.append(state.text()==null?"[缺译]":state.text()).append('\n');
    }

    private String render(Job job,boolean notesOnly,boolean bilingual) {
        var out=new StringBuilder("LoreAtlas · ").append(notesOnly?"个人笔记":bilingual?"双语对照":"译文")
                .append("\n原文版本 ").append(job.revision()).append("\n");
        if (notesOnly) notes(job,out);
        else out.append("机器初译 ").append(job.model()).append(" · 对齐版本 ")
                .append(alignments.version(job.id())).append("\n");
        var mappings=notesOnly?Map.<Integer,AlignmentService.Mapping>of():alignments.active(job.id());
        for (int start=0;;start+=64) {
            var rows=store.range(job,start,start+63);
            for (Segment row:rows) {
                var mapping=mappings.get(row.ordinal());
                if (notesOnly && row.state().note()==null) continue;
                if (mapping!=null && row.ordinal()!=mapping.sourceIds().getFirst()) continue;
                out.append("\n第 ").append(row.chapter()+1).append(" 章 · 第 ").append(row.block()+1).append(" 段\n");
                if (notesOnly) out.append("译审批注 · 修订 ").append(row.state().version()).append('\n')
                        .append(row.state().note()).append('\n');
                else if (mapping==null) {
                    if (bilingual) out.append(row.source()==null?"[原段暂缺]":row.source()).append('\n');
                    appendTarget(out,row);
                } else {
                    var src=mapping.sourceIds();
                    var dst=mapping.targetIds();
                    if (bilingual) for (var source:store.range(job,src.getFirst(),src.getLast()))
                        out.append(source.source()).append('\n');
                    if (dst.isEmpty()) out.append("[未对齐]\n");
                    else for (var target:store.range(job,dst.getFirst(),dst.getLast())) appendTarget(out,target);
                }
                checkSize(out);
            }
            if (rows.size()<64) break;
            store.access.require(job.actor(),job.id(),true);
        }
        checkSize(out);
        return out.toString();
    }
}
