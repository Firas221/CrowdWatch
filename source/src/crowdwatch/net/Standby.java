package crowdwatch.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.db.Database;

/**
 * A standby server: a second computer that keeps a recent copy of the venue and takes over when
 * the main server stops answering.
 * <p>
 * <b>Main server.</b> With a standby key set ({@value #KEY_VARIABLE}), GET /api/standby/copy saves
 * the venue, makes an online copy of its database and sends it as a zip with the accounts file and
 * a key check. Only the standby key opens it.
 * <p>
 * <b>Standby.</b> It fetches a copy every {@link #COPY_SECONDS} seconds and keeps it only if the
 * zip is complete and its own data key reads the key check, so a copy it could not use never
 * replaces a good one. It asks the main server's /health every {@link #CHECK_SECONDS} seconds.
 * When {@link #MISSES} checks in a row get no answer at all, it moves the copy into place and
 * starts as the venue's server. Any answer, even an error, counts as alive, so a busy or
 * degraded main server is never taken over. Without a copy it never takes over, because it would
 * have only sample data.
 */
public final class Standby {
    /** Environment variable and system property holding the key shared by the main server and the standby. */
    public static final String KEY_VARIABLE = "CROWDWATCH_STANDBY_KEY", KEY_PROPERTY = "crowdwatch.standbyKey";
    /** Seconds between copies (property crowdwatch.standbyCopy, at least 5; default 30): the most data a takeover can lose. */
    public static final int COPY_SECONDS = Math.max(5, Integer.getInteger("crowdwatch.standbyCopy", 30));
    /** Seconds between checks of the main server (property crowdwatch.standbyCheck, at least 1; default 5). */
    public static final int CHECK_SECONDS = Math.max(1, Integer.getInteger("crowdwatch.standbyCheck", 5));
    /** Checks in a row without an answer before taking over (property crowdwatch.standbyMisses, at least 2; default 3). */
    public static final int MISSES = Math.max(2, Integer.getInteger("crowdwatch.standbyMisses", 3));
    /** The request header carrying the standby key. */
    public static final String HEADER = "X-Standby-Key";

    static final String KEY_CHECK_ENTRY = "key-check.txt", ACCOUNTS_ENTRY = "accounts.txt", DB_PREFIX = "db/";

    /** @return the standby key from the property or the environment, or null if none is set */
    public static String key() {
        String k = System.getProperty(KEY_PROPERTY);
        if (k == null || k.isBlank()) k = System.getenv(KEY_VARIABLE);
        return k == null || k.isBlank() ? null : k.trim();
    }

    /**
     * Saves the venue and makes an online copy of its database in a new folder next to it.
     *
     * @return the folder holding the copy; remove it with {@link #delete} after sending
     */
    static Path prepare(Database db, CrowdMonitor m, Path dataFolder) throws java.sql.SQLException, IOException {
        db.save(m);
        Path dir = dataFolder.resolve("standby-out").resolve(Long.toString(System.nanoTime()));
        Files.createDirectories(dir);
        db.copyTo(dir.toFile());
        return dir;
    }

    /** Writes a prepared copy, the accounts file and the key check as a zip. */
    static void write(Path prepared, Database db, Path accountsFile, OutputStream out) throws IOException {
        ZipOutputStream z = new ZipOutputStream(out);
        z.putNextEntry(new ZipEntry(KEY_CHECK_ENTRY));
        z.write(db.keyCheck().getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
        if (accountsFile != null && Files.exists(accountsFile)) {
            z.putNextEntry(new ZipEntry(ACCOUNTS_ENTRY));
            Files.copy(accountsFile, z);
            z.closeEntry();
        }
        Path root = prepared.resolve(db.folderName());
        try (java.util.stream.Stream<Path> all = Files.walk(root)) {
            for (Path p : (Iterable<Path>) all::iterator) {
                if (Files.isDirectory(p)) continue;
                z.putNextEntry(new ZipEntry(DB_PREFIX + db.folderName() + "/" + root.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, z);
                z.closeEntry();
            }
        }
        z.finish();
        z.flush();
    }

    /** Deletes a folder and everything in it. */
    static void delete(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> all = Files.walk(dir)) {
            Path[] paths = all.toArray(Path[]::new);
            for (int k = paths.length - 1; k >= 0; k--) Files.deleteIfExists(paths[k]);
        } catch (IOException ignored) { }
    }

    private final String primary, key, code;
    private final Path data;
    private final long copyMillis, checkMillis;
    private final int misses;
    private final Consumer<String> log;
    private final HttpClient http;
    private long nextCopy;
    private int missed;
    private boolean warnedNoCopy;
    private volatile boolean stopped;
    private volatile LocalDateTime lastCopy;

    /**
     * @param primaryUrl  the main server's address, e.g. http://10.0.0.5:8080
     * @param key         the standby key, the same as on the main server
     * @param dataFolder  this computer's crowdwatch-data folder
     * @param code        the venue code
     * @param copyMillis  time between copies
     * @param checkMillis time between checks of the main server
     * @param misses      checks in a row without an answer before taking over
     * @param log         where messages go (the console)
     */
    public Standby(String primaryUrl, String key, Path dataFolder, String code, long copyMillis, long checkMillis, int misses, Consumer<String> log) {
        this.primary = primaryUrl.endsWith("/") ? primaryUrl.substring(0, primaryUrl.length() - 1) : primaryUrl;
        this.key = key;
        this.data = dataFolder.toAbsolutePath().normalize();
        this.code = Database.safeName(code);
        this.copyMillis = copyMillis;
        this.checkMillis = checkMillis;
        this.misses = misses;
        this.log = log;
        this.http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofMillis(Math.max(1000, checkMillis))).build();
    }

    /** @return where the newest good copy is kept */
    public Path copyFile() { return data.resolve("standby").resolve(code + ".zip"); }

    /** @return when the newest good copy was taken, or null if none was taken since this standby started */
    public LocalDateTime lastCopy() { return lastCopy; }

    /** Stops {@link #watch} after its current step. */
    public void stop() { stopped = true; }

    /**
     * Fetches one copy from the main server and keeps it if it is complete and readable with this
     * computer's data key; otherwise the previous copy stays.
     *
     * @return null if the copy was kept, otherwise why not
     */
    public String fetchCopy() {
        Path tmp = data.resolve("standby").resolve(code + ".zip.part");
        try {
            Files.createDirectories(tmp.getParent());
            HttpRequest rq = HttpRequest.newBuilder(URI.create(primary + "/api/standby/copy")).header(HEADER, key).timeout(Duration.ofMinutes(2)).GET().build();
            HttpResponse<Path> r = http.send(rq, HttpResponse.BodyHandlers.ofFile(tmp));
            if (r.statusCode() != 200) return "the main server answered " + r.statusCode() + (r.statusCode() == 401 ? " (the standby keys differ)" : "");
            String why = verify(tmp);
            if (why != null) return why;
            Files.move(tmp, copyFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            lastCopy = LocalDateTime.now();
            return null;
        } catch (IOException e) {
            return "no copy: " + (e.getMessage() == null ? "the main server did not answer" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    // null if the zip is complete, holds the venue's database and passes the key check
    private String verify(Path zip) throws IOException {
        String check = null;
        boolean service = false;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                String n = e.getName();
                if (target(n) == null && !n.equals(KEY_CHECK_ENTRY)) return "the copy holds an unexpected file " + n;
                byte[] b = in.readAllBytes();
                if (n.equals(KEY_CHECK_ENTRY)) check = new String(b, StandardCharsets.UTF_8);
                if (n.equals(DB_PREFIX + code + "/service.properties")) service = true;
            }
        } catch (java.util.zip.ZipException e) {
            return "the copy is damaged: " + e.getMessage();
        }
        if (!service) return "the copy has no database for " + code;
        if (check == null) return "the copy has no key check";
        if (!new Database(data.resolve(code).toString()).keyMatches(check))
            return "this computer's data key differs from the main server's: copy its data.key here or set " + crowdwatch.db.FieldCipher.KEY_VARIABLE;
        return null;
    }

    // where a zip entry goes on takeover, or null if it is not one this standby accepts
    private Path target(String name) {
        Path t;
        if (name.equals(ACCOUNTS_ENTRY)) t = data.resolve("accounts.txt");
        else if (name.startsWith(DB_PREFIX + code + "/") && !name.endsWith("/")) t = data.resolve(name.substring(DB_PREFIX.length()));
        else return null;
        t = t.normalize();
        return t.startsWith(data.resolve(code)) || t.equals(data.resolve("accounts.txt")) ? t : null;
    }

    /** @return true if the main server answered /health at all, whatever its status */
    public boolean primaryAnswers() {
        try {
            HttpRequest rq = HttpRequest.newBuilder(URI.create(primary + "/health")).timeout(Duration.ofMillis(Math.max(1000, checkMillis))).GET().build();
            http.send(rq, HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    /**
     * One step: fetches a copy when one is due, then checks the main server, and takes over after
     * {@code misses} checks in a row without an answer if a good copy exists.
     *
     * @return "copied", "watching", "missed N of M", "no copy, not taking over" or "took over"
     */
    public String step() throws IOException {
        long now = System.currentTimeMillis();
        String status = "watching";
        if (now >= nextCopy) {
            String why = fetchCopy();
            nextCopy = now + copyMillis;
            if (why == null) status = "copied";
            else log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: copy not kept - " + why);
        }
        if (primaryAnswers()) {
            if (missed > 0) log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server answers again");
            missed = 0;
            warnedNoCopy = false;
            return status;
        }
        missed++;
        if (missed < misses) {
            log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server did not answer (" + missed + " of " + misses + ")");
            return "missed " + missed + " of " + misses;
        }
        if (!Files.exists(copyFile())) {
            if (!warnedNoCopy) log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server is down but there is no copy yet - not taking over");
            warnedNoCopy = true;
            return "no copy, not taking over";
        }
        takeOver();
        return "took over";
    }

    /**
     * Repeats {@link #step} until it takes over or is stopped.
     *
     * @return true if it took over
     */
    public boolean watch() throws IOException, InterruptedException {
        while (!stopped) {
            if (step().equals("took over")) return true;
            Thread.sleep(checkMillis);
        }
        return false;
    }

    /**
     * Moves this computer's old database and accounts file aside and unpacks the newest good copy
     * in their place, ready for the server to load.
     */
    public void takeOver() throws IOException {
        Path aside = data.resolve("standby").resolve("before-takeover-" + LocalDateTime.now().withNano(0).toString().replace(':', '-'));
        Path db = data.resolve(code), acc = data.resolve("accounts.txt");
        if (Files.exists(db)) { Files.createDirectories(aside); Files.move(db, aside.resolve(code)); }
        if (Files.exists(acc)) { Files.createDirectories(aside); Files.move(acc, aside.resolve("accounts.txt")); }
        try (InputStream raw = Files.newInputStream(copyFile()); ZipInputStream in = new ZipInputStream(raw)) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                Path t = target(e.getName());
                if (t == null) continue;
                Files.createDirectories(t.getParent());
                Files.copy(in, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (Files.exists(acc)) Accounts.ownerOnlyFile(acc);
        LocalDateTime taken = LocalDateTime.ofInstant(Files.getLastModifiedTime(copyFile()).toInstant(), java.time.ZoneId.systemDefault()).withNano(0);
        log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: TAKING OVER " + code + " with the copy of " + taken
            + (Files.exists(aside) ? "; this computer's old data is in " + aside : ""));
    }
}
