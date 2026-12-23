package crowdwatch.db;

import java.io.File;
import java.sql.*;
import java.time.LocalDateTime;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import java.util.Locale;

/**
 * Saves and loads the complete state of one venue in an embedded Apache Derby database.
 * <p>
 * Each venue has its own database folder (crowdwatch-data/&lt;code&gt;). The venue profile text
 * is stored as well, so a saved venue can be restored even if its .venue file is gone.
 * A save replaces all rows in one transaction, so a failed save leaves the previous copy intact.
 */
public class Database {
    // deletion order: child tables before the tables they reference
    private static final String[] TABLES = {
        "history", "alerts", "incidents", "unit_skills", "units", "area_state", "venue", "counters", "state", "messages"
    };
    /** Days the minute-by-minute counts (frames) are kept for replay and reports. */
    public static final int FRAME_DAYS = 90;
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
    public Database(String folder) {
        File f = new File(folder).getAbsoluteFile();
        f.getParentFile().mkdirs();
        // Derby reads this once, when its engine starts: the first database of the program decides; an explicit
        // -Dderby.stream.error.file (the tests give one outside their temporary folders) is kept
        if (System.getProperty("derby.stream.error.file") == null)
            System.setProperty("derby.stream.error.file", f.getPath() + ".log");
        this.url = "jdbc:derby:" + f.getPath() + ";create=true";
        this.folderName = f.getName();
        this.folder = f;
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
    public synchronized String copyMarked(File dir) throws SQLException {
        synchronized (auditLock) { // no audit row lands between the copy and the mark
            copyTo(dir);
            Journal j = journal;
            return j == null ? "" : j.epoch + ":" + j.last();
        }
    }

    /** Runs a journal entry's statements as one transaction (a standby catching up after it takes over). */
    public synchronized void replay(String entry) throws SQLException {
        synchronized (auditLock) {
            replayEntry(entry);
        }
    }

    private void replayEntry(String entry) throws SQLException {
        try (Connection c = open()) {
            schema(c);
            c.setAutoCommit(false);
            try {
                for (Journal.Statement st : Journal.statements(entry)) run(c, st.sql(), st.rows(), null, false);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** @return the name of the database folder (the venue's safe code) */
    public String folderName() {
        return folderName;
    }

    /**
     * Copies the whole database, while it stays in use, into a folder (Derby's online backup).
     *
     * @param dir an empty folder; the copy is made in dir/&lt;folder name&gt;
     * @return the copied database folder
     */
    public synchronized File copyTo(File dir) throws SQLException {
        dir.mkdirs();
        try (Connection c = open();
                java.sql.CallableStatement cs = c.prepareCall("CALL SYSCS_UTIL.SYSCS_BACKUP_DATABASE(?)")) {
            cs.setString(1, dir.getPath());
            cs.execute();
        }
        return new File(dir, folderName);
    }

    // encrypts columns 5 and 6 (details, contact) of incident rows
    private void encryptRows(LinkedList<Object[]> rows) {
        FieldCipher c = cipher();
        for (Object[] r : rows) {
            r[4] = c.encrypt((String) r[4]);
            r[5] = c.encrypt((String) r[5]);
        }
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
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException q)
                for (SQLException n = q; n != null; n = n.getNextException())
                    if (n.getMessage() != null && n.getMessage().contains("Another instance of Derby"))
                        return "the database is already in use by another CrowdWatch program on this computer. Close it first, or use a different folder.";
        }
        return String.valueOf(e.getMessage());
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
        return DriverManager.getConnection(url);
    }

    /** Creates the tables the first time the database is opened (checked by looking for COUNTERS). */
    private void schema(Connection c) throws SQLException {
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
        "ALTER TABLE incidents ALTER COLUMN details SET DATA TYPE VARCHAR(1200)",
        "ALTER TABLE incidents ALTER COLUMN contact SET DATA TYPE VARCHAR(400)",
        "ALTER TABLE incident_archive ALTER COLUMN details SET DATA TYPE VARCHAR(1200)",
        "ALTER TABLE incident_archive ALTER COLUMN contact SET DATA TYPE VARCHAR(400)",
        // every area's count once a minute (replay and reports), and the messages between units and the control
        // room
        "CREATE TABLE frames (at_minute TIMESTAMP, area VARCHAR(40), occupancy INT, level VARCHAR(10))",
        "CREATE INDEX frames_minute ON frames(at_minute)",
        "CREATE TABLE messages (id INT, sent TIMESTAMP, unit VARCHAR(20), from_unit INT, by_name VARCHAR(40), incident INT, text VARCHAR(1400), photo VARCHAR(80))",
        // audit entries numbered and linked to the one before (rows written earlier keep these empty)
        "ALTER TABLE audit ADD COLUMN seq BIGINT",
        "ALTER TABLE audit ADD COLUMN prev_hash VARCHAR(64)",
        "ALTER TABLE audit ADD COLUMN hash VARCHAR(64)",
        "CREATE INDEX audit_seq ON audit(seq)"
    };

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
    public synchronized void save(CrowdMonitor m) throws SQLException {
        Snapshot s;
        try (var lockHeld = m.write()) {
            s = new Snapshot(m);
        }
        try {
            write(s);
        } catch (SQLException | RuntimeException e) {
            m.returnArchive(s.archived); // not written: keep them for the next save
            try (var lockHeld = m.write()) {
                m.records.returnUnsaved(s.frames);
            }
            throw e;
        }
        m.noteSaved(m.now(), backupIfDue());
    }

    // true once the tables are known to exist, so an audit row does not re-check the schema
    private volatile boolean auditReady;
    // held while an audit row is written; taken after the Database lock when both are needed
    private final Object auditLock = new Object();

    /**
     * @return a sink that writes each audit entry to this database's AUDIT table at once (its own
     *         short transaction), so the trail survives a crash between two saves
     */
    public crowdwatch.net.Accounts.Sink auditSink() {
        return e -> {
            if (!auditReady)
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

    // writes one audit row in its own transaction (and notes it in the journal); the caller holds auditLock
    private void writeAudit(crowdwatch.net.Accounts.Entry e) {
        try (Connection c = open()) {
            if (!auditReady) {
                schema(c);
                auditReady = true;
            }
            StringBuilder rec = journal == null ? null : new StringBuilder();
            run(
                    c,
                    "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq, prev_hash, hash) VALUES (?,?,?,?,?,?,?,?,?)",
                    one(
                            Timestamp.valueOf(e.at),
                            e.user,
                            e.role,
                            e.action,
                            e.summary,
                            e.ok ? 1 : 0,
                            e.seq,
                            e.prev,
                            e.hash),
                    rec,
                    false);
            if (rec != null) journal.append(rec.toString());
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** @return the key that links this venue's audit entries, made from its data key */
    public byte[] auditKey() {
        return cipher().derive("crowdwatch audit chain");
    }

    /** @return the linked audit entries, oldest first (rows written before entries were linked are left out) */
    public LinkedList<crowdwatch.net.Accounts.Entry> auditChain() throws SQLException {
        LinkedList<crowdwatch.net.Accounts.Entry> out = new LinkedList<>();
        try (Connection c = open()) {
            schema(c);
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT seq, happened_at, username, role, action, summary, ok, prev_hash, hash FROM audit WHERE seq IS NOT NULL ORDER BY seq")) {
                while (rs.next())
                    out.addLast(new crowdwatch.net.Accounts.Entry(
                            rs.getLong(1),
                            rs.getTimestamp(2).toLocalDateTime(),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getString(6),
                            rs.getInt(7) == 1,
                            rs.getString(8),
                            rs.getString(9)));
            }
        }
        return out;
    }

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
        try (Connection c = open()) {
            schema(c);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT id, category, area, reported, details, contact FROM incident_archive")) {
                while (rs.next()) {
                    String d = cipher().decrypt(rs.getString(5)), ct = cipher().decrypt(rs.getString(6));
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

    /** Erases the details and contact of an archived incident. @return true if a row was changed */
    public synchronized boolean eraseArchived(int id) throws SQLException {
        try (Connection c = open()) {
            schema(c);
            StringBuilder rec = journal == null ? null : new StringBuilder();
            boolean changed = run(
                            c,
                            "UPDATE incident_archive SET details = ?, contact = NULL WHERE id = ?",
                            one("(erased on request)", id),
                            rec,
                            true)
                    > 0;
            if (rec != null && rec.length() > 0) journal.append(rec.toString());
            return changed;
        }
    }

    /** Daily backups are kept for this many days. */
    public static final int BACKUP_DAYS = 7;
    // date of the newest backup made by this program
    private java.time.LocalDate lastBackup;

    /** @return the users file kept next to this database's folder (crowdwatch-data/accounts.txt) */
    public java.nio.file.Path accountsFile() {
        return folder.toPath().resolveSibling("accounts.txt");
    }

    /**
     * Makes the day's backup after the first save of each day: Derby copies the whole database,
     * while it stays in use, to backups/&lt;date&gt;/ next to the database folder, with the users file
     * and a check of the data key, so {@link Restore} can bring back both. Only the newest
     * {@link #BACKUP_DAYS} backups are kept. A failed backup never stops the save.
     *
     * @return the new backup folder, or null if none was made
     */
    private String backupIfDue() {
        java.time.LocalDate today = java.time.LocalDate.now();
        if (today.equals(lastBackup)) return null;
        File dir = new File(folder.getParentFile(), "backups" + File.separator + folderName + File.separator + today);
        try (Connection c = open();
                java.sql.CallableStatement cs = c.prepareCall("CALL SYSCS_UTIL.SYSCS_BACKUP_DATABASE(?)")) {
            if (!new File(dir, folderName).exists()) {
                dir.mkdirs();
                cs.setString(1, dir.getPath());
                cs.execute();
                java.nio.file.Files.writeString(new File(dir, Restore.KEY_CHECK_FILE).toPath(), keyCheck());
                java.nio.file.Path users = accountsFile();
                if (java.nio.file.Files.exists(users)) {
                    java.nio.file.Path to = dir.toPath().resolve(users.getFileName());
                    java.nio.file.Files.copy(users, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    crowdwatch.net.Accounts.ownerOnlyFile(to);
                }
            }
            lastBackup = today;
            prune(dir.getParentFile());
            File copy = backupCopyFolder();
            if (copy != null) {
                // a second copy on another disk or a network folder, so losing this computer does not lose the backups
                File to = new File(copy, folderName + File.separator + today);
                try {
                    copyTree(dir.toPath(), to.toPath());
                    prune(to.getParentFile());
                    lastCopy = to.getPath();
                } catch (java.io.IOException e) {
                    lastCopy = "FAILED: " + e.getMessage();
                }
            }
            return dir.getPath();
        } catch (SQLException | java.io.IOException | RuntimeException e) {
            lastBackup = today; // try again tomorrow, not on every save
            return null;
        }
    }

    /** System property and environment variable naming a second folder for the daily backups. */
    public static final String COPY_PROPERTY = "crowdwatch.backupCopy", COPY_VARIABLE = "CROWDWATCH_BACKUP_COPY";
    // where the last backup was copied, or why it failed; null if no copy folder is set
    private volatile String lastCopy;

    /** @return where the newest backup was copied to (or "FAILED: reason"), null if no second folder is set */
    public String lastBackupCopy() {
        return lastCopy;
    }

    /** @return the second backup folder (another drive or a network share), or null if none is set */
    public static File backupCopyFolder() {
        String v = System.getProperty(COPY_PROPERTY);
        if (v == null || v.isBlank()) v = System.getenv(COPY_VARIABLE);
        return v == null || v.isBlank() ? null : new File(v);
    }

    // keeps the newest BACKUP_DAYS dated folders in a backup folder
    private static void prune(File parent) {
        File[] old = parent.listFiles(File::isDirectory);
        if (old != null && old.length > BACKUP_DAYS) {
            java.util.Arrays.sort(old);
            for (int k = 0; k < old.length - BACKUP_DAYS; k++) deleteTree(old[k]);
        }
    }

    // copies a folder with everything in it
    static void copyTree(java.nio.file.Path from, java.nio.file.Path to) throws java.io.IOException {
        try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(from)) {
            for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) all::iterator) {
                java.nio.file.Path t = to.resolve(from.relativize(p).toString());
                if (java.nio.file.Files.isDirectory(p)) java.nio.file.Files.createDirectories(t);
                else java.nio.file.Files.copy(p, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Deletes a folder and everything in it. */
    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    /** Writes a snapshot as one transaction: replaces the current state and appends to the archive. */
    private void write(Snapshot s) throws SQLException {
        if (!safeName(s.code).equals(folderName))
            throw new IllegalStateException(
                    "Venue '" + s.code + "' does not belong to database '" + folderName + "'; not saved.");
        Table[] tables = {
            new Table("history", s.history, 3),
            new Table("alerts", s.alerts, 1),
            new Table("incidents", s.incidents, 1),
            new Table("unit_skills", s.skills, 2),
            new Table("units", s.units, 1),
            new Table("area_state", s.areas, 1),
            new Table("venue", s.venue, 1),
            new Table("counters", s.counters, 1),
            new Table("state", s.state, 1),
            new Table("messages", s.messages, 1)
        };
        java.util.HashMap<String, java.util.HashMap<String, Long>> before = held;
        held = null;
        for (Table t : tables) t.compare(before == null ? null : before.get(t.name));
        encryptRows(tables[2].changed());
        encryptRows(s.archiveRows);
        for (Object[] r : tables[9].changed()) r[6] = cipher().encrypt((String) r[6]); // messages may name people
        int written = 0;
        StringBuilder rec = journal == null ? null : new StringBuilder();
        try (Connection c = open()) {
            schema(c);
            c.setAutoCommit(false);
            try {
                if (before == null) for (String t : TABLES) run(c, "DELETE FROM " + t, null, rec, false);
                for (Table t : tables) written += t.delete(c, before == null, rec);
                for (int k = tables.length - 1; k >= 0; k--) written += tables[k].write(c, rec);
                written += writeArchive(c, s, rec);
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
        if (s.retentionDays > 0)
            s.erased = run(
                    c,
                    "UPDATE incident_archive SET details = NULL, contact = NULL WHERE resolved < ? AND (details IS NOT NULL OR contact IS NOT NULL)",
                    one(Timestamp.valueOf(s.now.minusDays(s.retentionDays))),
                    rec,
                    true);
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
        final java.util.HashMap<String, Long> now = new java.util.HashMap<>();
        final LinkedList<Object[]> inserts = new LinkedList<>(), updates = new LinkedList<>();
        final LinkedList<String> deletes = new LinkedList<>();

        Table(String name, LinkedList<Object[]> rows, int keys) {
            this.name = name;
            this.rows = rows;
            this.keys = keys;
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
        // incidents taken from the monitor's archive queue by this snapshot
        final LinkedList<Incident> archived;
        // minute frames not saved yet, and the messages
        final LinkedList<crowdwatch.core.Records.Frame> frames;
        final LinkedList<Object[]> messages = new LinkedList<>();
        // personal data of archived incidents older than this many days is erased (0 = keep)
        final int retentionDays;
        final LocalDateTime now;
        // archived incidents whose personal data the last save erased
        int erased;

        // the caller holds the monitor's lock
        Snapshot(CrowdMonitor m) {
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
                    a.autoIncident
                });
            for (Unit u : m.unitTree().inOrder()) {
                units.addLast(new Object[] {fit(u.id, 20), fit(u.name, 80), fit(u.area.id, 40), u.status.name()});
                int k = 0;
                for (String sk : u.skills) skills.addLast(new Object[] {fit(u.id, 20), k++, fit(sk, 40)});
                addHistory("U", u.id, u.history);
            }
            frames = m.records.takeUnsaved();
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
            archived = m.takeArchive();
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
            if (m.evacuationZone() != null) {
                state.addLast(new Object[] {"evacuation", fit(m.evacuationZone(), 400), ts(m.evacuationStarted())});
                state.addLast(new Object[] {"evacuation_by", fit(m.evacuationBy(), 400), null});
            }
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
                i.waitHandled ? 1 : 0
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
    public synchronized boolean load(CrowdMonitor m) throws SQLException {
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
            try (var lockHeld = m.write()) {
                m.loadVenue(VenueProfile.parse(profile[0]), false);
                loadAreas(c, m);
                loadUnits(c, m);
                loadIncidents(c, m);
                loadHistory(c, m);
                loadAlerts(c, m);
                eachRow(
                        c,
                        "SELECT value FROM counters WHERE name = 'incident'",
                        rs -> m.setNextIncidentId(rs.getInt(1)));
                loadMessages(c, m);
                eachRow(
                        c,
                        "SELECT value FROM counters WHERE name = 'archived'",
                        rs -> m.setArchivedCount(rs.getInt(1)));
                loadState(c, m);
            }
            return true;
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
        });
    }

    private static void loadUnits(Connection c, CrowdMonitor m) throws SQLException {
        eachRow(c, "SELECT * FROM units", rs -> {
            Unit u = new Unit(rs.getString("id"), rs.getString("name"), m.findArea(rs.getString("area")));
            u.status = UnitStatus.valueOf(rs.getString("status"));
            m.unitTree().insert(u.id, u);
        });
        eachRow(c, "SELECT * FROM unit_skills ORDER BY unit_id, seq", rs -> {
            Unit u = m.findUnit(rs.getString("unit_id"));
            if (u != null) u.skills.addLast(rs.getString("skill"));
        });
    }

    /** Incidents in order of their saved queue position, so the FIFO order of every queue is kept. */
    private void loadIncidents(Connection c, CrowdMonitor m) throws SQLException {
        eachRow(c, "SELECT * FROM incidents ORDER BY queue_pos, reported", rs -> {
            Incident i = incident(rs, m);
            m.incidentTree().insert(i.id, i);
            if (i.status == IncidentStatus.WAITING) m.queue(i.priority).enqueue(i);
        });
    }

    private Incident incident(ResultSet rs, CrowdMonitor m) throws SQLException {
        Incident i = new Incident(
                rs.getInt("id"),
                m.findCategory(rs.getString("category")),
                Priority.valueOf(rs.getString("priority")),
                m.findArea(rs.getString("area")),
                cipher().decrypt(rs.getString("details")),
                cipher().decrypt(rs.getString("contact")),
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
        i.waitHandled = rs.getInt("wait_handled") == 1;
        return i;
    }

    private static void loadHistory(Connection c, CrowdMonitor m) throws SQLException {
        eachRow(c, "SELECT * FROM history ORDER BY owner_type, owner_id, seq", rs -> {
            HistoryEntry e = new HistoryEntry(dt(rs.getTimestamp("happened_at")), rs.getString("text"));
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
    private static void loadAlerts(Connection c, CrowdMonitor m) throws SQLException {
        LinkedList<Object[]> rows = new LinkedList<>();
        eachRow(
                c,
                "SELECT * FROM alerts ORDER BY seq",
                rs -> rows.addLast(new Object[] {
                    dt(rs.getTimestamp("happened_at")),
                    AlertKind.valueOf(rs.getString("kind")),
                    rs.getString("ref"),
                    rs.getString("text")
                }));
        long n = rows.size();
        for (Object[] r : rows)
            m.restoreAlert(new Alert(n--, (LocalDateTime) r[0], (AlertKind) r[1], (String) r[2], (String) r[3]));
    }

    private void loadMessages(Connection c, CrowdMonitor m) throws SQLException {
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
                        cipher().decrypt(rs.getString("text")),
                        rs.getString("photo"))));
    }

    /** Automation on or off, the officer on duty, a running evacuation and the gate counters. */
    private static void loadState(Connection c, CrowdMonitor m) throws SQLException {
        String[] text = new String[3]; // officer, evacuation zone, evacuation started by
        LocalDateTime[] stamp = new LocalDateTime[2]; // officer check-in, evacuation start
        eachRow(c, "SELECT * FROM state", rs -> {
            switch (rs.getString("name")) {
                case "automation" -> m.restoreAutomation(!"OFF".equals(rs.getString("text")));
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
                    m.restoreGateCounts(Long.parseLong(g[0]), Long.parseLong(g[1]), Long.parseLong(g[2]), true);
                }
                default -> {}
            }
        });
        m.restoreState(text[0], stamp[0], text[1], text[2], stamp[1]);
    }

    /** Shuts down the Derby engine cleanly (call once before the program exits). */
    public static void shutdown() {
        try {
            DriverManager.getConnection("jdbc:derby:;shutdown=true");
        } catch (SQLException ignored) {
        }
    }

    /** Closes this database (if open) so its folder can be moved, leaving other databases open. */
    public void close() {
        try {
            DriverManager.getConnection("jdbc:derby:" + folder.getPath() + ";shutdown=true");
        } catch (SQLException ignored) {
        }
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
