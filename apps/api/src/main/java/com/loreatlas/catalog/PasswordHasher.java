package com.loreatlas.catalog;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.stereotype.Component;

@Component
public class PasswordHasher {
    static final int ITERATIONS = 600_000;
    private final SecureRandom random = new SecureRandom();
    // Bounds simultaneous expensive password derivations within each API instance.
    private final Semaphore workSlots = new Semaphore(4);
    private final String dummyHash;

    public PasswordHasher() { dummyHash = hash("constant-time-non-user-password"); }

    public String hash(String password) {
        byte[] salt = new byte[16]; random.nextBytes(salt);
        byte[] derived = derive(password, salt);
        try {
            return "pbkdf2-sha256$" + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                    + "$" + Base64.getEncoder().encodeToString(derived);
        } finally { Arrays.fill(derived, (byte)0); }
    }

    public boolean matches(String password, String storedHash) {
        String encoded = storedHash == null ? dummyHash : storedHash;
        String[] parts = encoded.split("\\$", -1);
        if (parts.length != 4 || !parts[0].equals("pbkdf2-sha256") || !parts[1].equals(String.valueOf(ITERATIONS)))
            throw new IllegalStateException("Unsupported password hash format");
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        if (salt.length != 16 || expected.length != 32) throw new IllegalStateException("Invalid password hash format");
        byte[] actual = derive(password, salt);
        try { return MessageDigest.isEqual(expected, actual) && storedHash != null; }
        finally { Arrays.fill(actual, (byte)0); Arrays.fill(expected, (byte)0); }
    }

    private byte[] derive(String password, byte[] salt) {
        if (!workSlots.tryAcquire()) throw new ApiException(429, "AUTH_RATE_LIMITED", "Too many authentication attempts; try again later");
        char[] characters = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(characters, salt, ITERATIONS, 256);
        Arrays.fill(characters, '\0');
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("Password hashing unavailable", e); }
        finally { spec.clearPassword(); workSlots.release(); }
    }
}
