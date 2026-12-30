package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;

/**
 * What the database keeps beside areas, units and incidents, and how it is put back after a restart or a takeover: the
 * officer's check-in, the evacuations and proposals, places nobody is led through, public messages waiting for approval, the
 * gate counts, the alerts, which of them the officer's phone was not told yet, when a unit's phone was heard of last, the
 * versions of the venue file that were used, and which changes were made lately ({@link MadeBefore}).
 * {@link CrowdMonitor#saved()} gives it out. Each method takes the monitor's lock itself.
 */
public final class SavedState {
    private final CrowdMonitor m;
    private final Supervision supervision;
    private final Evacuation evacuation;
    private final GateCounts gates;
    private final AlertLog alerts;

    SavedState(CrowdMonitor m, Supervision supervision, Evacuation evacuation, GateCounts gates, AlertLog alerts) {
        this.m = m;
        this.supervision = supervision;
        this.evacuation = evacuation;
        this.gates = gates;
        this.alerts = alerts;
    }

    /** Adds a loaded alert at the back of the list; new alerts are numbered after the highest loaded one. */
    public void alert(Alert a) {
        alerts.restore(a);
    }

    /** Puts back who still waits for the help they called for; the units are loaded already, nothing is sent yet. */
    public void call(Incident i) {
        try (var lockHeld = m.write()) {
            m.sosResponse.restore(i);
        }
    }

    /** Restores the gate counts after loading from the database. */
    public void gateCounts(long baseline, long in, long out, boolean counting) {
        try (var lockHeld = m.write()) {
            gates.baseline = baseline;
            gates.in = in;
            gates.out = out;
            gates.counting = counting;
        }
    }

    /** Sets automatic dispatch as it was saved, without raising an alert. */
    public void automation(boolean on) {
        try (var lockHeld = m.write()) {
            m.automation = on;
        }
    }

    /**
     * @return the evacuation's zones, the open proposals, the places nobody is led through, who was told to hold people back or
     *         let them through, the public messages waiting for approval, when a unit's phone asked last and how many alerts the
     *         officer's phone was not told yet, as the database keeps them: {name, text, time}
     */
    public LinkedList<Object[]> rows() {
        try (var lockHeld = m.read()) {
            LinkedList<Object[]> out = new LinkedList<>();
            int k = 0;
            for (Evacuation.Zone z : evacuation.zones()) {
                // the first zone is stored as versions before 2.5 stored the only one
                String name = k == 0 ? "evacuation" : "evacuation " + (k + 1);
                out.addLast(new Object[] {name, z.name(), z.started()});
                out.addLast(new Object[] {k == 0 ? "evacuation_by" : name + " by", z.by(), null});
                k++;
            }
            k = 0;
            for (Object[] p : m.rules.proposals.saved()) out.addLast(new Object[] {"proposal " + ++k, p[0], p[1]});
            k = 0;
            for (Object[] d : m.dangers.saved()) out.addLast(new Object[] {"danger " + ++k, d[0], d[1]});
            for (String[] w : m.rules.holds.saved()) out.addLast(new Object[] {"told " + w[0], w[1], null});
            k = 0;
            for (AutoRules.Announcement a : m.rules.pending())
                out.addLast(new Object[] {"sign " + ++k, a.ref + "|" + a.text, a.time});
            for (MadeBefore.Change c : made.all()) out.addLast(new Object[] {MADE + c.mark(), "1", c.at()});
            // alerts get new numbers when they are loaded, so what is kept is how many are newer than the mark
            if (venueFiles != null) out.addLast(new Object[] {"venue_files", venueFiles, null});
            if (m.phones.last() != null) out.addLast(new Object[] {"phones", "asked", m.phones.last()});
            if (m.dutyPhone.mark() >= 0)
                out.addLast(new Object[] {"phone", Long.toString(Math.max(0, alerts.newest() - m.dutyPhone.mark())), null});
            return out;
        }
    }

    /** Puts back a place nobody is led through, as {@link #rows} gave it; before the evacuation, so that its plan heeds it. */
    public void danger(String saved, LocalDateTime since) {
        try (var lockHeld = m.write()) {
            m.dangers.restore(saved, since);
        }
    }

    /** Puts back what a unit was told about the people who go into an area, as {@link #rows} gave it. */
    public void told(String saved) {
        try (var lockHeld = m.write()) {
            m.rules.holds.restore(saved);
        }
    }

    /** Puts back a further zone of an evacuation loaded from the database (see {@link #officer}). */
    public void evacuationZone(String zone, String by, LocalDateTime started) {
        try (var lockHeld = m.write()) {
            evacuation.restore(zone, by, started);
        }
    }

    /** Puts back when a unit's phone asked for the last time before the restart. */
    public void phonesAsked(LocalDateTime last) {
        try (var lockHeld = m.write()) {
            m.phones.restore(last);
        }
    }

    /** Puts back how many of the newest alerts (loaded before) the officer's phone was not told yet. */
    public void phoneOpen(long open) {
        m.dutyPhone.mark(Math.max(0, alerts.newest() - open));
    }

    /** Puts back a public message that waits for approval, as {@link #rows} gave it. */
    public void sign(String saved, LocalDateTime time) {
        int bar = saved.indexOf('|');
        try (var lockHeld = m.write()) {
            if (bar >= 0) m.rules.signs.restore(saved.substring(0, bar), saved.substring(bar + 1), time);
        }
    }

    /** What the name of a saved mark begins with (see {@link #made}). */
    public static final String MADE = "made ";

    private final MadeBefore made = new MadeBefore();

    /**
     * Notes that a change was made that may be sent again, because its answer can get lost. It is saved with the change
     * itself if the caller holds the monitor's lock around both.
     *
     * @param mark at most 32 characters that stand for the change and for whoever sent it
     */
    public void made(String mark) {
        try (var lockHeld = m.write()) {
            made.add(mark, m.now());
        }
    }

    /** Puts back a mark, as {@link #rows} gave it; the oldest first. */
    public void made(String mark, LocalDateTime at) {
        try (var lockHeld = m.write()) {
            made.add(mark, at);
        }
    }

    /** @return true if the change with this mark was made lately, also if that was before a restart or a takeover */
    public boolean wasMade(String mark) {
        try (var lockHeld = m.read()) {
            return made.has(mark);
        }
    }

    // the versions of the venue file used so far (see VenueChange.fingerprint), newest first
    private String venueFiles;

    /** @return the versions of the venue file used so far, newest first, with blanks between them */
    public String venueFiles() {
        return venueFiles;
    }

    /** Puts back which versions of the venue file were used. */
    public void venueFiles(String versions) {
        venueFiles = versions;
    }

    /**
     * After the saved state was loaded into a changed venue: units follow the file. One that is new in it is added, one
     * whose line changed gets its name and skills, and one that was taken out of it goes, unless it has a task.
     *
     * @param was the file used before
     */
    public void followVenueFile(VenueProfile was) {
        try (var lockHeld = m.write()) {
            for (String[] row : m.venue().units) {
                String[] before = VenueChange.row(was.units, row[0]);
                Unit u = m.findUnit(row[0]);
                String[] skills = row.length > 3 ? row[3].split(",") : new String[0];
                if (u == null) m.addUnit(row[0], row[1], row[2], skills);
                else if (before == null || !java.util.Arrays.equals(before, row)) {
                    u.name = row[1].trim();
                    u.skills.clear();
                    for (String s : skills) if (!s.isBlank()) u.skills.addLast(s.trim());
                }
            }
            for (String[] row : was.units) {
                Unit u = m.findUnit(row[0]);
                if (u == null || VenueChange.row(m.venue().units, row[0]) != null) continue;
                if (m.activeIncident(u.id) == null) m.unitTree().delete(u.id);
                else u.offAfterTask = true; // it finishes its task first
            }
            for (Unit u : m.unitTree().inOrder()) {
                if (u.stagedFor != null && m.findArea(u.stagedFor) == null) u.stagedFor = null;
                if (u.reinforcing != null && m.findArea(u.reinforcing) == null) u.reinforcing = u.home = null;
                if (u.home != null && m.findArea(u.home) == null) u.home = null;
            }
            // other thresholds or capacities: what is HIGH now is dealt with now, not at the next count
            for (Area a : m.areaTree().inOrder()) {
                CrowdLevel level = m.rules.events.levelNow(a);
                LocalDateTime counted = a.updated;
                if (a.source != null && level != a.level)
                    m.occupancy.apply(a, level, a.source, a.id + " with the changed venue file");
                a.updated = counted;
            }
            m.changed();
        }
    }

    /** @return the area a unit starts in when the one it was in is gone: the one in the venue file, or a public one */
    public Area postOf(String unitId) {
        try (var lockHeld = m.read()) {
            String[] row = VenueChange.row(m.venue().units, unitId);
            Area a = row == null ? null : m.findArea(row[2]);
            for (Area b : m.areaTree().inOrder()) if (a == null && !b.restricted) a = b;
            return a != null ? a : m.areaTree().inOrder().getFirst();
        }
    }

    /**
     * Last step of loading: whoever has an order in a running evacuation finds it on the phone, also if it is not among the last
     * messages. What units were told before about ways and meeting points is worked out again, so that they hear of the next change.
     */
    public void orders() {
        try (var lockHeld = m.write()) {
            toldSoFar();
            for (Unit u : m.unitTree().inOrder()) evacuation.toldSoFar(u);
        }
    }

    /** Messages to the units' phones are kept for so many hours. */
    public static final int INBOX_HOURS = 24;

    /**
     * Puts back a message on a unit's phone; the oldest first. The list was only in memory, so whatever a phone had not fetched, or
     * nobody had read, was gone with every restart: that a scout may go on into a place, a call for backup, a word from the control
     * room.
     */
    public void message(String unitId, int number, UnitMessage x) {
        try (var lockHeld = m.write()) {
            Unit u = m.findUnit(unitId);
            if (u != null) u.received(x, number);
        }
    }

    /** Puts back a proposed evacuation loaded from the database, as {@link #rows} gave it. */
    public void proposal(String saved, LocalDateTime at) {
        try (var lockHeld = m.write()) {
            m.rules.proposals.restore(saved, at);
        }
    }

    /**
     * Restores the officer check-in and an evacuation in progress after loading from the database.
     * The evacuation flags of the areas are re-applied from the zone and the plan is worked out again.
     */
    public void officer(String officerName, LocalDateTime checkIn, String zone, String by, LocalDateTime started) {
        try (var lockHeld = m.write()) {
            supervision.restore(officerName, checkIn);
            evacuation.reset();
            if (zone != null) evacuation.restore(zone, by, started);
            m.changed();
        }
    }

    /** After a restart: what units and the control room were told before, as far as it can be worked out. */
    private void toldSoFar() {
        m.rules.lost.toldSoFar(); // first: it says where the units of found persons go
        for (Incident i : m.incidents.inOrder()) m.dispatch.toldSoFar(i);
        m.rules.holds.toldSoFar();
    }
}
