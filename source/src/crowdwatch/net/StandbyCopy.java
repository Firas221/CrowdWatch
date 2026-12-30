package crowdwatch.net;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.db.Database;
import crowdwatch.db.Journal;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.Folders;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The copy of a venue that a standby keeps, from the main server's disk to its place at a takeover.
 * <p>
 * <b>Main server.</b> {@link #make} copies the database while it is in use, and {@link #write} sends it as a zip with the
 * users file, a key check and the number of the newest journal entry it holds.
 * <p>
 * <b>Standby.</b> A zip that arrived is checked ({@link #check}) and takes the place of the one before ({@link #keep});
 * the journal entries that come after it go into a file next to it ({@link #add}). At a takeover both are made ready
 * first ({@link #prepare}), which can fail, and only moved into place once the venue was granted ({@link #putInPlace}).
 */
final class StandbyCopy {
    static final String KEY_CHECK_ENTRY = "key-check.txt",
            ACCOUNTS_ENTRY = "accounts.txt",
            JOURNAL_ENTRY = "journal.txt",
            DB_PREFIX = "db/";
    // the users files of a computer; the copy of the file must not bring its old users back
    private static final String[] USERS = {"accounts.txt", "accounts.txt.copy"};

    private final Path data, folder;
    private final String code;
    private final Consumer<String> log;

    /**
     * @param data the standby's crowdwatch-data folder
     * @param code the venue's safe code, which is the name of its database folder
     */
    StandbyCopy(Path data, String code, Consumer<String> log) {
        this.data = data;
        this.folder = data.resolve("standby");
        this.code = code;
        this.log = log;
    }

    private void say(String what) {
        log.accept(LocalDateTime.now().withNano(0) + "  STANDBY: " + what);
    }

    // ---------------------------------------------------------------- the main server

    /**
     * Saves the venue and makes an online copy of its database in a new folder next to it.
     *
     * @return the folder holding the copy, to be deleted after sending
     */
    static Path make(Database db, CrowdMonitor m, Path dataFolder) throws java.sql.SQLException, IOException {
        db.save(m);
        Path dir = dataFolder.resolve("standby-out").resolve(Long.toString(System.nanoTime()));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(JOURNAL_ENTRY), db.copyMarked(dir.toFile()));
        return dir;
    }

    /** Writes a copy that was made, the accounts file and the key check as a zip. */
    static void write(Path made, Database db, Path accountsFile, OutputStream out) throws IOException {
        ZipOutputStream z = new ZipOutputStream(out);
        z.putNextEntry(new ZipEntry(KEY_CHECK_ENTRY));
        z.write(db.keyCheck().getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
        if (accountsFile != null && Files.exists(accountsFile)) {
            z.putNextEntry(new ZipEntry(ACCOUNTS_ENTRY));
            Files.copy(accountsFile, z);
            z.closeEntry();
        }
        if (Files.exists(made.resolve(JOURNAL_ENTRY))) {
            z.putNextEntry(new ZipEntry(JOURNAL_ENTRY));
            Files.copy(made.resolve(JOURNAL_ENTRY), z);
            z.closeEntry();
        }
        Path root = made.resolve(db.folderName());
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

    // ---------------------------------------------------------------- the standby: keeping it

    /** @return where the newest good copy is kept */
    Path file() {
        return folder.resolve(code + ".zip");
    }

    /** @return where the changes made after the copy are kept */
    Path journalFile() {
        return folder.resolve(code + ".journal");
    }

    /** @return a new file for a copy that is being fetched */
    Path arriving() throws IOException {
        Files.createDirectories(folder);
        return folder.resolve(code + ".zip.part");
    }

    /**
     * Reads a zip that arrived to its end, without keeping it in memory: after months of use it is hundreds of megabytes.
     *
     * @return null if it is complete, holds the venue's database and can be read with this computer's data key
     */
    String check(Path zip) throws IOException {
        String keyCheck = null;
        boolean service = false;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                String n = e.getName();
                if (target(n) == null && !n.equals(KEY_CHECK_ENTRY) && !n.equals(JOURNAL_ENTRY))
                    return "the copy holds an unexpected file " + n;
                if (n.equals(KEY_CHECK_ENTRY)) keyCheck = new String(in.readNBytes(4096), StandardCharsets.UTF_8);
                in.transferTo(OutputStream.nullOutputStream());
                if (n.equals(DB_PREFIX + code + "/service.properties")) service = true;
            }
        } catch (java.util.zip.ZipException e) {
            return "the copy is damaged: " + e.getMessage();
        }
        if (!service) return "the copy has no database for " + code;
        if (keyCheck == null) return "the copy has no key check";
        if (!new Database(data.resolve(code).toString()).keyMatches(keyCheck))
            return "the standby's data key is not the main server's: copy the main server's data.key to the standby, or set "
                    + crowdwatch.db.FieldCipher.KEY_VARIABLE + " to the same key on both";
        return null;
    }

    /** Where a journal is followed: its epoch, the first entry after the copy, and the next one that is wanted. */
    record Position(String epoch, long first, long next) {}

    /**
     * Puts a zip that was checked in the place of the copy before, and drops the journal entries it holds.
     *
     * @return from where the journal is followed now, or null if the main server keeps none
     */
    Position keep(Path zip) throws IOException {
        Files.move(zip, file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        String[] mark = mark();
        LinkedList<String[]> entries = entries(mark);
        StringBuilder sb = new StringBuilder();
        for (String[] e : entries)
            sb.append(mark[0]).append('\t').append(e[0]).append('\t').append(e[1]).append('\n');
        Path tmp = folder.resolve(code + ".journal.part");
        Files.writeString(tmp, sb);
        Files.move(tmp, journalFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        if (mark == null) return null;
        long first = Long.parseLong(mark[1]) + 1;
        return new Position(mark[0], first, first + entries.size());
    }

    /** Writes journal entries (Base64) to the end of the file and forces them to the disk. */
    void add(String epoch, long first, LinkedList<String> texts) throws IOException {
        StringBuilder sb = new StringBuilder();
        long seq = first;
        for (String t : texts)
            sb.append(epoch).append('\t').append(seq++).append('\t').append(t).append('\n');
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                journalFile(),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND)) {
            ch.write(java.nio.ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.UTF_8)));
            ch.force(true);
        }
    }

    // the journal epoch and the last entry the copy holds, or null if it names none
    private String[] mark() throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(file()))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry())
                if (e.getName().equals(JOURNAL_ENTRY)) {
                    String[] m = new String(in.readNBytes(4096), StandardCharsets.UTF_8).trim().split(":");
                    return m.length == 2 && m[1].matches("\\d+") ? m : null;
                }
        }
        return null;
    }

    // entries of the journal file after a copy's mark, in order and without gaps: {seq, Base64 text}
    private LinkedList<String[]> entries(String[] mark) throws IOException {
        LinkedList<String[]> out = new LinkedList<>();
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

    /** @return what is wrong if the disk has too little room to unpack the copy, otherwise null */
    String room() {
        long needs = 0;
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(file().toFile())) {
            for (java.util.Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); )
                needs += Math.max(0, e.nextElement().getSize());
        } catch (IOException e) {
            return "its copy cannot be read: " + e.getMessage();
        }
        return room(needs, data.toFile().getUsableSpace());
    }

    static String room(long needs, long free) {
        long all = needs + needs / 5; // and something to work with
        return free <= 0 || free > all
                ? null
                : "its disk is too full to take over: it needs about " + ((all >> 20) + 1) + " MB";
    }

    // ---------------------------------------------------------------- the standby: a takeover

    // which copy and how many changes are ready (null: nothing is)
    private String ready;
    // how many of the changes after the copy could be run, and what the control room is told if not all could
    private int applied;
    private String lost = "";

    // unpacked here, everything only has to be moved at a takeover
    private Path readyFolder() {
        return folder.resolve("ready");
    }

    private String state() throws IOException {
        return Files.getLastModifiedTime(file()) + " " + entries(mark()).size();
    }

    /** @return true if the newest copy with the changes after it only has to be moved into place */
    boolean isReady() throws IOException {
        return ready != null && ready.equals(state());
    }

    /** The main server answers again: what was made ready is out of date. */
    void forget() {
        if (ready == null) return;
        ready = null;
        Folders.delete(readyFolder());
    }

    /**
     * Unpacks the copy and runs the changes that came after it.
     *
     * @return null if everything is ready, otherwise why this computer cannot take over
     */
    String prepare() {
        Folders.delete(readyFolder());
        ready = null;
        databaseInPlace = usersInPlace = false;
        try {
            String state = state();
            unpack();
            ready = state;
            return null;
        } catch (IOException | RuntimeException e) {
            Folders.delete(readyFolder()); // it may be the room on the disk that was missing
            return "the copy cannot be put into place (" + e.getMessage() + "), not taking over";
        }
    }

    private void unpack() throws IOException {
        Path to = readyFolder(), users = to.resolve("users").resolve("accounts.txt");
        Files.createDirectories(users.getParent());
        try (InputStream raw = Files.newInputStream(file());
                ZipInputStream in = new ZipInputStream(raw)) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                Path t = target(e.getName());
                if (t == null) continue;
                t = e.getName().equals(ACCOUNTS_ENTRY) ? users : to.resolve(data.relativize(t));
                Files.createDirectories(t.getParent());
                Files.copy(in, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        run(entries(mark()), to.resolve(code), users);
    }

    // runs the changes after the copy, up to the first that cannot be run
    private void run(LinkedList<String[]> entries, Path db, Path users) throws IOException {
        applied = 0;
        lost = "";
        LinkedList<String> changes = new LinkedList<>(), numbers = new LinkedList<>();
        LinkedList<Object[]> files = new LinkedList<>(); // {the users file, how many changes came before it}
        for (String[] e : entries) {
            String text = new String(java.util.Base64.getDecoder().decode(e[1]), StandardCharsets.UTF_8);
            byte[] accounts = Journal.accountsOf(text);
            if (accounts != null) files.addLast(new Object[] {accounts, changes.size()});
            else {
                changes.addLast(text);
                numbers.addLast(e[0]);
            }
        }
        if (!changes.isEmpty()) {
            Database unpacked = new Database(db.toString());
            try {
                applied = unpacked.replay(changes);
            } catch (java.sql.SQLException | RuntimeException ex) {
                applied = ex instanceof Database.Unreplayed u ? u.before : 0;
                say("change " + numbers.toArray(new String[0])[applied] + " after the copy could not be applied ("
                        + Database.explain(ex) + "); later changes are left out");
                lost = ". Changes made shortly before that could not be taken over: check what was entered last";
            } finally {
                unpacked.close(); // its files are moved next
            }
        }
        int before = applied;
        for (Object[] u : files)
            if ((int) u[1] <= before) {
                Files.write(users, (byte[]) u[0]);
                applied++;
            }
    }

    /**
     * Moves this computer's old database and users aside, and what was made ready into their place, for the server to load.
     * If something goes wrong it can be called again, and goes on where it was.
     *
     * @return in words what was done, for the log
     */
    String putInPlace() throws IOException {
        Path aside = folder.resolve("before-takeover-" + LocalDateTime.now().withNano(0).toString().replace(':', '-'));
        Path users = readyFolder().resolve("users").resolve("accounts.txt"), to = data.resolve("accounts.txt");
        if (!databaseInPlace) {
            aside(data.resolve(code), aside);
            Folders.move(readyFolder().resolve(code), data.resolve(code));
            databaseInPlace = true;
        }
        if (!usersInPlace) {
            for (String name : USERS) aside(data.resolve(name), aside);
            if (Files.exists(users)) Folders.move(users, to);
            usersInPlace = true;
        }
        if (Files.exists(to)) SafeFile.ownerOnly(to);
        Folders.delete(readyFolder());
        ready = null;
        return "with the copy of " + made() + " and the " + applied + " changes sent after it"
                + (Files.exists(aside) ? "; this computer's old data is in " + aside : "");
    }

    // how far the last step got
    private boolean databaseInPlace, usersInPlace;

    private static void aside(Path old, Path aside) throws IOException {
        if (!Files.exists(old)) return;
        Files.createDirectories(aside);
        Folders.move(old, aside.resolve(old.getFileName()));
        if (Files.exists(old)) throw new IOException(old + " is in use");
    }

    /** @return when the copy was made */
    LocalDateTime made() throws IOException {
        return LocalDateTime.ofInstant(Files.getLastModifiedTime(file()).toInstant(), java.time.ZoneId.systemDefault())
                .withNano(0);
    }

    /** @return what the control room is told if changes were lost, otherwise "" */
    String lost() {
        return lost;
    }
}
