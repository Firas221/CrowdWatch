package crowdwatch.db;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.SavedState;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import java.sql.*;
import java.time.LocalDateTime;

/** Puts a venue back into the monitor as it was saved, and decides what happens if its file was changed since. */
final class Loader {
    private final Database db;
    // what was done about a changed venue file, for whoever started the program; null if it was not changed
    String note;

    Loader(Database db) {
        this.db = db;
    }

    // versions of the venue file that are remembered
    private static final int VERSIONS = 20;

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
    boolean load(Connection c, CrowdMonitor m, VenueProfile file, boolean use) throws SQLException {
        note = null;
        String[] profile = new String[1];
        boolean[] saved = {false};
        Sql.eachRow(c, "SELECT profile FROM venue", rs -> {
            if (saved[0]) return;
            saved[0] = true;
            profile[0] = rs.getString(1);
        });
        if (!saved[0]) return false;
        boolean[] keyKnown = {false};
        Sql.eachRow(c, "SELECT text FROM state WHERE name = 'data_key'", rs -> {
            keyKnown[0] = true;
            if (!db.keyMatches(rs.getString(1))) throw new IllegalStateException(FieldCipher.WRONG_KEY);
        });
        VenueProfile was = VenueProfile.parse(profile[0]);
        String[] versions = {crowdwatch.core.VenueChange.fingerprint(was)};
        Sql.eachRow(c, "SELECT text FROM state WHERE name = 'venue_files'", rs -> versions[0] = rs.getString(1));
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
        note = done == null ? "The venue file " + no : "The changed venue file is in use now: " + done;
        m.systemAlert(note);
        return true;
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
        Sql.eachRow(c, "SELECT id, area, category FROM incidents WHERE status <> 'RESOLVED' ORDER BY id", rs -> {
            boolean area = false, category = false;
            for (String[] a : file.areas) area |= a[0].equalsIgnoreCase(rs.getString(2));
            for (String[] k : file.categories) category |= k[0].equalsIgnoreCase(rs.getString(3));
            if (!area) open.addLast("I" + rs.getInt(1) + " is open at " + rs.getString(2));
            else if (!category && !CrowdMonitor.SOS_CODE.equals(rs.getString(3)))
                open.addLast("I" + rs.getInt(1) + " is an open " + rs.getString(3));
        });
        Sql.eachRow(c, "SELECT name, text FROM state WHERE name LIKE 'evacuation%'", rs -> {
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
        StoredTexts texts = db.texts();
        try (var lockHeld = m.write()) {
            m.loadVenue(layout, false);
            loadAreas(c, m);
            loadUnits(c, m);
            loadIncidents(c, m, texts);
            loadHistory(c, m, texts);
            loadAlerts(c, m, texts);
            Sql.eachRow(
                    c,
                    "SELECT value FROM counters WHERE name = 'incident'",
                    rs -> m.setNextIncidentId(rs.getInt(1)));
            loadMessages(c, m, texts);
            loadInbox(c, m, texts);
            Sql.eachRow(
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

    private static void loadAreas(Connection c, CrowdMonitor m) throws SQLException {
        Sql.eachRow(c, "SELECT * FROM area_state", rs -> {
            Area a = m.findArea(rs.getString("id"));
            if (a == null) return;
            a.occupancy = rs.getInt("occupancy");
            a.level = CrowdLevel.valueOf(rs.getString("level"));
            String src = rs.getString("source");
            a.source = src == null ? null : Source.valueOf(src);
            a.updated = Sql.dt(rs.getTimestamp("updated"));
            a.autoIncident = rs.getInt("auto_incident");
            a.rules(rs.getString("rules"));
        });
    }

    private static void loadUnits(Connection c, CrowdMonitor m) throws SQLException {
        Sql.eachRow(c, "SELECT * FROM units", rs -> {
            String id = rs.getString("id");
            Area at = m.findArea(rs.getString("area")); // null if the area is no longer in the venue file
            Unit u = new Unit(id, rs.getString("name"), at != null ? at : m.saved().postOf(id));
            u.status = UnitStatus.valueOf(rs.getString("status"));
            u.rules(rs.getString("rules"));
            m.unitTree().insert(u.id, u);
        });
        Sql.eachRow(c, "SELECT * FROM unit_skills ORDER BY unit_id, seq", rs -> {
            Unit u = m.findUnit(rs.getString("unit_id"));
            if (u != null) u.skills.addLast(rs.getString("skill"));
        });
    }

    /** Incidents in order of their saved queue position, so the FIFO order of every queue is kept. */
    private static void loadIncidents(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        Sql.eachRow(c, "SELECT * FROM incidents ORDER BY queue_pos, reported", rs -> {
            Incident i = incident(rs, m, texts);
            m.incidentTree().insert(i.id, i);
            if (i.status == IncidentStatus.WAITING) m.queue(i.priority).enqueue(i);
            m.saved().call(i);
        });
    }

    private static Incident incident(ResultSet rs, CrowdMonitor m, StoredTexts texts) throws SQLException {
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
                Sql.dt(rs.getTimestamp("reported")));
        i.status = IncidentStatus.valueOf(rs.getString("status"));
        i.unitId = rs.getString("unit_id");
        i.onScene = Sql.dt(rs.getTimestamp("on_scene"));
        i.resolved = Sql.dt(rs.getTimestamp("resolved"));
        i.automatic = rs.getInt("automatic") == 1;
        i.reviewedBy = rs.getString("reviewed_by");
        i.notified = Sql.dt(rs.getTimestamp("notified"));
        i.acknowledged = Sql.dt(rs.getTimestamp("acknowledged"));
        i.reminders = rs.getInt("reminders");
        i.foundAt = Sql.dt(rs.getTimestamp("found_at"));
        i.foundWhere = rs.getString("found_where");
        i.foundBy = rs.getString("found_by");
        i.searchMinutes = rs.getInt("search_min");
        i.lostSteps = rs.getInt("lost_steps");
        i.followUps = rs.getInt("follow_ups");
        // 1 = the long-wait rule acted, 2 = a person sent the unit into danger, 4 = it was told to go on and has not answered
        int handled = rs.getInt("wait_handled");
        i.waitHandled = (handled & 1) != 0;
        i.sentAnyway = (handled & 2) != 0;
        i.toldToGoOn = (handled & 4) != 0;
        return i;
    }

    private static void loadHistory(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        Sql.eachRow(c, "SELECT * FROM history ORDER BY owner_type, owner_id, seq", rs -> {
            HistoryEntry e = new HistoryEntry(Sql.dt(rs.getTimestamp("happened_at")), texts.read(rs.getString("text")));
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
    private static void loadAlerts(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        LinkedList<Object[]> rows = new LinkedList<>();
        Sql.eachRow(
                c,
                "SELECT * FROM alerts ORDER BY seq",
                rs -> rows.addLast(new Object[] {
                    Sql.dt(rs.getTimestamp("happened_at")),
                    AlertKind.valueOf(rs.getString("kind")),
                    rs.getString("ref"),
                    texts.read(rs.getString("text"))
                }));
        long n = rows.size();
        for (Object[] r : rows)
            m.saved().alert(new Alert(n--, (LocalDateTime) r[0], (AlertKind) r[1], (String) r[2], (String) r[3]));
    }

    private static void loadMessages(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        Sql.eachRow(
                c,
                "SELECT * FROM messages ORDER BY id",
                rs -> m.records.restoreMessage(new crowdwatch.core.Records.Message(
                        rs.getInt("id"),
                        Sql.dt(rs.getTimestamp("sent")),
                        rs.getString("unit"),
                        rs.getInt("from_unit") == 1,
                        rs.getString("by_name"),
                        rs.getInt("incident"),
                        texts.read(rs.getString("text")),
                        rs.getString("photo"))));
    }

    private static void loadInbox(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        Sql.eachRow(
                c,
                "SELECT * FROM inbox ORDER BY unit_id, number",
                rs -> m.saved().message(
                        rs.getString("unit_id"),
                        rs.getInt("number"),
                        new UnitMessage(
                                Sql.dt(rs.getTimestamp("sent")),
                                MessageKind.valueOf(rs.getString("kind")),
                                rs.getInt("incident"),
                                texts.read(rs.getString("text")),
                                rs.getString("sign"))));
    }

    /** Automation on or off, the officer on duty, a running evacuation, open proposals and the gate counters. */
    private static void loadState(Connection c, CrowdMonitor m, StoredTexts texts) throws SQLException {
        String[] text = new String[3]; // officer, evacuation zone, evacuation started by
        LocalDateTime[] stamp = new LocalDateTime[2]; // officer check-in, evacuation start
        // further zones of the evacuation, the proposals and so on: "evacuation 2", "evacuation 2 by", "proposal 1", "told A03 1" ...
        crowdwatch.ds.AVLTree<String, Object[]> more = new crowdwatch.ds.AVLTree<>();
        Sql.eachRow(c, "SELECT * FROM state", rs -> {
            switch (rs.getString("name")) {
                case "automation" -> m.saved().automation(!"OFF".equals(rs.getString("text")));
                case "officer" -> {
                    text[0] = rs.getString("text");
                    stamp[0] = Sql.dt(rs.getTimestamp("stamp"));
                }
                case "evacuation" -> {
                    text[1] = rs.getString("text");
                    stamp[1] = Sql.dt(rs.getTimestamp("stamp"));
                }
                case "evacuation_by" -> text[2] = rs.getString("text");
                case "gates" -> {
                    String[] g = rs.getString("text").split(",");
                    m.saved().gateCounts(Long.parseLong(g[0]), Long.parseLong(g[1]), Long.parseLong(g[2]), true);
                }
                case "venue_files", "data_key" -> {} // read before
                case "phone" -> m.saved().phoneOpen(Long.parseLong(rs.getString("text")));
                case "phones" -> m.saved().phonesAsked(Sql.dt(rs.getTimestamp("stamp")));
                default -> more.insert(
                        rs.getString("name"),
                        new Object[] {texts.read(rs.getString("text")), Sql.dt(rs.getTimestamp("stamp"))});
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
        Sql.eachRow(
                c,
                "SELECT name, stamp FROM state WHERE name LIKE '" + SavedState.MADE + "%' ORDER BY stamp",
                rs -> m.saved().made(rs.getString(1).substring(SavedState.MADE.length()), Sql.dt(rs.getTimestamp(2))));
        m.saved().orders();
    }
}
