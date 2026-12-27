package crowdwatch.db;

import crowdwatch.ds.LinkedList;
import java.sql.*;

/**
 * The audit log in the venue's database: one row for each change that was made or refused, each linked to the one before
 * ({@code net.AuditChain}). A save never touches it, so a row is written at once, also while a save is running.
 */
public final class AuditTable {
    private final Database db;

    AuditTable(Database db) {
        this.db = db;
    }

    // held while an audit row is written; taken after the Database lock when both are needed
    final Object lock = new Object();

    /**
     * @return a sink that writes each audit entry to this database's AUDIT table at once (its own
     *         short transaction), so the trail survives a crash between two saves
     */
    public crowdwatch.net.Accounts.Sink sink() {
        return e -> {
            if (!db.ready())
                synchronized (db) { // the first row may have to make the tables: not while a save runs
                    synchronized (lock) {
                        write(e);
                    }
                }
            else
                synchronized (lock) { // a save never touches the audit table, so it is not waited for
                    write(e);
                }
        };
    }

    // true after an audit row failed: when it comes again it may be there already
    private boolean inDoubt;

    // writes one audit row in its own transaction (and notes it in the journal); the caller holds the lock
    private void write(crowdwatch.net.Accounts.Entry e) {
        try (Connection c = db.open()) {
            db.schema(c);
            if (inDoubt && has(c, e)) return;
            inDoubt = true;
            StringBuilder rec = db.journal() == null ? null : new StringBuilder();
            Sql.run(
                    c,
                    "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq, prev_hash, hash, seal) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    Sql.one(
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
            if (rec != null) db.journal().append(rec.toString());
            inDoubt = false;
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static boolean has(Connection c, crowdwatch.net.Accounts.Entry e) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM audit WHERE seq = ? AND hash = ?")) {
            p.setLong(1, e.seq);
            p.setString(2, e.hash);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** @return the linked audit entries, oldest first (rows written before entries were linked are left out) */
    public LinkedList<crowdwatch.net.Accounts.Entry> chain() throws SQLException {
        LinkedList<crowdwatch.net.Accounts.Entry> out = new LinkedList<>();
        try (Connection c = db.open()) {
            db.schema(c);
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            ROW + " WHERE seq IS NOT NULL ORDER BY seq")) {
                while (rs.next()) out.addLast(entry(rs));
            }
        }
        return out;
    }

    private static final String ROW =
            "SELECT seq, happened_at, username, role, action, summary, ok, prev_hash, hash, seal FROM audit";

    private static crowdwatch.net.Accounts.Entry entry(ResultSet rs) throws SQLException {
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

    /** @return true if the audit entries of earlier versions have not been cleaned yet (see {@link #clean}) */
    public boolean toClean() throws SQLException {
        try (Connection c = db.open()) {
            db.schema(c);
            return !Schema.isDone(c, Schema.AUDIT_CLEANED);
        }
    }

    /**
     * Changes audit entries, once for each database: {@code clean} gives an entry's new form, or null to leave it (see
     * {@link crowdwatch.net.AuditCleaner}).
     *
     * @return how many entries were changed
     */
    public int clean(java.util.function.UnaryOperator<crowdwatch.net.Accounts.Entry> clean) throws SQLException {
        synchronized (db) { // not during a save
            synchronized (lock) {
                int cleaned = db.change((c, rec) -> {
                    int n = 0;
                    try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE);
                            ResultSet rs = st.executeQuery(ROW + " FOR UPDATE")) {
                        while (rs.next()) {
                            crowdwatch.net.Accounts.Entry e = clean.apply(entry(rs));
                            if (e == null) continue;
                            rs.updateString(6, e.summary);
                            if (e.hash != null) rs.updateString(10, e.seal);
                            rs.updateRow();
                            n++;
                        }
                    }
                    Schema.markDone(c, Schema.AUDIT_CLEANED);
                    return n;
                });
                if (cleaned > 0) db.forgetOldPages("AUDIT");
                return cleaned;
            }
        }
    }

    /** @return the number and hash of the newest linked audit entry, or null if there is none */
    public String[] head() throws SQLException {
        try (Connection c = db.open()) {
            db.schema(c);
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
    public String[] read(int max) throws SQLException {
        crowdwatch.ds.LinkedList<String> out = new crowdwatch.ds.LinkedList<>();
        try (Connection c = db.open()) {
            db.schema(c);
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

    /** @return the key that links this venue's audit entries, made from its data key */
    public byte[] key() {
        return db.cipher().derive("crowdwatch audit chain");
    }
}
