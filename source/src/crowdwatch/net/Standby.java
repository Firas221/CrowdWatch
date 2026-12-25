package crowdwatch.net;

import crowdwatch.util.Http;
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
import crowdwatch.util.SafeFile;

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
 * <p>
 * <b>Each change as it happens.</b> With a standby key set, the main server keeps a {@link crowdwatch.db.Journal}
 * of every change it commits and saves soon after each change
 * ({@link ApiServer#STANDBY_SAVE_MILLIS}). The check is a long poll of /api/standby/changes that
 * answers with the journal entries after the last one the standby holds; the standby writes them
 * to standby/&lt;venue&gt;.journal (forced to disk) before it asks again. Each copy names the last
 * entry it holds, so on takeover the standby unpacks the copy and runs the entries after it. A
 * standby that missed entries (the main server restarted, or dropped entries it no longer keeps)
 * takes a new copy at once, at most every {@link #GAP_SECONDS} seconds. The timed copy every
 * {@link #COPY_SECONDS} seconds keeps the journal file short.
 * <p>
 * <b>Terms and the witness.</b> Each server in charge has a term number, kept in
 * standby/&lt;venue&gt;.term; a takeover uses the main server's term plus one. With a witness
 * ({@value #WITNESS_VARIABLE}, see {@link Witness}) the standby takes over only when the witness
 * grants it the venue, which it does only once the main server has stopped renewing its lease, so
 * the two never both take changes. The main server's side is {@link Failover}.
 * <p>
 * <b>Handing back.</b> {@link #handover} asks the main server to pause changes and hand over; the
 * standby fetches a last copy and takes over at once with the next term.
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
    /** Seconds between copies when the standby missed journal entries and needs a new copy at once (property crowdwatch.standbyGap, 0 to 60; default 2). */
    public static final int GAP_SECONDS = Math.min(60, Math.max(0, Integer.getInteger("crowdwatch.standbyGap", 2)));
    /** The request header carrying the standby key. */
    public static final String HEADER = "X-Standby-Key";
    /** Response headers of a copy: the main server's term and its change count when the copy was made. */
    public static final String TERM_HEADER = "X-Standby-Term", CHANGES_HEADER = "X-Standby-Changes";
    /** Environment variable and system property holding the witness's address, the same on both servers. */
    public static final String WITNESS_VARIABLE = "CROWDWATCH_WITNESS", WITNESS_PROPERTY = "crowdwatch.witness";

    static final String KEY_CHECK_ENTRY = "key-check.txt",
            ACCOUNTS_ENTRY = "accounts.txt",
            JOURNAL_ENTRY = "journal.txt",
            DB_PREFIX = "db/";

    /** @return the standby key from the property or the environment, or null if none is set */
    public static String key() {
        String k = System.getProperty(KEY_PROPERTY);
        if (k == null || k.isBlank()) k = System.getenv(KEY_VARIABLE);
        return k == null || k.isBlank() ? null : k.trim();
    }

    /** @return the witness's address from the property or the environment, or null if none is set */
    public static String witness() {
        String w = System.getProperty(WITNESS_PROPERTY);
        if (w == null || w.isBlank()) w = System.getenv(WITNESS_VARIABLE);
        return w == null || w.isBlank() ? null : trimSlash(w.trim());
    }

    /** @return why a standby cannot start with the current settings, or null if it can */
    public static String setupProblem() {
        if (key() == null) return "set the same " + KEY_VARIABLE + " here and on the main server.";
        if (witness() == null)
            return "a standby needs a witness: set " + WITNESS_VARIABLE
                    + " to the witness's address here and on the main server."
                    + " Without one, a network split between the two servers would leave both in charge.";
        return null;
    }

    static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** @return the term this computer last served the venue with, or 1 if it never took over */
    public static long term(Path dataFolder, String code) {
        try {
            return Math.max(
                    1,
                    Long.parseLong(Files.readString(stateFile(dataFolder, code, ".term"))
                            .trim()));
        } catch (IOException | NumberFormatException e) {
            return 1;
        }
    }

    static void saveTerm(Path dataFolder, String code, long term) throws IOException {
        SafeFile.write(stateFile(dataFolder, code, ".term"), term + "\n");
    }

    /** @return this computer's name as a lease holder at the witness, made once and kept */
    public static String holder(Path dataFolder, String code) {
        Path f = stateFile(dataFolder, code, ".id");
        try {
            if (Files.exists(f)) return Files.readString(f).trim();
            String id = java.util.UUID.randomUUID().toString();
            SafeFile.write(f, id + "\n");
            return id;
        } catch (IOException e) {
            return "server-" + ProcessHandle.current().pid();
        }
    }

    private static Path stateFile(Path dataFolder, String code, String ending) {
        return dataFolder.resolve("standby").resolve(Database.safeName(code) + ending);
    }

    /** The status and body of an answer, or a status of -1 when nothing answered. */
    static final class Answer {
        final int code;
        final String body;

        Answer(int code, String body) {
            this.code = code;
            this.body = body;
        }

        boolean answered() {
            return code >= 0;
        }

        long number(String field) {
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("\"" + field + "\":(-?\\d+)")
                    .matcher(body);
            return mt.find() ? Long.parseLong(mt.group(1)) : -1;
        }

        String text(String field) {
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("\"" + field + "\":\"([^\"]*)\"")
                    .matcher(body);
            return mt.find() ? mt.group(1) : null;
        }
    }

    static Answer send(HttpClient http, String url, String key, String form, long timeoutMillis) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(timeoutMillis));
            if (key != null) b.header(HEADER, key);
            if (form == null) b.GET();
            else
                b.header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form));
            HttpResponse<String> r =
                    Http.send(http, b.build(), HttpResponse.BodyHandlers.ofString(), Duration.ofMillis(timeoutMillis));
            return new Answer(r.statusCode(), r.body());
        } catch (IOException | IllegalArgumentException e) {
            return new Answer(-1, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Answer(-1, "");
        }
    }

    static String form(String... pairs) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k + 1 < pairs.length; k += 2)
            sb.append(k > 0 ? "&" : "")
                    .append(pairs[k])
                    .append('=')
                    .append(java.net.URLEncoder.encode(pairs[k + 1], StandardCharsets.UTF_8));
        return sb.toString();
    }

    static HttpClient client(long connectMillis) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofMillis(Math.max(1000, connectMillis)))
                .build();
    }

    /**
     * Asks the witness for the venue for a term: granted only while nobody else holds an unexpired
     * lease and no higher term was granted.
     */
    static Answer lease(
            HttpClient http,
            String witness,
            String key,
            String code,
            String holder,
            long term,
            long millis,
            boolean release,
            long timeoutMillis) {
        return send(
                http,
                witness + "/witness/lease",
                key,
                form(
                        "venue",
                        Database.safeName(code),
                        "holder",
                        holder,
                        "term",
                        Long.toString(term),
                        "millis",
                        Long.toString(millis),
                        "release",
                        release ? "1" : "0"),
                timeoutMillis);
    }

    /**
     * Asks the main server to pause changes and hand the venue to its standby, which takes over at
     * once with a last copy (the switch back after a takeover).
     *
     * @return the main server's message
     */
    public static String handover(String mainUrl, String key) {
        Answer a = send(client(5000), trimSlash(mainUrl) + "/api/standby/handover", key, "", 30_000);
        if (!a.answered()) return "the main server at " + mainUrl + " did not answer";
        String msg = a.text("message");
        return a.code == 200 ? msg : "refused (" + a.code + "): " + msg;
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
        Files.writeString(dir.resolve(JOURNAL_ENTRY), db.copyMarked(dir.toFile()));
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
        if (Files.exists(prepared.resolve(JOURNAL_ENTRY))) {
            z.putNextEntry(new ZipEntry(JOURNAL_ENTRY));
            Files.copy(prepared.resolve(JOURNAL_ENTRY), z);
            z.closeEntry();
        }
        Path root = prepared.resolve(db.folderName());
        try (java.util.stream.Stream<Path> all = Files.walk(root)) {
            for (Path p : (Iterable<Path>) all::iterator) {
                if (Files.isDirectory(p)) continue;
                z.putNextEntry(new ZipEntry(DB_PREFIX + db.folderName() + "/"
                        + root.relativize(p).toString().replace('\\', '/')));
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
        } catch (IOException ignored) {
        }
    }

    private final String primary, key, code;
    private final Path data;
    private final long copyMillis, checkMillis;
    private final int misses;
    private final Consumer<String> log;
    private final HttpClient http;
    private String witness, holder;
    private long gapMillis = GAP_SECONDS * 1000L, nextCopy = millis(), lastFetch = millis() - 3_600_000, latest = -1,
            mainTerm = 1, newTerm;
    // the journal followed: its epoch (null: not following, a copy is due) and the next entry wanted
    private String epoch;
    private long next;
    private int missed, port, streamed;
    private boolean https, needCopy, handingOver, longPolled, warnedNoCopy, warnedWitness;
    private volatile boolean stopped;
    private volatile LocalDateTime lastCopy;
    // the number of the main server's last answer, and until when we promised not to take over (System.nanoTime)
    private long answer = -1, promisedUntil;
    // what the server that takes over tells the control room, and when the main server last answered
    private String note;
    private LocalDateTime heard;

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
    public Standby(
            String primaryUrl,
            String key,
            Path dataFolder,
            String code,
            long copyMillis,
            long checkMillis,
            int misses,
            Consumer<String> log) {
        this.primary = primaryUrl.endsWith("/") ? primaryUrl.substring(0, primaryUrl.length() - 1) : primaryUrl;
        this.key = key;
        this.data = dataFolder.toAbsolutePath().normalize();
        this.code = Database.safeName(code);
        this.copyMillis = copyMillis;
        this.checkMillis = checkMillis;
        this.misses = misses;
        this.log = log;
        this.http = client(checkMillis);
        this.mainTerm = term(data, code);
    }

    /** Takes over only when this witness grants the venue; null for no witness. */
    public Standby witness(String url) {
        witness = url == null ? null : trimSlash(url);
        holder = holder(data, code);
        // this program may have been started again just after it made a promise it knows nothing of
        promisedUntil = System.nanoTime() + checkMillis * misses * 1_000_000;
        return this;
    }

    /** Sets the shortest time between copies taken because journal entries were missed. */
    public Standby gap(long millis) {
        gapMillis = Math.max(0, millis);
        return this;
    }

    /** Tells the main server where this computer will serve after a takeover, so it can step down to it later. */
    public Standby serving(int port, boolean https) {
        this.port = port;
        this.https = https;
        return this;
    }

    /** Tells the main server which keys this computer will serve with after a takeover ({@link #keysMark}). */
    public Standby keys(String control, String scout, boolean open) {
        keys = keysMark(key, control, scout, open);
        return this;
    }

    // which keys this computer serves with, as the main server compares it; null if it was not told
    private String keys;

    /**
     * Which keys a server was started with, without giving them away: "control.scout.open", each key as a mark that only a
     * server with the same standby key can compare. A standby without the main server's keys would turn sensors and phones
     * away when it is needed most.
     */
    static String keysMark(String standbyKey, String control, String scout, boolean open) {
        return mark(standbyKey, "control", control) + "." + mark(standbyKey, "scout", scout) + "." + (open ? "open" : "closed");
    }

    private static String mark(String standbyKey, String name, String k) {
        if (k == null || k.isBlank()) return "none";
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(standbyKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] h = mac.doFinal((name + " key " + k).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the term this standby took over with, or 0 before a takeover */
    public long newTerm() {
        return newTerm;
    }

    /** @return where the newest good copy is kept */
    public Path copyFile() {
        return data.resolve("standby").resolve(code + ".zip");
    }

    /** @return where the changes made after the copy are kept */
    public Path journalFile() {
        return data.resolve("standby").resolve(code + ".journal");
    }

    /** @return when the newest good copy was taken, or null if none was taken since this standby started */
    public LocalDateTime lastCopy() {
        return lastCopy;
    }

    /** @return what the control room must know after the takeover */
    public String note() {
        return note;
    }

    // the timer of the running program: setting the computer's clock changes nothing here
    private static long millis() {
        return System.nanoTime() / 1_000_000;
    }

    /** Stops {@link #watch} after its current step. */
    public void stop() {
        stopped = true;
    }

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
            HttpRequest rq = HttpRequest.newBuilder(URI.create(primary + "/api/standby/copy"))
                    .header(HEADER, key)
                    .GET()
                    .build();
            lastFetch = millis();
            int[] silent = {0};
            // a large copy may take minutes; a main server that dies meanwhile is noticed as fast as otherwise
            HttpResponse<Path> r = Http.download(
                    http, rq, tmp, Duration.ofMinutes(2), () -> (silent[0] = primaryAnswers() ? 0 : silent[0] + 1) >= misses);
            if (r.statusCode() != 200)
                return "the main server answered " + r.statusCode()
                        + (r.statusCode() == 401 ? " (the standby keys differ)" : "");
            String why = verify(tmp);
            if (why != null) return why;
            Files.move(tmp, copyFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            lastCopy = LocalDateTime.now();
            mainTerm = Math.max(
                    mainTerm, Long.parseLong(r.headers().firstValue(TERM_HEADER).orElse("1")));
            latest = Math.max(
                    latest,
                    Long.parseLong(r.headers().firstValue(CHANGES_HEADER).orElse("-1")));
            follow(mark(copyFile()));
            return null;
        } catch (IOException e) {
            return "no copy: " + (e.getMessage() == null ? "the main server did not answer" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    // null if the zip is complete, holds the venue's database and passes the key check
    private String verify(Path zip) throws IOException {
        String check = null;
        boolean service = false;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                String n = e.getName();
                if (target(n) == null && !n.equals(KEY_CHECK_ENTRY) && !n.equals(JOURNAL_ENTRY))
                    return "the copy holds an unexpected file " + n;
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
            return "this computer's data key differs from the main server's: copy its data.key here or set "
                    + crowdwatch.db.FieldCipher.KEY_VARIABLE;
        return null;
    }

    // the journal epoch and the last entry a copy holds, or null if it names none
    private static String[] mark(Path zip) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry())
                if (e.getName().equals(JOURNAL_ENTRY)) {
                    String[] m = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                            .trim()
                            .split(":");
                    return m.length == 2 && m[1].matches("\\d+") ? m : null;
                }
        }
        return null;
    }

    // entries of the journal file after a copy's mark, in order and without gaps: {seq, Base64 text}
    private crowdwatch.ds.LinkedList<String[]> after(String[] mark) throws IOException {
        crowdwatch.ds.LinkedList<String[]> out = new crowdwatch.ds.LinkedList<>();
        if (mark == null || !Files.exists(journalFile())) return out;
        long want = Long.parseLong(mark[1]) + 1;
        for (String line : Files.readAllLines(journalFile())) {
            String[] f = line.split("\t");
            if (f.length != 3 || !f[0].equals(mark[0]) || !f[1].matches("\\d+")) continue;
            long seq = Long.parseLong(f[1]);
            if (seq < want) continue;
            if (seq > want) break;
            out.addLast(new String[] {f[1], f[2]});
            want++;
        }
        return out;
    }

    // after a new copy: keeps the journal entries it does not hold and follows on from them
    private void follow(String[] mark) throws IOException {
        crowdwatch.ds.LinkedList<String[]> keep = after(mark);
        Path tmp = journalFile().resolveSibling(code + ".journal.part");
        StringBuilder sb = new StringBuilder();
        for (String[] e : keep)
            sb.append(mark[0])
                    .append('\t')
                    .append(e[0])
                    .append('\t')
                    .append(e[1])
                    .append('\n');
        Files.writeString(tmp, sb);
        Files.move(tmp, journalFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        needCopy = false;
        epoch = mark == null ? null : mark[0];
        next = mark == null ? 0 : Long.parseLong(mark[1]) + 1 + keep.size();
    }

    // writes entries to the end of the journal file and forces them to disk
    private void keep(String ep, long first, crowdwatch.ds.LinkedList<String> texts) throws IOException {
        StringBuilder sb = new StringBuilder();
        long seq = first;
        for (String t : texts)
            sb.append(ep).append('\t').append(seq++).append('\t').append(t).append('\n');
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                journalFile(),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND)) {
            ch.write(java.nio.ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.UTF_8)));
            ch.force(true);
        }
    }

    // where a zip entry goes on takeover, or null if it is not one this standby accepts
    private Path target(String name) {
        Path t;
        if (name.equals(ACCOUNTS_ENTRY)) t = data.resolve("accounts.txt");
        else if (name.startsWith(DB_PREFIX + code + "/") && !name.endsWith("/"))
            t = data.resolve(name.substring(DB_PREFIX.length()));
        else return null;
        t = t.normalize();
        return t.startsWith(data.resolve(code)) || t.equals(data.resolve("accounts.txt")) ? t : null;
    }

    /** @return true if the main server answered /health at all, whatever its status */
    public boolean primaryAnswers() {
        try {
            HttpRequest rq = HttpRequest.newBuilder(URI.create(primary + "/health"))
                    .timeout(Duration.ofMillis(Math.max(1000, checkMillis)))
                    .GET()
                    .build();
            Http.send(http, rq, HttpResponse.BodyHandlers.discarding(), Duration.ofMillis(Math.max(1000, checkMillis)));
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    // the long poll: true if the main server answered at all; keeps the journal entries it sends and notes a handover
    // request
    private boolean poll(long waitMillis) throws IOException {
        String q = "?since=" + latest + "&wait=" + waitMillis + "&answer=" + answer + "&promise=" + checkMillis * misses
                + (port > 0 ? "&port=" + port + "&https=" + (https ? 1 : 0) : "")
                + (keys == null ? "" : "&keys=" + keys)
                + (epoch != null
                        ? "&epoch=" + java.net.URLEncoder.encode(epoch, StandardCharsets.UTF_8) + "&from=" + next
                        : "");
        Answer a =
                send(http, primary + "/api/standby/changes" + q, key, null, waitMillis + Math.max(1000, checkMillis / 2));
        longPolled = a.code == 200;
        streamed = 0;
        if (!a.answered()) return false;
        if (a.code == 200) {
            latest = Math.max(latest, a.number("changes"));
            mainTerm = Math.max(mainTerm, a.number("term"));
            handingOver = a.body.contains("\"handover\":true");
            answer = a.number("answer");
            promisedUntil = System.nanoTime() + checkMillis * misses * 1_000_000;
            heard = LocalDateTime.now().withNano(0);
            if (epoch != null && a.body.contains("\"gone\":true")) {
                epoch = null;
                needCopy = true;
            }
            java.util.regex.Matcher es = java.util.regex.Pattern.compile("\"entries\":\\[([^\\]]*)\\]")
                    .matcher(a.body);
            if (epoch != null && es.find() && a.number("next") == next) {
                crowdwatch.ds.LinkedList<String> texts = new crowdwatch.ds.LinkedList<>();
                for (String t : es.group(1).split(","))
                    if (t.length() > 2) texts.addLast(t.substring(1, t.length() - 1));
                keep(epoch, next, texts);
                next += texts.size();
                streamed = texts.size();
            }
        }
        return true;
    }

    // asks the witness for the next term; null if granted (or no witness), otherwise why not
    private String claim(boolean handover) throws IOException {
        long term = mainTerm + 1;
        if (!handover && witness != null && System.nanoTime() - promisedUntil < 0)
            return "the main server may still count on this computer, not taking over";
        if (witness != null) {
            Answer a = lease(
                    http, witness, key, code, holder, term, checkMillis * misses, false, Math.max(1000, checkMillis));
            if (!a.answered()) return "the witness does not answer either, not taking over";
            if (a.code != 200)
                return handover
                        ? "the witness has not released the venue yet"
                        : "the witness still hears from the main server, not taking over";
        }
        saveTerm(data, code, term);
        newTerm = term;
        return null;
    }

    private String status(String s) {
        log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: " + s);
        return s;
    }

    /**
     * One step: fetches a copy when one is due (a change was reported, or the timed copy), then
     * polls the main server, and takes over after {@code misses} polls in a row without an answer
     * if a good copy exists and the witness, if any, grants the venue. When the main server is
     * handing over, it fetches a last copy and takes over at once.
     *
     * @return "copied", "watching", "missed N of M", "no copy, not taking over", a witness refusal or "took over"
     */
    public String step() throws IOException {
        long now = millis();
        String status = "watching";
        if (handingOver) {
            String why = fetchCopy();
            if (why != null) return status("handover: no last copy - " + why);
            why = claim(true);
            if (why != null) return status(why);
            takeOver();
            log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server handed over; serving with term "
                    + newTerm);
            return "took over";
        }
        if (now >= nextCopy || (needCopy && now >= lastFetch + gapMillis)) {
            String why = fetchCopy();
            // without a good copy this computer cannot take over: after a failure it tries again soon, not at the next
            // regular time
            if (why != null) nextCopy = millis() + Math.min(copyMillis, Math.max(gapMillis, checkMillis));
            else if (now >= nextCopy) nextCopy = now + copyMillis;
            if (why == null) status = "copied";
            else log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: copy not kept - " + why);
        }
        // once it did not answer, only whether it is there matters: it is asked for an answer at once
        long wait = missed > 0 ? 0 : needCopy ? Math.max(0, lastFetch + gapMillis - millis()) : checkMillis;
        if (poll(wait)) {
            if (missed > 0) log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server answers again");
            missed = 0;
            warnedNoCopy = false;
            warnedWitness = false;
            return handingOver ? "handover requested" : streamed > 0 && status.equals("watching") ? "streamed" : status;
        }
        missed++;
        if (missed < misses) {
            log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server did not answer (" + missed + " of "
                    + misses + ")");
            return "missed " + missed + " of " + misses;
        }
        if (!Files.exists(copyFile())) {
            if (!warnedNoCopy)
                log.accept(LocalDateTime.now().withNano(0)
                        + "  STANDBY: the main server is down but there is no copy yet - not taking over");
            warnedNoCopy = true;
            return "no copy, not taking over";
        }
        String why = claim(false);
        if (why != null) {
            if (!warnedWitness)
                log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: the main server is down for this computer but "
                        + why.replace(", not taking over", " - not taking over"));
            warnedWitness = true;
            return why;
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
            long began = millis();
            if (step().equals("took over")) return true;
            // sooner after a miss, and soonest while only the witness's word is missing
            long pace = missed == 0 ? checkMillis : missed < misses ? checkMillis / 2 : Math.min(1000, checkMillis);
            long rest = pace - (millis() - began);
            if (rest > 0 && (!longPolled || missed > 0)) Thread.sleep(rest);
        }
        return false;
    }

    /**
     * Moves this computer's old database and accounts file aside and unpacks the newest good copy
     * in their place, ready for the server to load.
     */
    public void takeOver() throws IOException {
        Path aside = data.resolve("standby")
                .resolve("before-takeover-"
                        + LocalDateTime.now().withNano(0).toString().replace(':', '-'));
        Path db = data.resolve(code), acc = data.resolve("accounts.txt");
        if (Files.exists(db)) {
            Files.createDirectories(aside);
            Files.move(db, aside.resolve(code));
        }
        // the copy of the accounts file goes too: it must not bring this computer's old users back
        for (String users : new String[] {"accounts.txt", "accounts.txt.copy"})
            if (Files.exists(data.resolve(users))) {
                Files.createDirectories(aside);
                Files.move(data.resolve(users), aside.resolve(users));
            }
        try (InputStream raw = Files.newInputStream(copyFile());
                ZipInputStream in = new ZipInputStream(raw)) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                Path t = target(e.getName());
                if (t == null) continue;
                Files.createDirectories(t.getParent());
                Files.copy(in, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        int applied = 0;
        String lost = "";
        Database restored = new Database(db.toString());
        for (String[] e : after(mark(copyFile()))) {
            String text = new String(java.util.Base64.getDecoder().decode(e[1]), StandardCharsets.UTF_8);
            byte[] accounts = crowdwatch.db.Journal.accountsOf(text);
            try {
                if (accounts != null) Files.write(acc, accounts);
                else restored.replay(text);
            } catch (java.sql.SQLException | RuntimeException ex) {
                log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: change " + e[0]
                        + " after the copy could not be applied (" + Database.explain(ex)
                        + "); later changes are left out");
                lost = ". Changes made shortly before that could not be taken over: check what was entered last";
                break;
            }
            applied++;
        }
        if (Files.exists(acc)) SafeFile.ownerOnly(acc);
        LocalDateTime taken = LocalDateTime.ofInstant(
                        Files.getLastModifiedTime(copyFile()).toInstant(), java.time.ZoneId.systemDefault())
                .withNano(0);
        note = "This server TOOK OVER from " + primary
                + (handingOver ? ", which handed over" : ", which did not answer any more")
                + ". It has what was entered until " + (heard == null ? taken : heard).toLocalTime() + lost
                + ". Consoles and devices use this server's address from now on";
        log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: TAKING OVER " + code + " with the copy of " + taken
                + " and the " + applied + " changes sent after it"
                + (Files.exists(aside) ? "; this computer's old data is in " + aside : ""));
    }
}
