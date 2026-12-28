package crowdwatch.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * A page that watches over its own loading: if one of its files never comes, it says so and loads again
 * ({@code web/boot.js}). That script stands in the page itself, and it is the only one that may: the browser runs it because
 * the Content-Security-Policy names its hash.
 */
final class WatchedPage {
    private WatchedPage() {}

    // the browser hashes it with the line ends of a page, which are always \n
    private static final String SCRIPT = read().replace("\r\n", "\n");

    /** The script as a source in the Content-Security-Policy. */
    static final String SOURCE = "'sha256-" + hash(SCRIPT) + "'";

    /**
     * @param page a page whose last script says with {@code cwReady} that it has begun
     * @return the page with the watching script before anything that could keep it waiting
     */
    static String of(String page) {
        int title = page.indexOf("<title>");
        return page.substring(0, title) + "<script>" + SCRIPT + "</script>\n" + page.substring(title);
    }

    private static String read() {
        try (InputStream in = WatchedPage.class.getResourceAsStream("web/boot.js")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String hash(String s) {
        try {
            byte[] b = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }
}
