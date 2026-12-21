package com.loreatlas.catalog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TranslationCache {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TranslationAccess access;
    public TranslationCache(JdbcTemplate db,ObjectMapper json, TranslationAccess access){
        this.db=db; this.json=json; this.access=access;
    }
    String fingerprint(Object... components){
        try {
            var bytes=json.writeValueAsBytes(components);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch(NoSuchAlgorithmException|JsonProcessingException e){throw DocumentCipher.unavailable();}
    }

    String get(TranslationJobs.Header job,String fingerprint) {
        var result=db.queryForList("""
                SELECT translated FROM translation_cache WHERE account_id=? AND revision_id=? AND fingerprint=?
                """,byte[].class,job.account(),job.revision(),fingerprint);
        return result.isEmpty()?null:access.decrypt(result.getFirst(),"cache:"+fingerprint);
    }

    void put(TranslationJobs.Header job,String fingerprint,String target) {
        // Caller holds the revision lock. Preserve the first verified machine pass.
        if(get(job,fingerprint)!=null) return;
        db.update("INSERT INTO translation_cache(account_id,revision_id,fingerprint,translated) VALUES(?,?,?,?)",
                job.account(),job.revision(),fingerprint,access.encrypt(target,"cache:"+fingerprint));
    }
}
