package crowdwatch.db;

import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts every text that may name a person (incident details and contacts, messages, alerts, histories) before it
 * is written to the database, with AES-256-GCM: a copy of the database or of a backup shows no names, phone numbers
 * or descriptions without the key. Encrypted values start with {@value #PREFIX}; values without it
 * (written by earlier versions) are read as they are and encrypted at the next save.
 * <p>
 * The key comes from the environment variable {@value #KEY_VARIABLE} (Base64 of 32 bytes) or from
 * the file data.key next to the venue databases, which is made the first time (readable by its
 * owner only). Keep a copy of the key somewhere else: without it the personal fields of the
 * database and its backups cannot be read.
 */
public final class FieldCipher {
    /** Environment variable with the key (Base64 of 32 bytes). */
    public static final String KEY_VARIABLE = "CROWDWATCH_DATA_KEY";
    /** Start of an encrypted value. */
    public static final String PREFIX = "enc1:";
    static final String WRONG_KEY =
            "personal data in the database was encrypted with a different key: restore the right data.key or "
                    + KEY_VARIABLE;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    FieldCipher(byte[] key) {
        this.key = new SecretKeySpec(key, "AES");
    }

    /**
     * @param keyFile the key file to read, or to make if it does not exist
     * @return the cipher with the key from the environment variable or the file
     */
    static FieldCipher open(Path keyFile) throws IOException {
        String env = System.getenv(KEY_VARIABLE);
        if (env != null && !env.isBlank())
            return new FieldCipher(checked(Base64.getDecoder().decode(env.trim())));
        if (!Files.exists(keyFile)) {
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            SafeFile.writeNew(keyFile, Base64.getEncoder().encodeToString(k) + System.lineSeparator());
        }
        return new FieldCipher(checked(Base64.getDecoder()
                .decode(Files.readString(keyFile, StandardCharsets.US_ASCII).trim())));
    }

    private static byte[] checked(byte[] k) {
        if (k.length != 32) throw new IllegalArgumentException("the data key must be 32 bytes (Base64 of 32 bytes)");
        return k;
    }

    /** @return a 32-byte key for another use, made from this key and a label */
    byte[] derive(String label) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // what encryption adds to a text: the random start value and the check that nothing was changed
    private static final int IV = 12, TAG = 16;

    /**
     * How long the encrypted form of a text can get, for the width of its column. A character takes up to three bytes
     * (Hindi, Bengali, Chinese ...; Latin takes one and Arabic two), so a column sized for one script is too small for
     * another.
     *
     * @param chars the longest text, in characters
     */
    static int size(int chars) {
        return PREFIX.length() + (chars * 3 + IV + TAG + 2) / 3 * 4;
    }

    /** @return the value encrypted, cut first if needed so that the result has at most {@code max} characters */
    String encrypt(String plain, int max) {
        if (plain == null) return null;
        int bytes = (max - PREFIX.length()) / 4 * 3 - IV - TAG, end = 0;
        for (int cp; end < plain.length(); end += Character.charCount(cp)) {
            cp = plain.codePointAt(end);
            bytes -= cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes < 0) break;
        }
        return encrypt(plain.substring(0, end));
    }

    /**
     * @return the value encrypted (null and empty stay as they are). Whatever the text, it is encrypted: one that
     *         already looks encrypted was typed by someone, and stored as it is it could never be read again
     */
    String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return plain;
        try {
            byte[] iv = new byte[IV];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG * 8, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(ct, 0, all, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(all);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    /**
     * @return the value decrypted; a value without the prefix is returned as it is
     * @throws IllegalStateException if the value was encrypted with another key
     */
    String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) return stored;
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG * 8, all, 0, IV));
            return new String(c.doFinal(all, IV, all.length - IV), StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException(WRONG_KEY, e);
        }
    }
}
