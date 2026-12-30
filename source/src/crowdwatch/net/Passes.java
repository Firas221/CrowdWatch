package crowdwatch.net;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Passes for browsers in which a right key was used or somebody has signed in. A pass opens nothing. It only shows that a request
 * does not come from a stranger behind the same router or proxy. The {@link RateLimiter} counts for each address: while one
 * stranger tried keys, every scout behind that address was told "too many requests", for an SOS as well.
 * <p>
 * A pass is a random number with a signature, so the server need not remember any. The key for the signature is made from the data
 * key: passes are good after a restart and on the standby that takes over.
 */
final class Passes {
    /** The cookie that holds the pass. */
    static final String COOKIE = "cw_pass";
    /** How many days a browser keeps it. */
    static final int DAYS = 90;

    private static final int NUMBER = 32;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    /** @param key for the signature; or null for one that is good until the program ends */
    Passes(byte[] key) {
        byte[] k = key;
        if (k == null) random.nextBytes(k = new byte[32]);
        this.key = new SecretKeySpec(k, "HmacSHA256");
    }

    /** @return a new pass: its number and the signature */
    String issue() {
        byte[] b = new byte[NUMBER / 2];
        random.nextBytes(b);
        String number = HexFormat.of().formatHex(b);
        return number + signature(number);
    }

    /** @return the number of a pass, or null if this server has not signed it (or there is none) */
    String number(String pass) {
        if (pass == null || !pass.matches("[0-9a-f]{96}")) return null;
        String number = pass.substring(0, NUMBER);
        byte[] right = signature(number).getBytes(StandardCharsets.US_ASCII),
                given = pass.substring(NUMBER).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(right, given) ? number : null;
    }

    private String signature(String number) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(number.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
