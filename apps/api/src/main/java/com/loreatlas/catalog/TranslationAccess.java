package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentGrantService.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TranslationAccess {
    private final DocumentGrantService grants;
    private final JdbcTemplate db;
    private final DocumentCipher cipher;

    public TranslationAccess(DocumentGrantService grants,JdbcTemplate db,DocumentCipher cipher) {
        this.grants=grants;
        this.db=db;
        this.cipher=cipher;
    }

    public boolean permitted(String actor,String revision,Use use) {
        return actor!=null && grants.allow(actor,revision,use,OffsetDateTime.now())==Decision.ALLOW;
    }

    public void revision(String actor,String id,boolean export) {
        cipher.requireKey();
        if (!permitted(actor,id,Use.TRANSLATE) || grants.hostedUntil(actor,id,OffsetDateTime.now())==null
                || (export && !permitted(actor,id,Use.EXPORT)))
            throw DocumentLifecycleService.unavailable();
    }

    public void require(String actor,String jobId,boolean export) {
        var ids=db.queryForList("SELECT revision_id FROM translation_jobs WHERE id=? AND account_id=?",
                String.class,jobId,actor);
        if (ids.isEmpty()) throw DocumentLifecycleService.unavailable();
        revision(actor,ids.getFirst(),export);
    }

    public String decrypt(byte[] data,String context) {
        return data==null ? null : new String(cipher.decrypt(data,"translation:v1:"+context),UTF_8);
    }

    public byte[] encrypt(String text,String context) {
        return cipher.encrypt(text.getBytes(UTF_8),"translation:v1:"+context);
    }
}
