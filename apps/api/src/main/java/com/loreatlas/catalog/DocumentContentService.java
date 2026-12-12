package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentLifecycleService.unavailable;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly=true,isolation=Isolation.READ_COMMITTED)
public class DocumentContentService {
    public record Permit(OffsetDateTime expiresAt,boolean privateCopy) {}
    public record Extract(String format,int total,String title,List<String> paragraphs,String image) {
        @Override public String toString() { return "Extract[redacted]"; }
    }
    public record Chapter(String revisionId,int index,int total,String format,String title,
                          List<String> paragraphs,String image,OffsetDateTime expiresAt,boolean privateCopy) {
        @Override public String toString() { return "Chapter[redacted]"; }
    }
    private final DocumentImportService imports;
    private final DocumentGrantService grants;
    private final ObjectMapper mapper;

    public DocumentContentService(DocumentImportService imports,DocumentGrantService grants,ObjectMapper mapper) {
        this.imports=imports;
        this.grants=grants;
        this.mapper=mapper;
    }

    public Permit permit(String actor,String id) {
        var until=grants.hostedUntil(actor,id,OffsetDateTime.now());
        if (until==null || !until.expiresAt.isAfter(OffsetDateTime.now())) throw unavailable();
        return until;
    }

    public Chapter chapter(String actor,String id,int index) {
        if (index<0 || index>=2000) throw unavailable();
        permit(actor,id);
        try {
            Extract data=mapper.readValue(imports.extract(id,index),Extract.class);
            // READ_COMMITTED takes a fresh view after parsing, including concurrent revocations.
            var current=permit(actor,id);
            return new Chapter(id,index,data.total,data.format,data.title,data.paragraphs,data.image,current.expiresAt,current.privateCopy);
        } catch (IOException error) {
            throw DocumentCipher.unavailable();
        }
    }
}
