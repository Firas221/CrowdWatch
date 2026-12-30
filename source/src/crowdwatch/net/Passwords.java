package crowdwatch.net;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Passwords as they are kept: a random salt and a PBKDF2-SHA256 hash. The number of rounds stands in front of each hash,
 * so it can be raised: a password hashed with fewer is hashed again when its owner next signs in.
 */
final class Passwords {
    /** Rounds of a new hash (what OWASP advises for PBKDF2-SHA256). */
    static final int ROUNDS = 600_000;
    // a hash without a number in front was made by a version before 2.5
    private static final int OLD_ROUNDS = 100_000;
    private static final String MARK = "pbkdf2-";
    /** Shortest password accepted. */
    static final int MIN = 8;
    // passwords of at least 8 characters that every guessing program tries first
    private static final String[] COMMON = {
        "password", "password1", "password12", "password123", "passw0rd", "p@ssw0rd", "12345678", "123456789",
        "1234567890", "87654321", "11111111", "00000000", "88888888", "12341234", "qwertyui", "qwertyuiop", "qwerty123",
        "1q2w3e4r", "1qaz2wsx", "asdfghjk", "asdfghjkl", "iloveyou", "sunshine", "princess", "football", "baseball",
        "superman", "welcome1", "welcome123", "admin123", "administrator", "letmein1", "changeme", "changeme1",
        "abcd1234", "abc12345", "crowdwatch", "crowdwatch1", "security", "security1"
    };

    // Working out a hash is slow on purpose. No more at a time than half the processors, so that a flood of sign-ins
    // leaves the others to the emergencies.
    private static final Semaphore WORKING =
            new Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), true);
    private static final int WAIT_SECONDS = 10;

    private Passwords() {}

    /** Too many passwords are being checked at the same time. */
    static final class Busy extends RuntimeException {
        private static final long serialVersionUID = 1;

        Busy() {
            super("too many people are signing in at the moment: try again in a few seconds");
        }
    }

    static String salt(SecureRandom random) {
        byte[] b = new byte[16];
        random.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /** @return the password's hash with the rounds in front, as it is kept */
    static String hash(String password, String salt) {
        return MARK + ROUNDS + ":" + work(password, salt, ROUNDS);
    }

    /** @return true if the password belongs to the hash; a missing password takes as long as a wrong one */
    static boolean matches(String password, String salt, String hash) {
        int colon = hash.indexOf(':');
        String now = work(password == null ? "" : password, salt, rounds(hash));
        return password != null
                && MessageDigest.isEqual(
                        now.getBytes(StandardCharsets.US_ASCII),
                        hash.substring(colon + 1).getBytes(StandardCharsets.US_ASCII));
    }

    /** Takes as long as checking a password, so that the time does not tell whether a user name exists. */
    static void pretend(String password) {
        work(password == null ? "" : password, "AAAAAAAAAAAAAAAAAAAAAA==", ROUNDS);
    }

    /** @return true if this is a whole hash as {@link #hash} makes it (or an earlier version did), not a part of one */
    static boolean complete(String hash) {
        return hash.matches("(" + MARK + "[1-9]\\d{3,8}:)?[A-Za-z0-9+/]{43}=");
    }

    /** @return true if the hash was made with fewer rounds than a new one would be */
    static boolean outdated(String hash) {
        return rounds(hash) < ROUNDS;
    }

    private static int rounds(String hash) {
        int colon = hash.indexOf(':');
        return colon < 0 || !hash.startsWith(MARK)
                ? OLD_ROUNDS
                : Integer.parseInt(hash.substring(MARK.length(), colon));
    }

    private static String work(String password, String salt, int rounds) {
        try {
            if (!WORKING.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS)) throw new Busy();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy();
        }
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), Base64.getDecoder().decode(salt), rounds, 256);
            return Base64.getEncoder()
                    .encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec)
                            .getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 not available", e);
        } finally {
            WORKING.release();
        }
    }

    /** @return why this may not be the user's password, or null if it may */
    static String weak(String user, String password) {
        if (password.length() < MIN) return "password must have at least " + MIN + " characters";
        String p = password.toLowerCase(Locale.ROOT);
        boolean common = p.equals(user.toLowerCase(Locale.ROOT)) || p.chars().distinct().count() < 3;
        for (String c : COMMON) common |= c.equals(p);
        return common ? "this password is one of the first that anyone would guess: choose another" : null;
    }
}
