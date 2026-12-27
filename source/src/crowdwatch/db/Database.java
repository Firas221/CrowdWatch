package crowdwatch.db;

import java.io.File;
import java.sql.*;
import java.time.LocalDateTime;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.PersonalText;
import crowdwatch.core.SavedState;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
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
        "history", "alerts", "incidents", "unit_skills", "units", "area_state", "venue", "counters", "state", "messages"
    };
    /** Days the minute-by-minute counts (frames) are kept for replay and reports. */
    public static final int FRAME_DAYS = 90;
    // widths of the columns that hold encrypted text: enough for the longest text the monitor accepts, in any script
    private static final int DETAILS = FieldCipher.size(400),
            CONTACT = FieldCipher.size(120),
            LINE = FieldCipher.size(400),
            MESSAGE = FieldCipher.size(500);

    /** A column that may name a person and is stored encrypted: its place in the row and its width. */
    private record Personal(int at, int width) {}

    private static final Personal[] INCIDENT_TEXTS = {new Personal(4, DETAILS), new Personal(5, CONTACT)},
            LINE_TEXT = {new Personal(4, LINE)},
            MESSAGE_TEXT = {new Personal(6, MESSAGE)},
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

    // the database folder
    private final File folder;
    // encrypts incident details and contacts; made on first use
    private FieldCipher cipher;

    /** @return the cipher for personal fields (key from CROWDWATCH_DATA_KEY or crowdwatch-data/data.key) */
    private synchronized FieldCipher cipher() {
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
                synchronized (auditLock) { // no audit row lands between the copy and the mark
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
        synchronized (auditLock) {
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
                for (Journal.Statement st : Journal.statements(entries[k])) run(c, st.sql(), st.rows(), null, false);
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

    private void encrypt(LinkedList<Object[]> rows, Personal[] columns) {
        if (columns.length == 0 || rows.isEmpty()) return;
        FieldCipher c = cipher();
        for (Object[] r : rows) for (Personal p : columns) r[p.at] = c.encrypt((String) r[p.at], p.width);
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
    private Connection open() throws SQLException {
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

    /** Creates the tables the first time the database is opened (checked by looking for COUNTERS). */
    private void schema(Connection c) throws SQLException {
        if (schemaReady) return;
        boolean exists;
        try (ResultSet rs = c.getMetaData().getTables(null, null, "COUNTERS", null)) {
            exists = rs.next();
        }
        if (!exists)
            try (Statement s = c.createStatement()) {
                s.executeUpdate(
                        "CREATE TABLE venue (id INT PRIMARY KEY, code VARCHAR(40), name VARCHAR(120), profile CLOB)");
                s.executeUpdate(
                        "CREATE TABLE area_state (id VARCHAR(40) PRIMARY KEY, occupancy INT, level VARCHAR(10), source VARCHAR(12), updated TIMESTAMP)");
                s.executeUpdate(
                        "CREATE TABLE units (id VARCHAR(20) PRIMARY KEY, name VARCHAR(80), area VARCHAR(40), status VARCHAR(12))");
                s.executeUpdate(
                        "CREATE TABLE unit_skills (unit_id VARCHAR(20) REFERENCES units(id), seq INT, skill VARCHAR(40))");
                s.executeUpdate(
                        "CREATE TABLE incidents (id INT PRIMARY KEY, category VARCHAR(40), priority VARCHAR(10), area VARCHAR(40), details VARCHAR(400), contact VARCHAR(120), language VARCHAR(40), reported TIMESTAMP, status VARCHAR(10), unit_id VARCHAR(20), on_scene TIMESTAMP, resolved TIMESTAMP, queue_pos INT)");
                s.executeUpdate(
                        "CREATE TABLE history (owner_type CHAR(1), owner_id VARCHAR(20), seq INT, happened_at TIMESTAMP, text VARCHAR(400))");
                s.executeUpdate(
                        "CREATE TABLE alerts (seq INT, happened_at TIMESTAMP, kind VARCHAR(12), ref VARCHAR(40), text VARCHAR(400))");
                s.executeUpdate("CREATE TABLE counters (name VARCHAR(20) PRIMARY KEY, value INT)");
            }
        upgrade(c);
        if (!exists) for (String job : new String[] {AUDIT_CLEANED, TEXTS_ENCRYPTED}) markDone(c, job); // nothing old in it
        schemaReady = true;
    }

    // jobs done once for a database that an earlier version made
    private static final String AUDIT_CLEANED = "audit cleaned", TEXTS_ENCRYPTED = "texts encrypted";

    private static boolean isDone(Connection c, String job) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT name FROM done_once WHERE name = ?")) {
            ps.setString(1, job);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void markDone(Connection c, String job) throws SQLException {
        run(c, "INSERT INTO done_once VALUES (?, ?)", one(job, ts(LocalDateTime.now())), null, false);
    }

    // the upgrade steps, oldest first; a new step goes at the end
    private static final String[] UPGRADE_STEPS = {
        "ALTER TABLE incidents ADD COLUMN automatic INT",
        "ALTER TABLE incidents ADD COLUMN reviewed_by VARCHAR(40)",
        "ALTER TABLE incidents ADD COLUMN notified TIMESTAMP",
        "ALTER TABLE incidents ADD COLUMN acknowledged TIMESTAMP",
        "ALTER TABLE incidents ADD COLUMN reminders INT",
        "ALTER TABLE area_state ADD COLUMN evacuating INT",
        "ALTER TABLE area_state ADD COLUMN auto_incident INT",
        "CREATE TABLE state (name VARCHAR(40) PRIMARY KEY, text VARCHAR(400), stamp TIMESTAMP)",
        // alert kinds such as AUTO_DISPATCH and SUPERVISION are longer than the original 12 characters
        "ALTER TABLE alerts ALTER COLUMN kind SET DATA TYPE VARCHAR(20)",
        // archive of resolved incidents: same columns as incidents and history, written once and never deleted by a
        // save
        "CREATE TABLE incident_archive (id INT PRIMARY KEY, category VARCHAR(40), priority VARCHAR(10), area VARCHAR(40), details VARCHAR(400), contact VARCHAR(120), language VARCHAR(40), reported TIMESTAMP, status VARCHAR(10), unit_id VARCHAR(20), on_scene TIMESTAMP, resolved TIMESTAMP, queue_pos INT, automatic INT, reviewed_by VARCHAR(40), notified TIMESTAMP, acknowledged TIMESTAMP, reminders INT)",
        "CREATE TABLE history_archive (owner_type CHAR(1), owner_id VARCHAR(20), seq INT, happened_at TIMESTAMP, text VARCHAR(400))",
        // lost-person cases and the follow-up rules
        "ALTER TABLE incidents ADD COLUMN found_at TIMESTAMP",
        "ALTER TABLE incidents ADD COLUMN found_where VARCHAR(40)",
        "ALTER TABLE incidents ADD COLUMN found_by VARCHAR(40)",
        "ALTER TABLE incidents ADD COLUMN search_min INT",
        "ALTER TABLE incidents ADD COLUMN lost_steps INT",
        "ALTER TABLE incidents ADD COLUMN follow_ups INT",
        "ALTER TABLE incidents ADD COLUMN wait_handled INT",
        "ALTER TABLE incident_archive ADD COLUMN found_at TIMESTAMP",
        "ALTER TABLE incident_archive ADD COLUMN found_where VARCHAR(40)",
        "ALTER TABLE incident_archive ADD COLUMN found_by VARCHAR(40)",
        "ALTER TABLE incident_archive ADD COLUMN search_min INT",
        "ALTER TABLE incident_archive ADD COLUMN lost_steps INT",
        "ALTER TABLE incident_archive ADD COLUMN follow_ups INT",
        "ALTER TABLE incident_archive ADD COLUMN wait_handled INT",
        // audit log of the network server: written one row at a time, never deleted by a save
        "CREATE TABLE audit (happened_at TIMESTAMP, username VARCHAR(40), role VARCHAR(12), action VARCHAR(40), summary VARCHAR(400), ok INT)",
        // personal fields are stored encrypted (longer than the text itself)
        widen("incidents", "details", DETAILS),
        widen("incidents", "contact", CONTACT),
        widen("incident_archive", "details", DETAILS),
        widen("incident_archive", "contact", CONTACT),
        // every area's count once a minute (replay and reports), and the messages between units and the control
        // room
        "CREATE TABLE frames (at_minute TIMESTAMP, area VARCHAR(40), occupancy INT, level VARCHAR(10))",
        "CREATE INDEX frames_minute ON frames(at_minute)",
        "CREATE TABLE messages (id INT, sent TIMESTAMP, unit VARCHAR(20), from_unit INT, by_name VARCHAR(40), incident INT, text VARCHAR(1400), photo VARCHAR(80))",
        // audit entries numbered and linked to the one before (rows written earlier keep these empty)
        "ALTER TABLE audit ADD COLUMN seq BIGINT",
        "ALTER TABLE audit ADD COLUMN prev_hash VARCHAR(64)",
        "ALTER TABLE audit ADD COLUMN hash VARCHAR(64)",
        "CREATE INDEX audit_seq ON audit(seq)",
        "CREATE INDEX history_archive_owner ON history_archive(owner_id)",
        // audit entries cleaned later keep their hash and get a seal; jobs done once for a database
        "ALTER TABLE audit ADD COLUMN seal VARCHAR(64)",
        "CREATE TABLE done_once (name VARCHAR(40) PRIMARY KEY, done_at TIMESTAMP)",
        // alerts, histories and messages may name people too: encrypted, whatever the script
        widen("alerts", "text", LINE),
        widen("history", "text", LINE),
        widen("history_archive", "text", LINE),
        widen("messages", "text", MESSAGE),
        // what the automatic rules must still know after a restart: shifts, reinforcement, held flows, timers
        "ALTER TABLE units ADD COLUMN rules VARCHAR(600)",
        "ALTER TABLE area_state ADD COLUMN rules VARCHAR(600)",
        widen("state", "text", LINE)
    };

    private static String widen(String table, String column, int width) {
        return "ALTER TABLE " + table + " ALTER COLUMN " + column + " SET DATA TYPE VARCHAR(" + width + ")";
    }

    /**
     * Adds what later versions need to a database created by an earlier version: the automation
     * columns and the state table. Each step is skipped when it is already there, so it is safe
     * to run every time. New columns are added at the end of their tables, so fresh and upgraded
     * databases have the same column order.
     */
    private static void upgrade(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String sql : UPGRADE_STEPS) {
                try {
                    s.executeUpdate(sql);
                } catch (SQLException e) {
                    if (!"X0Y32".equals(e.getSQLState())) throw e;
                } // X0Y32: column or table already exists
            }
        }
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
        File f = folder.isDirectory() ? folder : folder.getAbsoluteFile().getParentFile();
        return f.isDirectory() && f.getTotalSpace() > 0 && f.getUsableSpace() < 1L << 20;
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

    // held while an audit row is written; taken after the Database lock when both are needed
    private final Object auditLock = new Object();

    /**
     * @return a sink that writes each audit entry to this database's AUDIT table at once (its own
     *         short transaction), so the trail survives a crash between two saves
     */
    public crowdwatch.net.Accounts.Sink auditSink() {
        return e -> {
            if (!schemaReady)
                synchronized (this) { // the first row may have to make the tables: not while a save runs
                    synchronized (auditLock) {
                        writeAudit(e);
                    }
                }
            else
                synchronized (auditLock) { // a save never touches the audit table, so it is not waited for
                    writeAudit(e);
                }
        };
    }

    // true after an audit row failed: when it comes again it may be there already
    private boolean auditInDoubt;

    // writes one audit row in its own transaction (and notes it in the journal); the caller holds auditLock
    private void writeAudit(crowdwatch.net.Accounts.Entry e) {
        try (Connection c = open()) {
            schema(c);
            if (auditInDoubt && hasAudit(c, e)) return;
            auditInDoubt = true;
            StringBuilder rec = journal == null ? null : new StringBuilder();
            run(
                    c,
                    "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq, prev_hash, hash, seal) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    one(
                            Timestamp.valueOf(e.at),
                            e.user,
                            e.role,
                            e.action,
                            e.summary,
                            e.ok ? 1 : 0,
                            e.seq,
                            e.prev,
                            e.hash,
                            e.seal),
                    rec,
                    false);
            if (rec != null) journal.append(rec.toString());
            auditInDoubt = false;
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static boolean hasAudit(Connection c, crowdwatch.net.Accounts.Entry e) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM audit WHERE seq = ? AND hash = ?")) {
            p.setLong(1, e.seq);
            p.setString(2, e.hash);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** @return the key that links this venue's audit entries, made from its data key */
    public byte[] auditKey() {
        return cipher().derive("crowdwatch audit chain");
    }

    /** @return the key for the passes of browsers that have been here before ({@code net.Passes}), made from the data key */
    public byte[] passKey() {
        return cipher().derive("crowdwatch browser passes");
    }

    /** @return the linked audit entries, oldest first (rows written before entries were linked are left out) */
    public LinkedList<crowdwatch.net.Accounts.Entry> auditChain() throws SQLException {
        LinkedList<crowdwatch.net.Accounts.Entry> out = new LinkedList<>();
        try (Connection c = open()) {
            schema(c);
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            AUDIT_ROW + " WHERE seq IS NOT NULL ORDER BY seq")) {
                while (rs.next()) out.addLast(auditEntry(rs));
            }
        }
        return out;
    }

    private static final String AUDIT_ROW =
            "SELECT seq, happened_at, username, role, action, summary, ok, prev_hash, hash, seal FROM audit";

    private static crowdwatch.net.Accounts.Entry auditEntry(ResultSet rs) throws SQLException {
        return new crowdwatch.net.Accounts.Entry(
                rs.getLong(1),
                rs.getTimestamp(2).toLocalDateTime(),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getInt(7) == 1,
                rs.getString(8),
                rs.getString(9),
                rs.getString(10));
    }

    /** @return true if the audit entries of earlier versions have not been cleaned yet (see {@link #cleanAudit}) */
    public boolean auditToClean() throws SQLException {
        try (Connection c = open()) {
            schema(c);
            return !isDone(c, AUDIT_CLEANED);
        }
    }

    /**
     * Changes audit entries, once for each database: {@code clean} gives an entry's new form, or null to leave it (see
     * {@link crowdwatch.net.AuditCleaner}).
     *
     * @return how many entries were changed
     */
    public synchronized int cleanAudit(
            java.util.function.UnaryOperator<crowdwatch.net.Accounts.Entry> clean) throws SQLException {
        synchronized (auditLock) {
            int cleaned = change((c, rec) -> {
                int n = 0;
                try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE);
                        ResultSet rs = st.executeQuery(AUDIT_ROW + " FOR UPDATE")) {
                    while (rs.next()) {
                        crowdwatch.net.Accounts.Entry e = clean.apply(auditEntry(rs));
                        if (e == null) continue;
                        rs.updateString(6, e.summary);
                        if (e.hash != null) rs.updateString(10, e.seal);
                        rs.updateRow();
                        n++;
                    }
                }
                markDone(c, AUDIT_CLEANED);
                return n;
            });
            if (cleaned > 0) forgetOldPages("AUDIT");
            return cleaned;
        }
    }

    /**
     * A changed row leaves its old text in the pages of its table and in Derby's transaction log until they are used
     * again. This writes the table anew and fills the log until Derby starts another file and drops the old one, so the
     * old text is gone from the disk now and not some day.
     */
    private void forgetOldPages(String... tables) throws SQLException {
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

    /** @return the number and hash of the newest linked audit entry, or null if there is none */
    public String[] auditHead() throws SQLException {
        try (Connection c = open()) {
            schema(c);
            try (Statement s = c.createStatement();
                    ResultSet rs =
                            s.executeQuery("SELECT seq, hash FROM audit WHERE seq = (SELECT MAX(seq) FROM audit)")) {
                return rs.next() ? new String[] {Long.toString(rs.getLong(1)), rs.getString(2)} : null;
            }
        }
    }

    /**
     * Reads the newest rows of the audit log.
     *
     * @return lines "time  user (role)  action  OK|REFUSED  summary", newest first
     */
    public String[] readAudit(int max) throws SQLException {
        crowdwatch.ds.LinkedList<String> out = new crowdwatch.ds.LinkedList<>();
        try (Connection c = open()) {
            schema(c);
            try (Statement s = c.createStatement()) {
                s.setMaxRows(max);
                try (ResultSet rs = s.executeQuery(
                        "SELECT happened_at, username, role, action, summary, ok FROM audit ORDER BY happened_at DESC")) {
                    while (rs.next())
                        out.addLast(rs.getTimestamp(1).toLocalDateTime().withNano(0) + "  " + rs.getString(2) + " ("
                                + rs.getString(3) + ")  " + rs.getString(4) + "  "
                                + (rs.getInt(6) == 1 ? "OK" : "REFUSED") + "  " + rs.getString(5));
                }
            }
        }
        return out.toArray(new String[0]);
    }

    /**
     * Reads the minute frames between two times (for replay and reports), oldest first.
     */
    public LinkedList<crowdwatch.core.Records.Frame> frames(LocalDateTime from, LocalDateTime to) throws SQLException {
        LinkedList<crowdwatch.core.Records.Frame> out = new LinkedList<>();
        try (Connection c = open()) {
            schema(c);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT at_minute, area, occupancy, level FROM frames WHERE at_minute >= ? AND at_minute <= ? ORDER BY at_minute, area")) {
                ps.setTimestamp(1, Timestamp.valueOf(from));
                ps.setTimestamp(2, Timestamp.valueOf(to));
                try (ResultSet rs = ps.executeQuery()) {
                    LocalDateTime cur = null;
                    LinkedList<Object[]> rows = new LinkedList<>();
                    while (true) {
                        boolean more = rs.next();
                        LocalDateTime t = more ? rs.getTimestamp(1).toLocalDateTime() : null;
                        if (cur != null && (!more || !t.equals(cur))) {
                            String[] ids = new String[rows.size()], lv = new String[rows.size()];
                            int[] occ = new int[rows.size()];
                            int k = 0;
                            for (Object[] r : rows) {
                                ids[k] = (String) r[0];
                                occ[k] = (Integer) r[1];
                                lv[k] = (String) r[2];
                                k++;
                            }
                            out.addLast(crowdwatch.core.Records.frame(cur, ids, occ, lv));
                            rows.clear();
                        }
                        if (!more) break;
                        cur = t;
                        rows.addLast(new Object[] {rs.getString(2), rs.getInt(3), rs.getString(4)});
                    }
                }
            }
        }
        return asTheyHappened(out);
    }

    // the database sorts by local time, which puts the two passes of the hour repeated in autumn side by side
    private static LinkedList<crowdwatch.core.Records.Frame> asTheyHappened(
            LinkedList<crowdwatch.core.Records.Frame> frames) {
        crowdwatch.core.Records.Frame[] a = frames.toArray(new crowdwatch.core.Records.Frame[0]);
        crowdwatch.ds.MergeSort.sort(a, (x, y) -> crowdwatch.util.WallTime.compare(x.minute, y.minute));
        LinkedList<crowdwatch.core.Records.Frame> out = new LinkedList<>();
        for (crowdwatch.core.Records.Frame f : a) out.addLast(f);
        return out;
    }

    /**
     * Reads the times of the archived incidents reported between two times (the monitor holds the rest), for the
     * response-time report: { id, category, area, reported, acknowledged, on scene, resolved, automatic }.
     */
    public LinkedList<Object[]> incidentTimes(LocalDateTime from, LocalDateTime to) throws SQLException {
        LinkedList<Object[]> out = new LinkedList<>();
        try (Connection c = open()) {
            schema(c);
            for (String table : new String[] {"incident_archive"}) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT id, category, area, reported, acknowledged, on_scene, resolved, automatic FROM " + table
                                + " WHERE reported >= ? AND reported <= ?")) {
                    ps.setTimestamp(1, Timestamp.valueOf(from));
                    ps.setTimestamp(2, Timestamp.valueOf(to));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next())
                            out.addLast(new Object[] {
                                rs.getInt(1),
                                rs.getString(2),
                                rs.getString(3),
                                dt(rs.getTimestamp(4)),
                                dt(rs.getTimestamp(5)),
                                dt(rs.getTimestamp(6)),
                                dt(rs.getTimestamp(7)),
                                rs.getInt(8) == 1
                            });
                    }
                }
            }
        }
        return out;
    }

    /**
     * Finds archived incidents whose details or contact contain a text (decrypted first), for a
     * request under data-protection law: { id, category, area, reported, details, contact }.
     */
    public LinkedList<Object[]> searchArchive(String text) throws SQLException {
        LinkedList<Object[]> out = new LinkedList<>();
        String needle = text.toLowerCase(java.util.Locale.ROOT);
        Reader texts = new Reader();
        try (Connection c = open()) {
            schema(c);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT id, category, area, reported, details, contact FROM incident_archive")) {
                while (rs.next()) {
                    String d = texts.read(rs.getString(5)), ct = texts.read(rs.getString(6));
                    if ((d != null && d.toLowerCase(java.util.Locale.ROOT).contains(needle))
                            || (ct != null
                                    && ct.toLowerCase(java.util.Locale.ROOT).contains(needle)))
                        out.addLast(new Object[] {
                            rs.getInt(1), rs.getString(2), rs.getString(3), dt(rs.getTimestamp(4)), d, ct
                        });
                }
            }
        }
        return out;
    }

    /** Finds lines in the histories of archived incidents that contain a text: { incident, time, line }. */
    public LinkedList<Object[]> searchArchivedLines(String text) throws SQLException {
        LinkedList<Object[]> out = new LinkedList<>();
        PersonalText wanted = new PersonalText(0, "").add(text);
        try (Connection c = open()) {
            schema(c);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT owner_id, happened_at, text FROM history_archive")) {
                Reader r = new Reader();
                while (rs.next()) {
                    String line = r.read(rs.getString(3));
                    if (wanted.in(line))
                        out.addLast(new Object[] {rs.getString(1), dt(rs.getTimestamp(2)), line});
                }
            }
        }
        return out;
    }

    /** Adds the details and contact of an archived incident, as they were typed, to what is to be erased. */
    public void addArchived(int id, PersonalText person) throws SQLException {
        try (Connection c = open()) {
            schema(c);
            try (PreparedStatement ps =
                    c.prepareStatement("SELECT details, contact FROM incident_archive WHERE id = ?")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    Reader r = new Reader();
                    while (rs.next())
                        for (int k = 1; k <= 2; k++) person.add(r.read(rs.getString(k)));
                }
            }
        }
    }

    /**
     * Erases an archived incident's personal data for a request under data-protection law: its details and contact,
     * the notes staff typed in its history, and its texts wherever another archived history repeats them.
     *
     * @param person the incident's texts (see {@link #addArchived})
     * @return true if the incident is in the archive
     */
    public synchronized boolean eraseArchived(int id, PersonalText person) throws SQLException {
        return change((c, rec) -> {
            boolean archived = run(
                            c,
                            "UPDATE incident_archive SET details = ?, contact = NULL WHERE id = ?",
                            one(PersonalText.ERASED, id),
                            rec,
                            true)
                    > 0;
            String own = "owner_id = '" + id + "'", other = "owner_id <> '" + id + "'";
            rewriteLines(c, own, line -> person.eraseOwn(PersonalText.withoutNote(line)), rec);
            if (!person.isEmpty()) rewriteLines(c, other, person::erase, rec);
            return archived;
        });
    }

    /** Erases a text wherever the archive holds it. @return how many incidents and history lines held it */
    public synchronized int eraseText(String text) throws SQLException {
        PersonalText person = new PersonalText(0, PersonalText.ERASED).add(text);
        return change((c, rec) -> {
            LinkedList<Object[]> rows = new LinkedList<>();
            Reader r = new Reader();
            eachRow(c, "SELECT id, details, contact FROM incident_archive", rs -> {
                String d = r.read(rs.getString(2)), ct = r.read(rs.getString(3));
                String d2 = person.erase(d), ct2 = person.erase(ct);
                if (java.util.Objects.equals(d, d2) && java.util.Objects.equals(ct, ct2)) return;
                rows.addLast(new Object[] {
                    cipher().encrypt(d2, DETAILS), cipher().encrypt(ct2, CONTACT), rs.getInt(1)
                });
            });
            run(c, "UPDATE incident_archive SET details = ?, contact = ? WHERE id = ?", rows, rec, false);
            return rows.size() + rewriteLines(c, "owner_id IS NOT NULL", person::erase, rec);
        });
    }

    /** Some changes made in one transaction. */
    private interface Change<T> {
        T in(Connection c, StringBuilder rec) throws SQLException;
    }

    // runs changes as one transaction and notes them for the standby
    private <T> T change(Change<T> what) throws SQLException {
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

    // personal data of incidents closed before a day: details, contacts and the notes staff typed in their histories
    private void forgetOld(Connection c, Timestamp before, StringBuilder rec) throws SQLException {
        String old = " WHERE resolved < ? AND (details IS NOT NULL OR contact IS NOT NULL)";
        LinkedList<Integer> ids = new LinkedList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM incident_archive" + old)) {
            ps.setTimestamp(1, before);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.addLast(rs.getInt(1));
            }
        }
        if (ids.isEmpty()) return;
        run(c, "UPDATE incident_archive SET details = NULL, contact = NULL" + old, one(before), rec, true);
        for (int id : ids) rewriteLines(c, "owner_id = '" + id + "'", PersonalText::withoutNote, rec);
    }

    // changes lines of the archived histories; "which" is one of the conditions above, never input
    private int rewriteLines(
            Connection c, String which, java.util.function.UnaryOperator<String> change, StringBuilder rec)
            throws SQLException {
        LinkedList<Object[]> rows = new LinkedList<>();
        Reader r = new Reader();
        eachRow(
                c,
                "SELECT owner_type, owner_id, seq, text FROM history_archive WHERE owner_type = 'I' AND " + which,
                rs -> {
                    String line = r.read(rs.getString(4));
                    String now = line == null ? null : change.apply(line);
                    if (now != null && !now.equals(line))
                        rows.addLast(new Object[] {
                            cipher().encrypt(now, LINE), rs.getString(1), rs.getString(2), rs.getInt(3)
                        });
                });
        run(
                c,
                "UPDATE history_archive SET text = ? WHERE owner_type = ? AND owner_id = ? AND seq = ?",
                rows,
                rec,
                false);
        return rows.size();
    }

    // true once no text that an earlier version stored readable is left in the database
    private boolean textsEncrypted;

    /**
     * Encrypts archived history lines an earlier version wrote readable, a few thousand with each save (a standby gets
     * them with its next full copy). Every other table is written anew, encrypted, by the first save.
     */
    private void encryptOldLines(Connection c) throws SQLException {
        if (textsEncrypted) return;
        int n = 0;
        try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE)) {
            st.setMaxRows(2000);
            try (ResultSet rs = st.executeQuery(
                    "SELECT text FROM history_archive WHERE text NOT LIKE '" + FieldCipher.PREFIX + "%' FOR UPDATE")) {
                for (; rs.next(); n++) {
                    rs.updateString(1, cipher().encrypt(rs.getString(1), LINE));
                    rs.updateRow();
                }
            }
        }
        textsEncrypted = n == 0;
    }

    // after the save that found nothing readable any more: no readable copy stays in old pages either
    private void forgetReadable() throws SQLException {
        try (Connection c = open()) {
            if (isDone(c, TEXTS_ENCRYPTED)) return;
            forgetOldPages("ALERTS", "HISTORY", "HISTORY_ARCHIVE", "MESSAGES", "INCIDENTS", "INCIDENT_ARCHIVE");
            markDone(c, TEXTS_ENCRYPTED);
        }
    }

    /** Reads encrypted texts back; one that cannot be read becomes {@link #UNREADABLE} and is counted. */
    private final class Reader {
        int read, unreadable;

        String read(String stored) {
            if (stored == null || !stored.startsWith(FieldCipher.PREFIX)) return stored;
            try {
                String text = cipher().decrypt(stored);
                read++;
                return text;
            } catch (IllegalStateException e) {
                unreadable++;
                return UNREADABLE;
            }
        }
    }

    /** Shown for a stored text that cannot be read any more. */
    static final String UNREADABLE = "(this text cannot be read any more)";

    /** Daily backups are kept for this many days. */
    public static final int BACKUP_DAYS = 7;

    private final Backups backups;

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
            new Table("messages", s.messages, 1, MESSAGE_TEXT)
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
                        r[1] = cipher().encrypt((String) r[1], LINE);
        encrypt(s.archiveRows, INCIDENT_TEXTS);
        encrypt(s.archiveHistory, LINE_TEXT);
        int written = 0;
        boolean wasEncrypted = textsEncrypted;
        StringBuilder rec = journal == null ? null : new StringBuilder();
        try (Connection c = open()) {
            schema(c);
            c.setAutoCommit(false);
            try {
                if (before == null) for (String t : TABLES) run(c, "DELETE FROM " + t, null, rec, false);
                for (Table t : tables) written += t.delete(c, before == null, rec);
                for (int k = tables.length - 1; k >= 0; k--) written += tables[k].write(c, rec);
                written += writeArchive(c, s, rec);
                encryptOldLines(c);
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
        if (textsEncrypted && !wasEncrypted) forgetReadable();
    }

    /**
     * Appends the snapshot's archived incidents, their history and the minute frames, drops frames older than
     * {@link #FRAME_DAYS} and erases personal details past the retention time; part of the save's transaction.
     *
     * @return the rows appended
     */
    private int writeArchive(Connection c, Snapshot s, StringBuilder rec) throws SQLException {
        run(
                c,
                "INSERT INTO incident_archive VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                s.archiveRows,
                rec,
                false);
        run(c, "INSERT INTO history_archive VALUES (?,?,?,?,?)", s.archiveHistory, rec, false);
        LinkedList<Object[]> frameRows = new LinkedList<>();
        for (crowdwatch.core.Records.Frame f : s.frames)
            for (int k = 0; k < f.ids.length; k++)
                frameRows.addLast(new Object[] {ts(f.minute), f.ids[k], f.occupancy[k], f.level[k]});
        run(c, "INSERT INTO frames VALUES (?,?,?,?)", frameRows, rec, false);
        run(
                c,
                "DELETE FROM frames WHERE at_minute < ?",
                one(Timestamp.valueOf(s.now.minusDays(FRAME_DAYS))),
                rec,
                true);
        if (s.retentionDays > 0) forgetOld(c, Timestamp.valueOf(s.now.minusDays(s.retentionDays)), rec);
        return s.archiveRows.size() + s.archiveHistory.size() + frameRows.size();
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
     * One table of the current state and how it differs from what the database holds. Rows are
     * found by their first {@code keys} columns.
     */
    private static final class Table {
        final String name;
        final LinkedList<Object[]> rows;
        final int keys;
        final Personal[] personal;
        final java.util.HashMap<String, Long> now = new java.util.HashMap<>();
        final LinkedList<Object[]> inserts = new LinkedList<>(), updates = new LinkedList<>();
        final LinkedList<String> deletes = new LinkedList<>();

        Table(String name, LinkedList<Object[]> rows, int keys, Personal[] personal) {
            this.name = name;
            this.rows = rows;
            this.keys = keys;
            this.personal = personal;
        }

        void compare(java.util.HashMap<String, Long> before) {
            for (Object[] r : rows) {
                String k = key(r, keys);
                long fp = fingerprint(r);
                now.put(k, fp);
                Long was = before == null ? null : before.get(k);
                if (was == null) inserts.addLast(r);
                else if (was != fp) updates.addLast(r);
            }
            if (before != null) for (String k : before.keySet()) if (!now.containsKey(k)) deletes.addLast(k);
        }

        LinkedList<Object[]> changed() {
            LinkedList<Object[]> all = new LinkedList<>();
            for (Object[] r : inserts) all.addLast(r);
            for (Object[] r : updates) all.addLast(r);
            return all;
        }

        int delete(Connection c, boolean cleared, StringBuilder rec) throws SQLException {
            if (cleared) return 0;
            if (deletes.isEmpty()) return 0;
            String[] cols = columns(c, name);
            StringBuilder sql = new StringBuilder("DELETE FROM " + name + " WHERE ");
            for (int k = 0; k < keys; k++)
                sql.append(k > 0 ? " AND " : "").append(cols[k]).append(" = ?");
            LinkedList<Object[]> rows = new LinkedList<>();
            try (PreparedStatement p = c.prepareStatement(sql.toString())) {
                ParameterMetaData md = p.getParameterMetaData();
                for (String key : deletes) {
                    String[] parts = key.split("\u0001", -1);
                    Object[] r = new Object[keys];
                    for (int k = 0; k < keys; k++) {
                        int type = md.getParameterType(k + 1);
                        r[k] = type == Types.INTEGER || type == Types.BIGINT
                                ? (Object) Integer.parseInt(parts[k])
                                : parts[k];
                    }
                    rows.addLast(r);
                }
            }
            run(c, sql.toString(), rows, rec, false);
            return deletes.size();
        }

        int write(Connection c, StringBuilder rec) throws SQLException {
            String[] cols = columns(c, name);
            if (!updates.isEmpty()) {
                StringBuilder sql = new StringBuilder("UPDATE " + name + " SET ");
                for (int k = keys; k < cols.length; k++)
                    sql.append(k > keys ? ", " : "").append(cols[k]).append(" = ?");
                sql.append(" WHERE ");
                for (int k = 0; k < keys; k++)
                    sql.append(k > 0 ? " AND " : "").append(cols[k]).append(" = ?");
                LinkedList<Object[]> shifted = new LinkedList<>();
                for (Object[] r : updates) {
                    Object[] x = new Object[r.length];
                    System.arraycopy(r, keys, x, 0, r.length - keys);
                    System.arraycopy(r, 0, x, r.length - keys, keys);
                    shifted.addLast(x);
                }
                run(c, sql.toString(), shifted, rec, false);
            }
            if (!inserts.isEmpty()) {
                StringBuilder sql = new StringBuilder("INSERT INTO " + name + " VALUES (");
                for (int k = 0; k < cols.length; k++) sql.append(k > 0 ? ",?" : "?");
                run(c, sql.append(')').toString(), inserts, rec, false);
            }
            return updates.size() + inserts.size();
        }

        private static String key(Object[] r, int keys) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < keys; k++) sb.append(k > 0 ? "\u0001" : "").append(r[k]);
            return sb.toString();
        }

        // 64-bit FNV-1a over the row's values, with a separator between them
        private static long fingerprint(Object[] r) {
            long h = 0xcbf29ce484222325L;
            for (Object v : r) {
                String t = v == null ? "\u0000" : v.toString();
                for (int k = 0; k < t.length(); k++) {
                    h ^= t.charAt(k);
                    h *= 0x100000001b3L;
                }
                h ^= 0x1f;
                h *= 0x100000001b3L;
            }
            return h;
        }
    }

    // column names of a table in table order, read once
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> COLUMNS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String[] columns(Connection c, String table) throws SQLException {
        String[] cols = COLUMNS.get(table);
        if (cols != null) return cols;
        LinkedList<String> names = new LinkedList<>();
        try (Statement st = c.createStatement();
                // the table name is one of TABLES, never input
                // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string
                ResultSet rs = st.executeQuery("SELECT * FROM " + table + " WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int k = 1; k <= md.getColumnCount(); k++) names.addLast(md.getColumnName(k));
        }
        cols = names.toArray(new String[0]);
        COLUMNS.put(table, cols);
        return cols;
    }

    /**
     * A copy of everything the database stores, taken while the monitor is locked.
     * Each row is an array of column values in table order: Strings, Integers and Timestamps
     * (null where the column is empty). Strings are cut to their column length.
     */
    private static final class Snapshot {
        final String code;
        final LinkedList<Object[]> venue = new LinkedList<>(),
                areas = new LinkedList<>(),
                units = new LinkedList<>(),
                skills = new LinkedList<>(),
                incidents = new LinkedList<>(),
                history = new LinkedList<>(),
                alerts = new LinkedList<>(),
                counters = new LinkedList<>(),
                state = new LinkedList<>(),
                archiveRows = new LinkedList<>(),
                archiveHistory = new LinkedList<>();
        // minute frames not saved yet, and the messages
        final LinkedList<crowdwatch.core.Records.Frame> frames;
        final LinkedList<Object[]> messages = new LinkedList<>();
        // personal data of archived incidents older than this many days is erased (0 = keep)
        final int retentionDays;
        final LocalDateTime now;

        // the caller holds the monitor's lock and took the incidents to archive and the new frames out of it
        Snapshot(
                CrowdMonitor m, LinkedList<Incident> archived, LinkedList<crowdwatch.core.Records.Frame> frames) {
            this.frames = frames;
            code = m.venue().code;
            retentionDays = m.venue().retentionDays;
            now = m.now();
            venue.addLast(new Object[] {1, fit(m.venue().code, 40), fit(m.venue().name, 120), m.venue().text});
            for (Area a : m.areaTree().inOrder())
                areas.addLast(new Object[] {
                    fit(a.id, 40),
                    a.occupancy,
                    a.level.name(),
                    a.source == null ? null : a.source.name(),
                    ts(a.updated),
                    a.evacuating ? 1 : 0,
                    a.autoIncident,
                    fit(a.rules(), 600)
                });
            for (Unit u : m.unitTree().inOrder()) {
                units.addLast(new Object[] {
                    fit(u.id, 20), fit(u.name, 80), fit(u.area.id, 40), u.status.name(), fit(u.rules(), 600)
                });
                int k = 0;
                for (String sk : u.skills) skills.addLast(new Object[] {fit(u.id, 20), k++, fit(sk, 40)});
                addHistory("U", u.id, u.history);
            }
            for (crowdwatch.core.Records.Message x : m.records.allMessages())
                messages.addLast(new Object[] {
                    x.id,
                    ts(x.time),
                    fit(x.unit, 20),
                    x.fromUnit ? 1 : 0,
                    fit(x.by, 40),
                    x.incident,
                    fit(x.text, 500),
                    fit(x.photo, 80)
                });
            for (Incident i : archived) {
                archiveRows.addLast(incidentRow(m, i));
                int k = 0;
                for (HistoryEntry e : i.history)
                    archiveHistory.addLast(new Object[] {"I", String.valueOf(i.id), k++, ts(e.time), fit(e.text, 400)});
            }
            for (Incident i : m.incidentTree().inOrder()) {
                incidents.addLast(incidentRow(m, i));
                addHistory("I", String.valueOf(i.id), i.history);
            }
            // seq is minus the alert's number, so the newest comes first and an alert keeps its row
            for (Alert a : m.alerts())
                alerts.addLast(new Object[] {
                    (int) -a.number, ts(a.time), fit(a.kind.name(), 20), fit(a.ref, 40), fit(a.text, 400)
                });
            counters.addLast(new Object[] {"incident", m.nextIncidentId()});
            counters.addLast(new Object[] {"archived", m.archivedCount()});
            state.addLast(new Object[] {"automation", m.automation() ? "ON" : "OFF", null});
            long[] g = m.gateCounts();
            if (g[3] == 1) state.addLast(new Object[] {"gates", g[0] + "," + g[1] + "," + g[2], null});
            if (m.officer() != null)
                state.addLast(new Object[] {"officer", fit(m.officer(), 400), ts(m.officerCheckInTime())});
            for (Object[] e : m.saved().rows())
                state.addLast(new Object[] {fit((String) e[0], 40), fit((String) e[1], 400), ts((LocalDateTime) e[2])});
        }

        // one incidents (or incident_archive) row, columns in table order
        private static Object[] incidentRow(CrowdMonitor m, Incident i) {
            return new Object[] {
                i.id,
                fit(i.category.code, 40),
                i.priority.name(),
                fit(i.area.id, 40),
                fit(i.details, 400),
                fit(i.contact, 120),
                fit(i.language, 40),
                ts(i.reported),
                i.status.name(),
                fit(i.unitId, 20),
                ts(i.onScene),
                ts(i.resolved),
                queuePos(m, i),
                i.automatic ? 1 : 0,
                fit(i.reviewedBy, 40),
                ts(i.notified),
                ts(i.acknowledged),
                i.reminders,
                ts(i.foundAt),
                fit(i.foundWhere, 40),
                fit(i.foundBy, 40),
                i.searchMinutes,
                i.lostSteps,
                i.followUps,
                (i.waitHandled ? 1 : 0) + (i.sentAnyway ? 2 : 0)
            };
        }

        // one row per history line; type U = unit, I = incident
        private void addHistory(String type, String id, LinkedList<HistoryEntry> h) {
            int k = 0;
            for (HistoryEntry e : h)
                history.addLast(new Object[] {type, fit(id, 20), k++, ts(e.time), fit(e.text, 400)});
        }
    }

    /**
     * Inserts rows with one prepared statement, sent to the database in batches of 500.
     * The column types are taken from the statement's parameter metadata, so null values get the right SQL type.
     */
    private static int insert(Connection c, String sql, LinkedList<Object[]> rows) throws SQLException {
        int changed = 0;
        try (PreparedStatement p = c.prepareStatement(sql)) {
            ParameterMetaData md = p.getParameterMetaData();
            int n = 0;
            for (Object[] row : rows) {
                for (int k = 0; k < row.length; k++) {
                    Object v = row[k];
                    if (v == null) p.setNull(k + 1, md.getParameterType(k + 1));
                    else if (v instanceof Integer x) p.setInt(k + 1, x);
                    else if (v instanceof Long x) p.setLong(k + 1, x);
                    else if (v instanceof Timestamp t) p.setTimestamp(k + 1, t);
                    else p.setString(k + 1, (String) v);
                }
                p.addBatch();
                // values are bound as parameters; the statement names only fixed tables and columns
                if (++n % 500 == 0)
                    changed += count(
                            p
                                    .executeBatch()); // nosemgrep:
                                                      // java.lang.security.audit.formatted-sql-string.formatted-sql-string
            }
            changed += count(
                    p.executeBatch()); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string
        }
        return changed;
    }

    private static int count(int[] results) {
        int n = 0;
        for (int r : results) if (r > 0) n += r;
        return n;
    }

    private static LinkedList<Object[]> one(Object... values) {
        LinkedList<Object[]> rows = new LinkedList<>();
        rows.addLast(values);
        return rows;
    }

    /**
     * Runs a statement once for each row of values (once without values if rows is null) and
     * notes it in the journal entry being made, if any; with {@code ifChanged}, only when it
     * changed a row. @return the rows it changed
     */
    private static int run(Connection c, String sql, LinkedList<Object[]> rows, StringBuilder rec, boolean ifChanged)
            throws SQLException {
        if (rows != null && rows.isEmpty()) return 0;
        int n;
        if (rows == null)
            try (Statement st = c.createStatement()) {
                n = st.executeUpdate(sql);
            }
        else n = insert(c, sql, rows);
        if (rec != null && (!ifChanged || n > 0)) Journal.statement(rec, sql, rows);
        return n;
    }

    /** @return the text cut to at most {@code max} characters (null stays null) */
    private static String fit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    /** @return the incident's position in its waiting queue, or -1 if it is not waiting */
    private static int queuePos(CrowdMonitor m, Incident i) {
        int k = 0;
        for (Incident q : m.queue(i.priority)) {
            if (q == i) return k;
            k++;
        }
        return -1;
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

    // versions of the venue file that are remembered
    private static final int VERSIONS = 20;
    // what the last load did about a changed venue file, or null
    private String fileNote;

    /** @return what the last {@link #load} did about a changed venue file, for whoever started the program, or null */
    public synchronized String fileNote() {
        return fileNote;
    }

    /**
     * Restores a saved venue into the monitor and, if the venue file was edited since, with the new layout: counts, units
     * and incidents stay as they were saved.
     * <p>
     * The stored layout stays in use, and the control room is told why, if there is a mistake in the file or it is gone
     * ({@link VenueProfile#problem()}), if it is an older version that was used before (a copy that was not updated), or if
     * an open incident is in an area that is no longer in it.
     *
     * @param file the venue file the server was started with, or null to use what is stored
     * @param use  true if a changed file is used; false for a standby that takes over, whose copy of the file may not be
     *             the one the main server used
     */
    public synchronized boolean load(CrowdMonitor m, VenueProfile file, boolean use) throws SQLException {
        fileNote = null;
        try (Connection c = open()) {
            schema(c);
            String[] profile = new String[1];
            boolean[] saved = {false};
            eachRow(c, "SELECT profile FROM venue", rs -> {
                if (saved[0]) return;
                saved[0] = true;
                profile[0] = rs.getString(1);
            });
            if (!saved[0]) return false;
            boolean[] keyKnown = {false};
            eachRow(c, "SELECT text FROM state WHERE name = 'data_key'", rs -> {
                keyKnown[0] = true;
                if (!keyMatches(rs.getString(1))) throw new IllegalStateException(FieldCipher.WRONG_KEY);
            });
            VenueProfile was = VenueProfile.parse(profile[0]);
            String[] versions = {crowdwatch.core.VenueChange.fingerprint(was)};
            eachRow(c, "SELECT text FROM state WHERE name = 'venue_files'", rs -> versions[0] = rs.getString(1));
            String version = file == null ? null : crowdwatch.core.VenueChange.fingerprint(file);
            if (file == null || version.equals(crowdwatch.core.VenueChange.fingerprint(was))) {
                fill(c, m, was, null, keyKnown[0]);
                m.saved().venueFiles(versions[0]);
                return true;
            }
            String no = file.problem() != null
                    ? "cannot be used, so the layout from before stays in use: " + file.problem()
                    : versions[0].contains(version)
                    ? "is an older version, used before. The newer one stays in use; to go back to it on purpose, change "
                            + "anything in it, for example a note"
                    : !use
                            ? "is not the one the other server used, whose layout is in use now. Copy the venue file from "
                                    + "that server to this one"
                            : stillNeeded(c, file);
            String done = null;
            if (no == null)
                try {
                    fill(c, m, file, was, keyKnown[0]);
                    done = crowdwatch.core.VenueChange.describe(was, file);
                } catch (IllegalArgumentException e) {
                    no = "was changed but cannot be used, so the layout from before stays in use: " + e.getMessage();
                }
            if (done == null) fill(c, m, was, null, keyKnown[0]);
            m.saved().venueFiles(done == null ? versions[0] : newest(version, versions[0]));
            fileNote = done == null ? "The venue file " + no : "The changed venue file is in use now: " + done;
            m.systemAlert(fileNote);
            return true;
        }
    }

    private static String newest(String version, String before) {
        String[] old = before.split(" ");
        StringBuilder sb = new StringBuilder(version);
        for (int k = 0; k < old.length && k < VERSIONS - 1; k++) sb.append(' ').append(old[k]);
        return sb.toString();
    }

    /** @return why the file cannot be used while things are as they are saved, or null if it can */
    private static String stillNeeded(Connection c, VenueProfile file) throws SQLException {
        LinkedList<String> open = new LinkedList<>();
        eachRow(c, "SELECT id, area, category FROM incidents WHERE status <> 'RESOLVED' ORDER BY id", rs -> {
            boolean area = false, category = false;
            for (String[] a : file.areas) area |= a[0].equalsIgnoreCase(rs.getString(2));
            for (String[] k : file.categories) category |= k[0].equalsIgnoreCase(rs.getString(3));
            if (!area) open.addLast("I" + rs.getInt(1) + " is open at " + rs.getString(2));
            else if (!category && !CrowdMonitor.SOS_CODE.equals(rs.getString(3)))
                open.addLast("I" + rs.getInt(1) + " is an open " + rs.getString(3));
        });
        eachRow(c, "SELECT name, text FROM state WHERE name LIKE 'evacuation%'", rs -> {
            String name = rs.getString(1), zone = rs.getString(2);
            if (name.endsWith("by") || zone == null) return;
            boolean there = false;
            for (String[] a : file.areas) there |= a[0].equalsIgnoreCase(zone) || a[2].equalsIgnoreCase(zone);
            for (String[] z : file.fireZones) there |= z[0].equalsIgnoreCase(zone);
            if (!there) open.addLast(zone + " is being evacuated");
        });
        return open.isEmpty()
                ? null
                : "was changed, but the layout from before stays in use for now: "
                        + String.join(", ", open.toArray(new String[0]))
                        + ", which is not in the changed file. When that is over, start again";
    }

    /**
     * Loads a layout and the saved state into it.
     *
     * @param was the layout the state was saved with if that is another one, otherwise null
     */
    private void fill(Connection c, CrowdMonitor m, VenueProfile layout, VenueProfile was, boolean keyKnown)
            throws SQLException {
        Reader texts = new Reader();
        try (var lockHeld = m.write()) {
            m.loadVenue(layout, false);
            loadAreas(c, m);
            loadUnits(c, m);
            loadIncidents(c, m, texts);
            loadHistory(c, m, texts);
            loadAlerts(c, m, texts);
            eachRow(
                    c,
                    "SELECT value FROM counters WHERE name = 'incident'",
                    rs -> m.setNextIncidentId(rs.getInt(1)));
            loadMessages(c, m, texts);
            eachRow(
                    c,
                    "SELECT value FROM counters WHERE name = 'archived'",
                    rs -> m.setArchivedCount(rs.getInt(1)));
            loadState(c, m, texts);
            // a database from before the key check: nothing at all can be read with a wrong key
            if (texts.unreadable > 0 && texts.read == 0 && !keyKnown)
                throw new IllegalStateException(FieldCipher.WRONG_KEY);
            // one text that cannot be read must not keep the venue from starting
            if (texts.unreadable > 0) m.noteUnreadable(texts.unreadable);
            if (was != null) m.saved().followVenueFile(was);
        }
    }

    /** What to do with one row of a query. */
    private interface Row {
        void read(ResultSet rs) throws SQLException;
    }

    /** Runs a query and hands each row, in order, to {@code row}. */
    private static void eachRow(Connection c, String sql, Row row) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) row.read(rs);
        }
    }

    private static void loadAreas(Connection c, CrowdMonitor m) throws SQLException {
        eachRow(c, "SELECT * FROM area_state", rs -> {
            Area a = m.findArea(rs.getString("id"));
            if (a == null) return;
            a.occupancy = rs.getInt("occupancy");
            a.level = CrowdLevel.valueOf(rs.getString("level"));
            String src = rs.getString("source");
            a.source = src == null ? null : Source.valueOf(src);
            a.updated = dt(rs.getTimestamp("updated"));
            a.autoIncident = rs.getInt("auto_incident");
            a.rules(rs.getString("rules"));
        });
    }

    private static void loadUnits(Connection c, CrowdMonitor m) throws SQLException {
        eachRow(c, "SELECT * FROM units", rs -> {
            String id = rs.getString("id");
            Area at = m.findArea(rs.getString("area")); // null if the area is no longer in the venue file
            Unit u = new Unit(id, rs.getString("name"), at != null ? at : m.saved().postOf(id));
            u.status = UnitStatus.valueOf(rs.getString("status"));
            u.rules(rs.getString("rules"));
            m.unitTree().insert(u.id, u);
        });
        eachRow(c, "SELECT * FROM unit_skills ORDER BY unit_id, seq", rs -> {
            Unit u = m.findUnit(rs.getString("unit_id"));
            if (u != null) u.skills.addLast(rs.getString("skill"));
        });
    }

    /** Incidents in order of their saved queue position, so the FIFO order of every queue is kept. */
    private static void loadIncidents(Connection c, CrowdMonitor m, Reader texts) throws SQLException {
        eachRow(c, "SELECT * FROM incidents ORDER BY queue_pos, reported", rs -> {
            Incident i = incident(rs, m, texts);
            m.incidentTree().insert(i.id, i);
            if (i.status == IncidentStatus.WAITING) m.queue(i.priority).enqueue(i);
        });
    }

    private static Incident incident(ResultSet rs, CrowdMonitor m, Reader texts) throws SQLException {
        String category = rs.getString("category"), area = rs.getString("area");
        Priority priority = Priority.valueOf(rs.getString("priority"));
        Category k = m.findCategory(category);
        Area a = m.findArea(area);
        // a closed incident keeps the names of an area or a category that is no longer in the venue file
        Incident i = new Incident(
                rs.getInt("id"),
                k != null ? k : new Category(category, category, priority, null, true),
                priority,
                a != null ? a : new Area(area, area + " (no longer in the venue file)", "-", "GONE", 1, true),
                texts.read(rs.getString("details")),
                texts.read(rs.getString("contact")),
                rs.getString("language"),
                dt(rs.getTimestamp("reported")));
        i.status = IncidentStatus.valueOf(rs.getString("status"));
        i.unitId = rs.getString("unit_id");
        i.onScene = dt(rs.getTimestamp("on_scene"));
        i.resolved = dt(rs.getTimestamp("resolved"));
        i.automatic = rs.getInt("automatic") == 1;
        i.reviewedBy = rs.getString("reviewed_by");
        i.notified = dt(rs.getTimestamp("notified"));
        i.acknowledged = dt(rs.getTimestamp("acknowledged"));
        i.reminders = rs.getInt("reminders");
        i.foundAt = dt(rs.getTimestamp("found_at"));
        i.foundWhere = rs.getString("found_where");
        i.foundBy = rs.getString("found_by");
        i.searchMinutes = rs.getInt("search_min");
        i.lostSteps = rs.getInt("lost_steps");
        i.followUps = rs.getInt("follow_ups");
        int handled = rs.getInt("wait_handled"); // 1 = the long-wait rule acted, 2 = a person sent the unit into danger
        i.waitHandled = (handled & 1) != 0;
        i.sentAnyway = (handled & 2) != 0;
        return i;
    }

    private static void loadHistory(Connection c, CrowdMonitor m, Reader texts) throws SQLException {
        eachRow(c, "SELECT * FROM history ORDER BY owner_type, owner_id, seq", rs -> {
            HistoryEntry e = new HistoryEntry(dt(rs.getTimestamp("happened_at")), texts.read(rs.getString("text")));
            String id = rs.getString("owner_id");
            if (rs.getString("owner_type").equals("U")) {
                Unit u = m.findUnit(id);
                if (u != null) u.history.addLast(e);
            } else {
                Incident i = m.findIncident(Integer.parseInt(id));
                if (i != null) i.history.addLast(e);
            }
        });
    }

    /** Alerts are numbered again from the newest down, as the monitor numbers them. */
    private static void loadAlerts(Connection c, CrowdMonitor m, Reader texts) throws SQLException {
        LinkedList<Object[]> rows = new LinkedList<>();
        eachRow(
                c,
                "SELECT * FROM alerts ORDER BY seq",
                rs -> rows.addLast(new Object[] {
                    dt(rs.getTimestamp("happened_at")),
                    AlertKind.valueOf(rs.getString("kind")),
                    rs.getString("ref"),
                    texts.read(rs.getString("text"))
                }));
        long n = rows.size();
        for (Object[] r : rows)
            m.saved().alert(new Alert(n--, (LocalDateTime) r[0], (AlertKind) r[1], (String) r[2], (String) r[3]));
    }

    private static void loadMessages(Connection c, CrowdMonitor m, Reader texts) throws SQLException {
        eachRow(
                c,
                "SELECT * FROM messages ORDER BY id",
                rs -> m.records.restoreMessage(new crowdwatch.core.Records.Message(
                        rs.getInt("id"),
                        dt(rs.getTimestamp("sent")),
                        rs.getString("unit"),
                        rs.getInt("from_unit") == 1,
                        rs.getString("by_name"),
                        rs.getInt("incident"),
                        texts.read(rs.getString("text")),
                        rs.getString("photo"))));
    }

    /** Automation on or off, the officer on duty, a running evacuation, open proposals and the gate counters. */
    private static void loadState(Connection c, CrowdMonitor m, Reader texts) throws SQLException {
        String[] text = new String[3]; // officer, evacuation zone, evacuation started by
        LocalDateTime[] stamp = new LocalDateTime[2]; // officer check-in, evacuation start
        // further zones of the evacuation, the proposals and so on: "evacuation 2", "evacuation 2 by", "proposal 1", "told A03 1" ...
        crowdwatch.ds.AVLTree<String, Object[]> more = new crowdwatch.ds.AVLTree<>();
        eachRow(c, "SELECT * FROM state", rs -> {
            switch (rs.getString("name")) {
                case "automation" -> m.saved().automation(!"OFF".equals(rs.getString("text")));
                case "officer" -> {
                    text[0] = rs.getString("text");
                    stamp[0] = dt(rs.getTimestamp("stamp"));
                }
                case "evacuation" -> {
                    text[1] = rs.getString("text");
                    stamp[1] = dt(rs.getTimestamp("stamp"));
                }
                case "evacuation_by" -> text[2] = rs.getString("text");
                case "gates" -> {
                    String[] g = rs.getString("text").split(",");
                    m.saved().gateCounts(Long.parseLong(g[0]), Long.parseLong(g[1]), Long.parseLong(g[2]), true);
                }
                case "venue_files", "data_key" -> {} // read before
                case "phone" -> m.saved().phoneOpen(Long.parseLong(rs.getString("text")));
                case "phones" -> m.saved().phonesAsked(dt(rs.getTimestamp("stamp")));
                default -> more.insert(
                        rs.getString("name"),
                        new Object[] {texts.read(rs.getString("text")), dt(rs.getTimestamp("stamp"))});
            }
        });
        for (int k = 1; more.search("danger " + k) != null; k++) {
            Object[] d = more.search("danger " + k);
            m.saved().danger((String) d[0], (LocalDateTime) d[1]);
        }
        m.saved().officer(text[0], stamp[0], text[1], text[2], stamp[1]);
        for (int k = 2; more.search("evacuation " + k) != null; k++) {
            Object[] zone = more.search("evacuation " + k), by = more.search("evacuation " + k + " by");
            m.saved().evacuationZone((String) zone[0], by == null ? null : (String) by[0], (LocalDateTime) zone[1]);
        }
        for (int k = 1; more.search("proposal " + k) != null; k++) {
            Object[] p = more.search("proposal " + k);
            m.saved().proposal((String) p[0], (LocalDateTime) p[1]);
        }
        for (int k = 1; more.search("sign " + k) != null; k++) {
            Object[] a = more.search("sign " + k);
            m.saved().sign((String) a[0], (LocalDateTime) a[1]);
        }
        for (String name : more.keysInOrder()) if (name.startsWith("told ")) m.saved().told((String) more.search(name)[0]);
        eachRow(
                c,
                "SELECT name, stamp FROM state WHERE name LIKE '" + SavedState.MADE + "%' ORDER BY stamp",
                rs -> m.saved().made(rs.getString(1).substring(SavedState.MADE.length()), dt(rs.getTimestamp(2))));
        m.saved().orders();
    }

    /** Shuts down the Derby engine cleanly (call once before the program exits). */
    public static void shutdown() {
        shutdown("jdbc:derby:");
    }

    /** Closes this database (if open) so its folder can be moved, leaving other databases open. */
    public void close() {
        schemaReady = false;
        shutdown("jdbc:derby:" + folder.getPath());
    }

    /** @return this database's folder */
    public File folder() {
        return folder;
    }

    // LocalDateTime -> SQL timestamp, keeping null
    private static Timestamp ts(LocalDateTime d) {
        return d == null ? null : Timestamp.valueOf(d);
    }

    // SQL timestamp -> LocalDateTime, keeping null
    private static LocalDateTime dt(Timestamp t) {
        return t == null ? null : t.toLocalDateTime();
    }
}
