package crowdwatch.db;

import crowdwatch.core.PersonalText;
import crowdwatch.ds.LinkedList;
import java.sql.*;
import java.time.LocalDateTime;

/**
 * What the database keeps of the past: closed incidents with their histories and the counts of every minute, for reports,
 * replay and requests under data-protection law. Personal details are erased after the venue's retention time.
 */
public final class Archive {
    private final Database db;

    Archive(Database db) {
        this.db = db;
    }

    /**
     * Reads the minute frames between two times (for replay and reports), oldest first.
     */
    public LinkedList<crowdwatch.core.Records.Frame> frames(LocalDateTime from, LocalDateTime to) throws SQLException {
        LinkedList<crowdwatch.core.Records.Frame> out = new LinkedList<>();
        try (Connection c = db.open()) {
            db.schema(c);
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
        try (Connection c = db.open()) {
            db.schema(c);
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
                                Sql.dt(rs.getTimestamp(4)),
                                Sql.dt(rs.getTimestamp(5)),
                                Sql.dt(rs.getTimestamp(6)),
                                Sql.dt(rs.getTimestamp(7)),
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
    public LinkedList<Object[]> search(String text) throws SQLException {
        LinkedList<Object[]> out = new LinkedList<>();
        String needle = text.toLowerCase(java.util.Locale.ROOT);
        StoredTexts texts = db.texts();
        try (Connection c = db.open()) {
            db.schema(c);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT id, category, area, reported, details, contact FROM incident_archive")) {
                while (rs.next()) {
                    String d = texts.read(rs.getString(5)), ct = texts.read(rs.getString(6));
                    if ((d != null && d.toLowerCase(java.util.Locale.ROOT).contains(needle))
                            || (ct != null
                                    && ct.toLowerCase(java.util.Locale.ROOT).contains(needle)))
                        out.addLast(new Object[] {
                            rs.getInt(1), rs.getString(2), rs.getString(3), Sql.dt(rs.getTimestamp(4)), d, ct
                        });
                }
            }
        }
        return out;
    }

    /** Finds lines in the histories of archived incidents that contain a text: { incident, time, line }. */
    public LinkedList<Object[]> searchLines(String text) throws SQLException {
        LinkedList<Object[]> out = new LinkedList<>();
        PersonalText wanted = new PersonalText(0, "").add(text);
        try (Connection c = db.open()) {
            db.schema(c);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT owner_id, happened_at, text FROM history_archive")) {
                StoredTexts r = db.texts();
                while (rs.next()) {
                    String line = r.read(rs.getString(3));
                    if (wanted.in(line))
                        out.addLast(new Object[] {rs.getString(1), Sql.dt(rs.getTimestamp(2)), line});
                }
            }
        }
        return out;
    }

    /** Adds the details and contact of an archived incident, as they were typed, to what is to be erased. */
    public void addTexts(int id, PersonalText person) throws SQLException {
        try (Connection c = db.open()) {
            db.schema(c);
            try (PreparedStatement ps =
                    c.prepareStatement("SELECT details, contact FROM incident_archive WHERE id = ?")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    StoredTexts r = db.texts();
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
     * @param person the incident's texts (see {@link #addTexts})
     * @return true if the incident is in the archive
     */
    public boolean erase(int id, PersonalText person) throws SQLException {
        return db.change((c, rec) -> {
            boolean archived = Sql.run(
                            c,
                            "UPDATE incident_archive SET details = ?, contact = NULL WHERE id = ?",
                            Sql.one(PersonalText.ERASED, id),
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
    public int eraseText(String text) throws SQLException {
        PersonalText person = new PersonalText(0, PersonalText.ERASED).add(text);
        return db.change((c, rec) -> {
            LinkedList<Object[]> rows = new LinkedList<>();
            StoredTexts r = db.texts();
            Sql.eachRow(c, "SELECT id, details, contact FROM incident_archive", rs -> {
                String d = r.read(rs.getString(2)), ct = r.read(rs.getString(3));
                String d2 = person.erase(d), ct2 = person.erase(ct);
                if (java.util.Objects.equals(d, d2) && java.util.Objects.equals(ct, ct2)) return;
                rows.addLast(new Object[] {
                    db.cipher().encrypt(d2, Schema.DETAILS), db.cipher().encrypt(ct2, Schema.CONTACT), rs.getInt(1)
                });
            });
            Sql.run(c, "UPDATE incident_archive SET details = ?, contact = ? WHERE id = ?", rows, rec, false);
            return rows.size() + rewriteLines(c, "owner_id IS NOT NULL", person::erase, rec);
        });
    }

    // changes lines of the archived histories; "which" is one of the conditions above, never input
    private int rewriteLines(
            Connection c, String which, java.util.function.UnaryOperator<String> change, StringBuilder rec)
            throws SQLException {
        LinkedList<Object[]> rows = new LinkedList<>();
        StoredTexts r = db.texts();
        Sql.eachRow(
                c,
                "SELECT owner_type, owner_id, seq, text FROM history_archive WHERE owner_type = 'I' AND " + which,
                rs -> {
                    String line = r.read(rs.getString(4));
                    String now = line == null ? null : change.apply(line);
                    if (now != null && !now.equals(line))
                        rows.addLast(new Object[] {
                            db.cipher().encrypt(now, Schema.LINE), rs.getString(1), rs.getString(2), rs.getInt(3)
                        });
                });
        Sql.run(
                c,
                "UPDATE history_archive SET text = ? WHERE owner_type = ? AND owner_id = ? AND seq = ?",
                rows,
                rec,
                false);
        return rows.size();
    }

    /**
     * Appends the snapshot's archived incidents, their history and the minute frames, drops frames older than
     * {@link Database#FRAME_DAYS} and erases personal details past the retention time; part of the save's transaction.
     *
     * @return the rows appended
     */
    int add(Connection c, Snapshot s, StringBuilder rec) throws SQLException {
        Sql.run(
                c,
                "INSERT INTO incident_archive VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                s.archiveRows,
                rec,
                false);
        Sql.run(c, "INSERT INTO history_archive VALUES (?,?,?,?,?)", s.archiveHistory, rec, false);
        LinkedList<Object[]> frameRows = new LinkedList<>();
        for (crowdwatch.core.Records.Frame f : s.frames)
            for (int k = 0; k < f.ids.length; k++)
                frameRows.addLast(new Object[] {Sql.ts(f.minute), f.ids[k], f.occupancy[k], f.level[k]});
        Sql.run(c, "INSERT INTO frames VALUES (?,?,?,?)", frameRows, rec, false);
        Sql.run(
                c,
                "DELETE FROM frames WHERE at_minute < ?",
                Sql.one(Timestamp.valueOf(s.now.minusDays(Database.FRAME_DAYS))),
                rec,
                true);
        if (s.retentionDays > 0) forgetOld(c, Timestamp.valueOf(s.now.minusDays(s.retentionDays)), rec);
        return s.archiveRows.size() + s.archiveHistory.size() + frameRows.size();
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
        Sql.run(c, "UPDATE incident_archive SET details = NULL, contact = NULL" + old, Sql.one(before), rec, true);
        for (int id : ids) rewriteLines(c, "owner_id = '" + id + "'", PersonalText::withoutNote, rec);
    }

    // true once no text that an earlier version stored readable is left in the database
    private boolean encrypted;

    /** @return true once no text that an earlier version stored readable is left */
    boolean encrypted() {
        return encrypted;
    }

    /**
     * Encrypts archived history lines an earlier version wrote readable, a few thousand with each save (a standby gets
     * them with its next full copy). Every other table is written anew, encrypted, by the first save.
     */
    void encryptOldLines(Connection c) throws SQLException {
        if (encrypted) return;
        int n = 0;
        try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE)) {
            st.setMaxRows(2000);
            try (ResultSet rs = st.executeQuery(
                    "SELECT text FROM history_archive WHERE text NOT LIKE '" + FieldCipher.PREFIX + "%' FOR UPDATE")) {
                for (; rs.next(); n++) {
                    rs.updateString(1, db.cipher().encrypt(rs.getString(1), Schema.LINE));
                    rs.updateRow();
                }
            }
        }
        encrypted = n == 0;
    }

    // after the save that found nothing readable any more: no readable copy stays in old pages either
    void forgetReadable() throws SQLException {
        try (Connection c = db.open()) {
            if (Schema.isDone(c, Schema.TEXTS_ENCRYPTED)) return;
            db.forgetOldPages("ALERTS", "HISTORY", "HISTORY_ARCHIVE", "MESSAGES", "INCIDENTS", "INCIDENT_ARCHIVE");
            Schema.markDone(c, Schema.TEXTS_ENCRYPTED);
        }
    }
}
