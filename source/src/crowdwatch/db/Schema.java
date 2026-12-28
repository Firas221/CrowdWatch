package crowdwatch.db;

import java.sql.*;
import java.time.LocalDateTime;

/** The tables of a venue's database: how they are made, and how those of an earlier version are brought up to date. */
final class Schema {
    private Schema() {}

    // widths of the columns that hold encrypted text: enough for the longest text the monitor accepts, in any script
    static final int DETAILS = FieldCipher.size(400),
            CONTACT = FieldCipher.size(120),
            LINE = FieldCipher.size(400),
            MESSAGE = FieldCipher.size(500),
            // an order of an evacuation names the way, the exits and up to five dangers
            INBOX_TEXT = 1800,
            INBOX = FieldCipher.size(INBOX_TEXT);

    /** Creates the tables if there are none (checked by looking for COUNTERS), and adds what later versions need. */
    static void make(Connection c) throws SQLException {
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
    }

    // jobs done once for a database that an earlier version made
    static final String AUDIT_CLEANED = "audit cleaned", TEXTS_ENCRYPTED = "texts encrypted";

    static boolean isDone(Connection c, String job) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT name FROM done_once WHERE name = ?")) {
            ps.setString(1, job);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static void markDone(Connection c, String job) throws SQLException {
        Sql.run(c, "INSERT INTO done_once VALUES (?, ?)", Sql.one(job, Sql.ts(LocalDateTime.now())), null, false);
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
        widen("state", "text", LINE),
        // the newest messages on the units' phones
        "CREATE TABLE inbox (unit_id VARCHAR(20), number INT, sent TIMESTAMP, kind VARCHAR(20), incident INT, sign VARCHAR(40), text VARCHAR(" + INBOX + "))"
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
}
