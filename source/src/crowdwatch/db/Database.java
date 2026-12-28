package crowdwatch.db;

import java.io.File;
import java.sql.*;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Incident;
import crowdwatch.util.SafeFile;
import java.util.Locale;

/**
 * Saves and loads the complete state of one venue in an embedded Apache Derby database.
 * <p>
 * Each venue has its own database folder (crowdwatch-data/&lt;code&gt;). The venue profile text
 * is stored as well, so a saved venue can be restored even if its .venue file is gone.
 * A save replaces all rows in one transaction, so a failed save leaves the previous copy intact.
 */
public class Database {
    static {
        // drivers are looked up once, by the first thread that asks and with its class loader: here, where Derby is
        // seen, and not later on a thread of the web server, which may not see it
        DriverManager.getDrivers();
    }

    // deletion order: child tables before the tables they reference
    private static final String[] TABLES = {
        "history", "alerts", "incidents", "unit_skills", "units", "area_state", "venue", "counters", "state", "messages",
        "inbox"
    };
    /** Days the minute-by-minute counts (frames) are kept for replay and reports. */
    public static final int FRAME_DAYS = 90;

    private static final Table.Personal[] INCIDENT_TEXTS = {
                new Table.Personal(4, Schema.DETAILS), new Table.Personal(5, Schema.CONTACT)
            },
            LINE_TEXT = {new Table.Personal(4, Schema.LINE)},
            MESSAGE_TEXT = {new Table.Personal(6, Schema.MESSAGE)},
            INBOX_TEXT = {new Table.Personal(6, Schema.INBOX)},
            NONE = {};
    // JDBC URL of the database folder
    private final String url;
    // last part of the folder path; must match the venue code being saved
    private final String folderName;

    /**
     * Prepares a database in a folder. Nothing is opened until the first save or load.
     * Derby's own log is written next to the folder.
     *
     * @param folder database folder; created on first use
     */
    @SuppressWarnings("this-escape") // Backups only asks for the folder, which is set by then
    public Database(String folder) {
        File f = new File(folder).getAbsoluteFile();
        try {
            SafeFile.privateFolder(f.getParentFile().toPath());
        } catch (java.io.IOException e) {
            // opening the database says so
        }
        // Derby reads this once, when its engine starts: the first database of the program decides; an explicit
        // -Dderby.stream.error.file (the tests give one outside their temporary folders) is kept
        if (System.getProperty("derby.stream.error.file") == null)
            System.setProperty("derby.stream.error.file", f.getPath() + ".log");
        this.url = "jdbc:derby:" + f.getPath() + ";create=true";
        this.folderName = f.getName();
        this.folder = f;
        this.backups = new Backups(this);
    }

    private final AuditTable audit = new AuditTable(this);
    private final Archive archive = new Archive(this);
    private final Loader loader = new Loader(this);

    /** @return the audit log in this database */
    public AuditTable audit() {
        return audit;
    }

    /** @return closed incidents and the counts of every minute, for reports, replay and data-protection requests */
    public Archive archive() {
        return archive;
    }

    // the database folder
    private final File folder;
    // encrypts incident details and contacts; made on first use
    private FieldCipher cipher;

    /** @return the cipher for personal fields (key from CROWDWATCH_DATA_KEY or crowdwatch-data/data.key) */
    synchronized FieldCipher cipher() {
        if (cipher == null) {
            try {
                cipher = FieldCipher.open(new File(folder.getParentFile(), "data.key").toPath());
            } catch (java.io.IOException e) {
                throw new IllegalStateException("the data key cannot be read or made: " + e.getMessage(), e);
            }
        }
        return cipher;
    }

    /** @return the key file used for this database's personal fields (unless CROWDWATCH_DATA_KEY is set) */
    public File keyFile() {
        return new File(folder.getParentFile(), "data.key");
    }

    /** @return true if a data key is set (CROWDWATCH_DATA_KEY) or its key file exists, without making one */
    public boolean hasDataKey() {
        String env = System.getenv(FieldCipher.KEY_VARIABLE);
        return (env != null && !env.isBlank()) || keyFile().exists();
    }

    /** @return a known text encrypted with this database's data key, for a standby to check its own key against */
    public String keyCheck() {
        return cipher().encrypt(KEY_CHECK);
    }

    /** @return true if this database's data key can read a {@link #keyCheck()} made elsewhere; never makes a key */
    public boolean keyMatches(String check) {
        if (!hasDataKey()) return false;
        try {
            return KEY_CHECK.equals(cipher().decrypt(check));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final String KEY_CHECK = "crowdwatch data key check";
    // this database's key check, stored with every save (made once: it is different each time it is encrypted)
    private String ownKeyCheck;

    // set once a standby follows this database: every committed change is noted in it
    private volatile Journal journal;

    /** Notes every change committed from now on in a {@link Journal}, for a standby to follow. @return the journal */
    public synchronized Journal keepJournal() {
        if (journal == null) journal = new Journal();
        return journal;
    }

    /** @return the journal, or null if none is kept */
    public Journal journal() {
        return journal;
    }

    /**
     * Copies the database like {@link #copyTo}, with no change committed during the copy.
     *
     * @return the journal's epoch and newest entry number that the copy holds ("epoch:number"), or "" if no journal is kept
     */
    public String copyMarked(File dir) throws SQLException {
        COPYING.lock();
        try {
            synchronized (this) {
                synchronized (audit.lock) { // no audit row lands between the copy and the mark
                    copyTo(dir);
                    Journal j = journal;
                    return j == null ? "" : j.epoch + ":" + j.last();
                }
            }
        } finally {
            COPYING.unlock();
        }
    }

    // so many journal entries go into one transaction: writing to the disk is what takes the time
    private static final int REPLAY = 500;

    /**
     * Runs journal entries in order (a standby catching up when it takes over), up to the first one that cannot be run.
     *
     * @param entries the texts of the entries
     * @return how many were run
     * @throws Unreplayed if one could not be run: those before it were, and are in the database
     */
    public synchronized int replay(LinkedList<String> entries) throws SQLException {
        String[] all = entries.toArray(new String[0]);
        synchronized (audit.lock) {
            try (Connection c = open()) {
                schema(c);
                c.setAutoCommit(false);
                for (int from = 0; from < all.length; from += REPLAY) {
                    int to = Math.min(all.length, from + REPLAY);
                    if (run(c, all, from, to) < to) // one of them is wrong: those before it go in one by one
                        for (int k = from; k < to; k++) if (run(c, all, k, k + 1) == k) throw new Unreplayed(k, failure);
                }
                return all.length;
            }
        }
    }

    // why the last entries could not be run
    private Exception failure;

    // runs entries as one transaction; returns "to", or "from" if nothing was changed
    private int run(Connection c, String[] entries, int from, int to) throws SQLException {
        try {
            for (int k = from; k < to; k++)
                for (Journal.Statement st : Journal.statements(entries[k])) Sql.run(c, st.sql(), st.rows(), null, false);
            c.commit();
            return to;
        } catch (SQLException | RuntimeException e) {
            failure = e;
            c.rollback();
            return from;
        }
    }

    /** One journal entry could not be run; those before it were. */
    public static final class Unreplayed extends SQLException {
        private static final long serialVersionUID = 1;
        /** How many entries were run before it. */
        public final int before;

        Unreplayed(int before, Exception why) {
            super(explain(why), why);
            this.before = before;
        }
    }

    /** @return the name of the database folder (the venue's safe code) */
    public String folderName() {
        return folderName;
    }

    /**
     * Copies the whole database, while it stays in use, into a folder (Derby's online backup). Saves go on meanwhile: the
     * copy holds what was saved up to some moment before it is finished. Only one copy is made at a time.
     *
     * @param dir an empty folder; the copy is made in dir/&lt;folder name&gt;
     * @return the copied database folder
     */
    public File copyTo(File dir) throws SQLException {
        dir.mkdirs();
        COPYING.lock();
        try (Connection c = open();
                java.sql.CallableStatement cs = c.prepareCall("CALL SYSCS_UTIL.SYSCS_BACKUP_DATABASE(?)")) {
            cs.setString(1, dir.getPath());
            cs.execute();
        } finally {
            COPYING.unlock();
        }
        return new File(dir, folderName);
    }

    // Held while a copy is made, and while a database is closed: Derby hangs for minutes if it is closed in the middle of a
    // copy. Taken before the Database lock and the lock for audit rows.
    private static final java.util.concurrent.locks.ReentrantLock COPYING = new java.util.concurrent.locks.ReentrantLock();

    // shuts down one database, or Derby altogether, when no copy is being made any more
    private static void shutdown(String url) {
        boolean alone = false;
        try {
            alone = COPYING.tryLock(2, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            DriverManager.getConnection(url + ";shutdown=true");
        } catch (SQLException expected) { // this is how Derby says that it is done
        } finally {
            if (alone) COPYING.unlock();
        }
    }

    private void encrypt(LinkedList<Object[]> rows, Table.Personal[] columns) {
        if (columns.length == 0 || rows.isEmpty()) return;
        FieldCipher c = cipher();
        for (Object[] r : rows) for (Table.Personal p : columns) r[p.at()] = c.encrypt((String) r[p.at()], p.width());
    }

    /**
     * Turns a venue code into a safe folder name: lower case, letters, digits, _ and - only.
     *
     * @return the folder name used for that venue's database
     */
    public static String safeName(String code) {
        return code.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }

    /**
     * Opens the database once to check it can be used, creating the tables if needed.
     * Call it before loading. The usual failure is that another CrowdWatch program (or a
     * second window on another computer sharing the folder) already has this venue open:
     * Derby allows only one program per database.
     *
     * @throws SQLException with Derby's reason if the database cannot be opened
     */
    public void check() throws SQLException {
        try (Connection c = open()) {
            schema(c);
        }
    }

    /**
     * Gives a short, readable reason for a database error, looking through the chain of
     * causes for Derby's "already booted" message.
     *
     * @return a message for the user
     */
    public static String explain(Throwable e) {
        if (inUse(e))
            return "the database is already in use by another CrowdWatch program on this computer. Close it first, or use a different folder.";
        // "Failed to create database ..., see the next exception for details" helps nobody
        Throwable last = e;
        while (last instanceof SQLException q && q.getNextException() != null) last = q.getNextException();
        return String.valueOf(last.getMessage());
    }

    /** @return true if a database could not be opened because another program has it open */
    public static boolean inUse(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof SQLException q)
                for (SQLException n = q; n != null; n = n.getNextException())
                    if (n.getMessage() != null && n.getMessage().contains("Another instance of Derby")) return true;
        return false;
    }

    /** @return true if the Derby jar is on the classpath; without it the program runs in memory only */
    public static boolean driverAvailable() {
        try {
            DriverManager.getDriver("jdbc:derby:");
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    // opens the database, creating it if needed
    Connection open() throws SQLException {
        // Derby would quietly open a new, empty database called "null" in the working folder instead
        if (!folder.getParentFile().isDirectory())
            throw new SQLException("the data folder " + folder.getParent() + " cannot be used: it is no folder");
        try {
            return DriverManager.getConnection(url);
        } catch (SQLException e) {
            if (!NO_DRIVER.equals(e.getSQLState()) || !startDerbyAgain()) throw e;
            return DriverManager.getConnection(url);
        }
    }

    private static final String NO_DRIVER = "08001";

    /**
     * After a severe error, such as a log it cannot write to, Derby shuts itself down for the whole program and takes its
     * driver with it: no save would work any more until the program is started again.
     */
    private static synchronized boolean startDerbyAgain() {
        try {
            Class.forName("org.apache.derby.jdbc.EmbeddedDriver").getDeclaredConstructor().newInstance();
            return true;
        } catch (ReflectiveOperationException | LinkageError none) {
            return false;
        }
    }

    // true once the tables are known to be there and up to date; false again after a failed save or a close
    private volatile boolean schemaReady;

    boolean ready() {
        return schemaReady;
    }

    /** @return what reads this database's encrypted texts back */
    StoredTexts texts() {
        return new StoredTexts(this::cipher);
    }

    /** Makes the tables the first time the database is opened, and brings those of an earlier version up to date. */
    void schema(Connection c) throws SQLException {
        if (schemaReady) return;
        Schema.make(c);
        schemaReady = true;
    }

    /**
     * Saves the venue, area states, units with skills, incidents with their queue positions,
     * histories, alerts and the next incident number, as one transaction.
     * <p>
     * The monitor is locked only while a {@link Snapshot} is copied out of it (a few
     * milliseconds). The slow part, writing to disk, happens after the lock is released, so
     * sensors, dispatch and other terminals keep working during a save. Rows are sent in JDBC
     * batches. Text longer than its column is shortened, so one long note can never make every
     * later save fail.
     *
     * @throws SQLException          if the database cannot be written
     * @throws IllegalStateException if the monitor holds a different venue than this database
     *                               (protects against saving one venue into another's folder)
     */
    public void save(CrowdMonitor m) throws SQLException {
        storeOrClose(m);
        backups.afterSave(m);
    }

    /**
     * Saves like {@link #save}, but makes the day's backup, if it is due, on a thread of its own: people wait for this save,
     * and a backup of many months takes seconds.
     */
    void saveNow(CrowdMonitor m) throws SQLException {
        storeOrClose(m);
        backups.later(m);
    }

    private void storeOrClose(CrowdMonitor m) throws SQLException {
        try {
            store(m);
        } catch (SQLException | RuntimeException e) {
            // Whatever went wrong, the next save opens the database afresh. After a full disk Derby opens it only for
            // reading, and it would stay so however much room there is again.
            close();
            throw e;
        }
    }

    private synchronized void store(CrowdMonitor m) throws SQLException {
        LinkedList<Incident> archived = new LinkedList<>();
        LinkedList<crowdwatch.core.Records.Frame> frames = new LinkedList<>();
        try {
            Snapshot s;
            try (var lockHeld = m.write()) {
                archived = m.takeArchive();
                frames = m.records.takeUnsaved();
                s = new Snapshot(m, archived, frames);
            }
            write(s);
        } catch (SQLException | RuntimeException e) {
            try (var lockHeld = m.write()) { // not written: keep them for the next save
                m.returnArchive(archived);
                m.records.returnUnsaved(frames);
            }
            m.noteSave(whyNot(e));
            throw e;
        }
        m.noteSave(null);
    }

    /** @return true if there is no room any more: after that Derby only says that the database may not be changed */
    public boolean diskFull() {
        return SafeFile.noRoom(folder.toPath());
    }

    /** @return true if this program may write into the database's folder, or it is not there yet */
    public boolean writable() {
        if (!folder.exists()) return true;
        File[] in = folder.listFiles();
        if (!folder.canWrite() || in == null) return false;
        for (File f : in) if (!f.canWrite()) return false;
        return true;
    }

    /** @return why the database cannot be used, for the user: what is really wrong, which Derby does not always say */
    public String whyNot(Throwable e) {
        if (diskFull()) return "the disk is full";
        if (!writable())
            return "the user '" + System.getProperty("user.name") + "' may not write into " + folder.getAbsolutePath()
                    + ": start CrowdWatch as the user who owns that folder, or give this one the right to";
        return explain(e).replaceFirst("\\.$", "");
    }

    /** @return the key for the passes of browsers that have been here before ({@code net.Passes}), made from the data key */
    public byte[] passKey() {
        return cipher().derive("crowdwatch browser passes");
    }

    /**
     * A changed row leaves its old text in the pages of its table and in Derby's transaction log until they are used
     * again. This writes the table anew and fills the log until Derby starts another file and drops the old one, so the
     * old text is gone from the disk now and not some day.
     */
    void forgetOldPages(String... tables) throws SQLException {
        try (Connection c = open();
                Statement st = c.createStatement();
                java.sql.CallableStatement compress =
                        c.prepareCall("CALL SYSCS_UTIL.SYSCS_COMPRESS_TABLE('APP', ?, 0)")) {
            for (String table : tables) {
                compress.setString(1, table);
                compress.execute();
            }
            st.executeUpdate("CREATE TABLE log_filler (x VARCHAR(30000))");
            try (PreparedStatement fill = c.prepareStatement("INSERT INTO log_filler VALUES (?)")) {
                fill.setString(1, "x".repeat(30_000));
                for (int k = 0; k < LOG_FILE_BYTES / 30_000 + 5; k++) fill.executeUpdate();
            }
            st.executeUpdate("DROP TABLE log_filler");
            for (int k = 0; k < 2; k++) st.execute("CALL SYSCS_UTIL.SYSCS_CHECKPOINT_DATABASE()");
        }
    }

    // Derby starts a new log file at the first checkpoint after this many bytes (derby.storage.logSwitchInterval)
    private static final int LOG_FILE_BYTES = 1 << 20;

    /** Some changes made in one transaction. */
    interface Change<T> {
        T in(Connection c, StringBuilder rec) throws SQLException;
    }

    /** Runs changes as one transaction, not during a save, and notes them for the standby. */
    synchronized <T> T change(Change<T> what) throws SQLException {
        try (Connection c = open()) {
            schema(c);
            StringBuilder rec = journal == null ? null : new StringBuilder();
            c.setAutoCommit(false);
            T out;
            try {
                out = what.in(c, rec);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
            if (rec != null && rec.length() > 0) journal.append(rec.toString());
            return out;
        }
    }

    /** Daily backups are kept for this many days. */
    public static final int BACKUP_DAYS = 7;

    final Backups backups;

    /** @return the users file kept next to this database's folder (crowdwatch-data/accounts.txt) */
    public java.nio.file.Path accountsFile() {
        return folder.toPath().resolveSibling("accounts.txt");
    }

    /** System property and environment variable naming a second folder for the daily backups. */
    public static final String COPY_PROPERTY = "crowdwatch.backupCopy", COPY_VARIABLE = "CROWDWATCH_BACKUP_COPY";

    /** @return where the newest backup was copied to (or "FAILED: reason"), null if no second folder is set */
    public String lastBackupCopy() {
        return backups.lastCopy();
    }

    /** Waits until a backup that is being copied to the second folder is done. @return false if it still runs */
    public boolean awaitBackupCopy(long millis) {
        return backups.awaitCopy(millis);
    }

    /** @return the second backup folder (another drive or a network share), or null if none is set */
    public static File backupCopyFolder() {
        String v = System.getProperty(COPY_PROPERTY);
        if (v == null || v.isBlank()) v = System.getenv(COPY_VARIABLE);
        return v == null || v.isBlank() ? null : new File(v);
    }

    /** Writes a snapshot as one transaction: replaces the current state and appends to the archive. */
    private void write(Snapshot s) throws SQLException {
        if (!safeName(s.code).equals(folderName))
            throw new IllegalStateException(
                    "Venue '" + s.code + "' does not belong to database '" + folderName + "'; not saved.");
        Table[] tables = {
            new Table("history", s.history, 3, LINE_TEXT),
            new Table("alerts", s.alerts, 1, LINE_TEXT),
            new Table("incidents", s.incidents, 1, INCIDENT_TEXTS),
            new Table("unit_skills", s.skills, 2, NONE),
            new Table("units", s.units, 1, NONE),
            new Table("area_state", s.areas, 1, NONE),
            new Table("venue", s.venue, 1, NONE),
            new Table("counters", s.counters, 1, NONE),
            new Table("state", s.state, 1, NONE),
            new Table("messages", s.messages, 1, MESSAGE_TEXT),
            new Table("inbox", s.inbox, 2, INBOX_TEXT)
        };
        // lets the next start tell a wrong data key from a single text that cannot be read
        if (ownKeyCheck == null) ownKeyCheck = keyCheck();
        s.state.addLast(new Object[] {"data_key", ownKeyCheck, null});
        java.util.HashMap<String, java.util.HashMap<String, Long>> before = held;
        held = null;
        for (Table t : tables) t.compare(before == null ? null : before.get(t.name));
        for (Table t : tables) encrypt(t.changed(), t.personal);
        for (Table t : tables)
            if (t.name.equals("state")) // public messages and reasons of proposals and blocked places may name a person
                for (Object[] r : t.changed())
                    if (((String) r[0]).matches("(sign|proposal|danger) \\d+"))
                        r[1] = cipher().encrypt((String) r[1], Schema.LINE);
        encrypt(s.archiveRows, INCIDENT_TEXTS);
        encrypt(s.archiveHistory, LINE_TEXT);
        int written = 0;
        boolean wasEncrypted = archive.encrypted();
        StringBuilder rec = journal == null ? null : new StringBuilder();
        try (Connection c = open()) {
            schema(c);
            c.setAutoCommit(false);
            try {
                if (before == null) for (String t : TABLES) Sql.run(c, "DELETE FROM " + t, null, rec, false);
                for (Table t : tables) written += t.delete(c, before == null, rec);
                for (int k = tables.length - 1; k >= 0; k--) written += tables[k].write(c, rec);
                written += archive.add(c, s, rec);
                archive.encryptOldLines(c);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
        if (rec != null && rec.length() > 0) journal.append(rec.toString());
        java.util.HashMap<String, java.util.HashMap<String, Long>> now = new java.util.HashMap<>();
        for (Table t : tables) now.put(t.name, t.now);
        held = now;
        lastWritten = written;
        lastFull = before == null;
        if (archive.encrypted() && !wasEncrypted) archive.forgetReadable();
    }

    // what the database holds after the last save, per table: row key -> fingerprint of the row
    // before encryption; null = not known (at start, or after a failed save), so the next save rewrites everything
    private java.util.HashMap<String, java.util.HashMap<String, Long>> held;
    private int lastWritten;
    private boolean lastFull;

    /** @return rows the last save inserted, changed or deleted */
    public int lastWritten() {
        return lastWritten;
    }

    /** @return true if the last save rewrote every table (the first save after start, or after a failed one) */
    public boolean lastFull() {
        return lastFull;
    }

    /** Makes the next save rewrite every table, as after a start. */
    public synchronized void forgetSaved() {
        held = null;
    }

    /**
     * Restores a saved venue into the monitor.
     * <p>
     * The stored profile is loaded first without sample data, then the saved area states,
     * units, incidents, histories, alerts and counter are applied. Waiting incidents are read in
     * order of their saved queue position, so the FIFO order of every queue is kept.
     *
     * @return false if the database is empty (nothing saved yet)
     * @throws SQLException if the database cannot be read
     */
    public boolean load(CrowdMonitor m) throws SQLException {
        return load(m, null, false);
    }

    /**
     * Restores a saved venue into the monitor and, if the venue file was edited since, with the new layout
     * ({@link Loader#load}).
     */
    public synchronized boolean load(CrowdMonitor m, VenueProfile file, boolean use) throws SQLException {
        try (Connection c = open()) {
            schema(c);
            return loader.load(c, m, file, use);
        }
    }
    /** @return what the last {@link #load} did about a changed venue file, for whoever started the program, or null */
    public synchronized String fileNote() {
        return loader.note;
    }

    /** Shuts down the Derby engine cleanly (call once before the program exits). */
    public static void shutdown() {
        shutdown("jdbc:derby:");
    }

    /** Closes this database (if open) so its folder can be moved, leaving other databases open. */
    public void close() {
        backups.whileNoneIsMade(() -> {
            schemaReady = false;
            shutdown("jdbc:derby:" + folder.getPath());
        });
    }

    /** @return this database's folder */
    public File folder() {
        return folder;
    }
}
