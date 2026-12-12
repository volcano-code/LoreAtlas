package com.loreatlas.catalog;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class DocumentCipher {
    private static final int NONCE = 12, TAG = 16;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    DocumentCipher(@Value("${LOREATLAS_DOCUMENT_KEY:}") String configured) {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(configured); }
        catch (IllegalArgumentException invalid) { bytes = new byte[0]; }
        key = bytes.length == 32 ? new SecretKeySpec(bytes, "AES") : null;
        Arrays.fill(bytes, (byte) 0);
    }

    boolean enabled() { return key != null; }

    void requireKey() {
        if (!enabled()) throw new ApiException(503, "DOCUMENT_STORAGE_DISABLED", "Document storage is not configured");
    }

    private Cipher cipher(int mode, byte[] nonce, String context) throws GeneralSecurityException {
        requireKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG * 8, nonce, 0, NONCE));
        cipher.updateAAD(context.getBytes(UTF_8));
        return cipher;
    }

    byte[] encrypt(byte[] plaintext, String context) {
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        try {
            byte[] result = Arrays.copyOf(nonce, NONCE + plaintext.length + TAG);
            cipher(Cipher.ENCRYPT_MODE, nonce, context).doFinal(plaintext, 0, plaintext.length, result, NONCE);
            return result;
        } catch (GeneralSecurityException invalid) { throw unavailable(); }
    }

    byte[] decrypt(byte[] encrypted, String context) {
        if (encrypted == null || encrypted.length < NONCE + TAG) throw unavailable();
        try {
            return cipher(Cipher.DECRYPT_MODE, encrypted, context).doFinal(encrypted, NONCE, encrypted.length - NONCE);
        } catch (GeneralSecurityException invalid) { throw unavailable(); }
    }

    static ApiException unavailable() {
        return new ApiException(503, "DOCUMENT_STORAGE_UNAVAILABLE", "Document data could not be authenticated");
    }
}
