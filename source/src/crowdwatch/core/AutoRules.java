package crowdwatch.core;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import crowdwatch.util.WallTime;

/**
 * The further automatic rules of {@link CrowdMonitor}, kept in their own class so each rule is
 * easy to find. Every method is called by the monitor while it holds its lock.
 * <ol>
 * <li><b>Sensor health</b>: an area whose sensor has been silent for the venue's {@code stale:} time is
 *     marked stale; a count that jumps by more than {@code jump:} percent of capacity within a minute is
 *     marked suspect. Both raise a SENSOR alert and (with automation on) ask the nearest free unit to count.</li>
 * <li><b>Follow-through</b>: a unit that acknowledged but has not arrived after {@code onscene:} minutes is
 *     reminded, then the incident is escalated and a backup unit is sent; an automatic crowd incident is
 *     closed once its area has stayed below HIGH for {@code autoclose:} minutes; an incident that has
 *     waited {@code maxwait:} minutes for a qualified unit gets the nearest free unit as a stand-in.</li>
 * <li><b>Crowd flow</b>: when an area turns HIGH, units in the areas that lead into it are told to hold
 *     people back; free units are sent ahead of time to areas expected to reach CRITICAL soon; every
 *     sector keeps at least one free unit.</li>
 * <li><b>Scheduled events</b>: before a peak from the venue's {@code event:} lines, the zone's thresholds are
 *     lowered and units are positioned.</li>
 * <li><b>Evacuation proposal</b>: an area that stays CRITICAL and keeps rising, or a fire alarm, makes the
 *     system <i>propose</i> an evacuation; only an officer can start it.</li>
 * <li><b>Lost persons</b>: a lookout goes to every unit, the search area widens with time, the case is
 *     escalated at 15 and 30 minutes, and a found person is brought to the meeting point.</li>
 * <li><b>Shifts</b>: units go off and on duty with their working hours, and a handover report is written
 *     at every shift change.</li>
 * <li><b>Public signs</b>: messages for screens and the PA are drafted and sent only after an officer approves.</li>
 * </ol>
 * Rules that send or move units only act while automatic dispatch is ON; sensor health, shifts and
 * handover reports always run. Sensor health, follow-through and holding the flow are here; reinforcement, sending
 * ahead and sector cover are in {@link Staffing}, scheduled events in {@link ScheduledEvents}, evacuation proposals
 * and alarms in {@link Proposals}, lost persons in {@link LostPersons}, shifts in {@link Shifts}, the handover report
 * in {@link HandoverReport} and public signs in {@link PublicSigns}, and this class passes the monitor's calls on to
 * them.
 */
public final class AutoRules {
    /** A message for public screens or the PA, drafted by the system or written by an officer. */
    public static final class Announcement {
        public final int id;
        public final LocalDateTime time;
        // what it is about: an area, a zone or an incident
        public final String ref;
        // changed only when a person's data is erased from it
        public String text;
        // PROPOSED, SENT, REJECTED or EXPIRED
        public String status = "PROPOSED";
        public String decidedBy;
        public LocalDateTime decided;

        Announcement(int id, LocalDateTime time, String ref, String text) {
            this.id = id;
            this.time = time;
            this.ref = ref;
            this.text = text;
        }
    }

    /** A drafted announcement that nobody decides on expires after this many minutes. */
    public static final int ANNOUNCEMENT_MINUTES = 15;
    /** A unit sent ahead of time is free for other staging after this many minutes. */
    public static final int STAGE_MINUTES = 30;
    /** A sector gets a covering unit at most this often. */
    public static final int COVER_COOLDOWN_MINUTES = 10;
    /** Two counts closer together than this many seconds can make a suspect jump. */
    public static final int JUMP_SECONDS = 60;
    /** Minutes after which a lost-person case is escalated, and after which authorities are suggested. */
    public static final int LOST_ESCALATE_MINUTES = 15, LOST_AUTHORITIES_MINUTES = 30;
    /** Announcements kept in memory. */
    public static final int MAX_ANNOUNCEMENTS = 100;

    private final CrowdMonitor m;
    final PublicSigns signs;
    final Staffing staffing;
    final LostPersons lost;
    final HandoverReport handover;
    private final Shifts shifts;
    final Proposals proposals;
    final ScheduledEvents events;

    AutoRules(CrowdMonitor m) {
        this.m = m;
        signs = new PublicSigns(m);
        staffing = new Staffing(m);
        lost = new LostPersons(m, signs);
        handover = new HandoverReport(m, this);
        shifts = new Shifts(m, handover);
        proposals = new Proposals(m);
        events = new ScheduledEvents(m, staffing);
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        signs.reset();
        proposals.reset();
        staffing.reset();
        events.reset();
        shifts.reset();
        handover.reset();
    }

    private VenueProfile v() {
        return m.venue();
    }

    private LocalDateTime now() {
        return m.now();
    }

    private boolean auto() {
        return m.automation();
    }

    // ================================================================ 1. sensor health

    /** Called after every count: notes fresh sensor data, and checks for an impossible jump. */
    void onReading(Area a, int before, LocalDateTime previous, int count, Source source) {
        boolean sensor = source == Source.SENSOR || source == Source.SIMULATION || source == Source.IMPORT;
        if (!sensor) {
            // a count by a person is trusted: it settles a suspect reading
            if (a.suspect != null) {
                a.suspect = null;
                m.alert(AlertKind.SENSOR, a.id, a.id + " count confirmed by " + source + ": " + count + " people");
            }
            return;
        }
        a.lastSensor = now();
        if (a.staleSince != null) {
            a.staleSince = null;
            m.alert(AlertKind.SENSOR, a.id, "Sensor data from " + a.id + " is coming in again");
        }
        if (previous == null || a.capacity <= 0) return;
        long secs = WallTime.between(previous, now()).getSeconds();
        int change = Math.abs(count - before);
        if (secs <= JUMP_SECONDS && change * 100 > v().jumpPercent * a.capacity && a.suspect == null) {
            a.suspect = "count jumped from " + before + " to " + count + " in " + secs + " s";
            String asked =
                    askToCount(a, "the sensor count jumped from " + before + " to " + count + " in " + secs + " s");
            m.alert(AlertKind.SENSOR, a.id, a.id + " sensor count looks wrong: " + a.suspect + "." + asked);
        }
    }

    /** Asks the nearest free unit to count an area by eye (automation only). @return text for the alert */
    private String askToCount(Area a, String why) {
        if (!auto()) return " Send staff to count.";
        if (m.leaving(a)) return " Nobody is sent there to count now: check the cameras.";
        Unit u = m.bestUnit(a, null, null, null);
        if (u == null) return " No free unit to count it: check the cameras.";
        m.notifyUnit(
                u,
                MessageKind.CHECK,
                null,
                "COUNT CHECK at " + a.id + " (" + a.name + "): " + why
                        + ". Count the people there and send the number to the control room.");
        u.history.addLast(new HistoryEntry(now(), "Asked to count " + a.id));
        m.onTheWay.sent(u, a);
        return " " + u.id + " asked to count.";
    }

    /** Marks areas whose sensors went silent. */
    private void checkSensors(LocalDateTime t, StringBuilder done) {
        for (Area a : m.areaTree().inOrder()) {
            if (a.lastSensor == null || a.staleSince != null) continue;
            long min = WallTime.between(a.lastSensor, t).toMinutes();
            if (min < v().staleMinutes) continue;
            a.staleSince = t;
            String asked = askToCount(a, "no sensor data for " + min + " min");
            m.alert(
                    AlertKind.SENSOR,
                    a.id,
                    "No sensor data from " + a.id + " for " + min + " min: the count (" + a.occupancy
                            + ") may be out of date." + asked);
            done.append("STALE ").append(a.id).append(' ');
        }
    }

    // ================================================================ 2. follow-through

    /** Unit acknowledged but did not arrive; automatic crowd incidents that can close; long waits. */
    private void followThrough(LocalDateTime t, StringBuilder done) {
        chaseArrivals(t, done);
        closeCalmedIncidents(t, done);
        handleLongWaits(t, done);
    }

    /** Units that acknowledged but are not on scene: a reminder first, then backup and a higher priority. */
    private void chaseArrivals(LocalDateTime t, StringBuilder done) {
        long arrive = v().onSceneMinutes * 60L;
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.ASSIGNED || i.acknowledged == null) continue;
            Unit u = m.findUnit(i.unitId);
            if (u == null) continue;
            long since = WallTime.between(i.acknowledged, t).getSeconds();
            if (i.toldToStop) askToDecide(i, u, since, done);
            else if (i.followUps >= 2 || since < arrive * (i.followUps + 1)) continue;
            else if (i.followUps == 0) remindNotArrived(i, u, t, done);
            else sendBackup(i, u, t, done);
        }
    }

    /** A unit waits before a dangerous area: the control room is reminded, not the unit; it is not to go in by itself. */
    private void askToDecide(Incident i, Unit u, long since, StringBuilder done) {
        long every = v().ackMinutes * 60L;
        String held = m.stopped(i);
        if (!m.undecided(i) || i.followUps >= 5 || since < every * (i.followUps + 1)) return;
        i.followUps++;
        m.alert(
                AlertKind.EVACUATION,
                i.toString(),
                u.id + " has been waiting before " + i.area.id + " for " + since / 60 + " min (" + i + " " + i.category.label
                        + "): " + held + ". Decide whether somebody goes in");
        done.append("DECIDE ").append(i).append(' ');
    }

    /** First follow-up: reminds the unit that it is not on scene yet. */
    private void remindNotArrived(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        i.followUps = 1;
        m.notifyUnit(
                u,
                MessageKind.REMINDER,
                i,
                "Not on scene yet for " + i + " at " + i.area.id
                        + ": tell the control room where you are, or press On scene when you arrive.");
        i.history.addLast(new HistoryEntry(
                t, u.id + " not on scene " + v().onSceneMinutes + " min after acknowledging: reminder sent"));
        m.alert(
                AlertKind.FOLLOW_UP,
                i.toString(),
                u.id + " acknowledged " + i + " but is not on scene after " + v().onSceneMinutes
                        + " min - reminder sent");
        done.append("NOT_ARRIVED ").append(i).append(' ');
    }

    /** Second follow-up: raises the priority and sends the best free unit as backup. */
    private void sendBackup(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        i.followUps = 2;
        if (i.priority != Priority.CRITICAL)
            m.raise(i, Priority.values()[i.priority.ordinal() - 1], u.id + " still not on scene");
        Unit b = m.backup(i, u, "has not arrived");
        String extra = b != null ? "; " + b.id + " sent as backup" : "; no unit free for backup";
        i.history.addLast(new HistoryEntry(t, u.id + " still not on scene: escalated" + extra));
        m.alert(
                AlertKind.FOLLOW_UP,
                i.toString(),
                u.id + " still not on scene at " + i + " after " + 2 * v().onSceneMinutes + " min: escalated" + extra);
        done.append("BACKUP ").append(i).append(' ');
    }

    /** Closes automatic crowd incidents whose area has stayed below HIGH long enough. */
    private void closeCalmedIncidents(LocalDateTime t, StringBuilder done) {
        for (Area a : m.areaTree().inOrder()) {
            if (a.autoIncident == 0 || a.belowHighSince == null) continue;
            Incident i = m.findIncident(a.autoIncident);
            if (i == null || !i.open() || !i.automatic) continue;
            long min = WallTime.between(a.belowHighSince, t).toMinutes();
            if (min < v().autoCloseMinutes) continue;
            m.resolve(
                    i.id,
                    "Closed automatically: " + a.id + " below HIGH for " + min + " min"
                            + (i.reviewedBy == null ? " (no officer review)" : ""));
            a.autoIncident = 0;
            m.alert(
                    AlertKind.CLEARED,
                    i.toString(),
                    i + " closed automatically: " + a.id + " has been below HIGH for " + min + " min");
            done.append("AUTOCLOSED ").append(i).append(' ');
        }
    }

    /** Incidents that waited too long for a qualified unit: a stand-in, or a higher priority. */
    private void handleLongWaits(LocalDateTime t, StringBuilder done) {
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.WAITING || i.waitHandled) continue;
            if (WallTime.between(i.reported, t).toMinutes() < v().maxWaitMinutes) continue;
            if (Dispatch.heldBack(i) != null) continue; // it waits because nobody is sent there
            i.waitHandled = true;
            Unit u = m.unitFor(i, null, null);
            if (u != null && i.category.skill != null && !i.category.skill.isBlank()) {
                m.queue(i.priority).remove(i);
                m.assign(i, u);
                i.history.addLast(new HistoryEntry(
                        t,
                        "Waited " + v().maxWaitMinutes + " min with no unit with '" + i.category.skill + "' free: "
                                + u.id + " sent as a stand-in"));
                m.alert(
                        AlertKind.NO_UNIT,
                        i.toString(),
                        i + " waited " + v().maxWaitMinutes + " min: " + u.id + " sent as a stand-in (no '"
                                + i.category.skill + "' unit free)");
                done.append("STANDIN ").append(i).append(' ');
            } else {
                if (i.priority != Priority.CRITICAL)
                    m.raise(i, Priority.values()[i.priority.ordinal() - 1], "waited " + v().maxWaitMinutes + " min");
                m.alert(
                        AlertKind.NO_UNIT,
                        i.toString(),
                        i + " has waited " + v().maxWaitMinutes
                                + " min and no unit at all is free: call units back on duty");
                done.append("LONGWAIT ").append(i).append(' ');
            }
        }
    }

    // ================================================================ 3. crowd flow

    /** Called when an area's level changes: holds or releases the flow into it, drafts a sign. @return text for the result */
    String onLevel(Area a, CrowdLevel before, CrowdLevel level) {
        if (v() == null) return "";
        String flow = flow(a, before, level);
        return level.compareTo(before) > 0 ? flow + staffing.reinforce(a) : flow;
    }

    /**
     * Holds or releases the flow into an area when it crosses HIGH, and drafts a sign. In an evacuation, and next to an alarm,
     * nobody is held back or asked to wait: people are leaving.
     */
    private String flow(Area a, CrowdLevel before, CrowdLevel level) {
        boolean high = level.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0,
                wasHigh = before.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0;
        if (high && !wasHigh && !a.flowHeld && auto() && v().holdFlow && !a.restricted && !peopleLeave(a)) {
            LinkedList<String> told = new LinkedList<>();
            for (Unit u : unitsNextTo(a)) {
                m.notifyUnit(
                        u,
                        MessageKind.HOLD,
                        null,
                        "HOLD FLOW into " + a.id + " (" + a.name + ", " + a.percent() + "% " + level
                                + "): slow people going from " + u.area.id + " towards " + a.id
                                + " - queue them or offer another way. You will be told when it is normal again.",
                        a.id);
                told.addLast(u.id);
            }
            a.flowHeld = true;
            if (!told.isEmpty())
                m.alert(
                        AlertKind.FLOW,
                        a.id,
                        "Flow into " + a.id + " held: " + join(told) + " told to slow people coming in");
            if (v().signs)
                signs.draft(
                        a.id,
                        a.name + " is very busy. Please wait here or follow staff directions" + alternative(a) + ".");
            return told.isEmpty() ? "" : " FLOW: " + told.size() + " unit(s) told to hold people back.";
        }
        if (!high && a.flowHeld) {
            a.flowHeld = false;
            for (Unit u : unitsNextTo(a))
                m.notifyUnit(
                        u,
                        MessageKind.HOLD,
                        null,
                        "FLOW NORMAL into " + a.id + ": it is back to " + level + ". Let people through as usual.",
                        a.id);
            m.alert(AlertKind.FLOW, a.id, "Flow into " + a.id + " back to normal (" + level + ")");
            signs.expireAbout(a.id);
        }
        return "";
    }

    /**
     * @return ", or use X" for another access point (gate, entrance or checkpoint) of the same type in the
     *         same sector that is LOW: a real alternative, such as another gate; "" for halls, stands and
     *         other areas, where a neighbour of the same type is not something people can switch to
     */
    private String alternative(Area a) {
        if (!a.type.equals("GATE") && !a.type.equals("ENTRANCE") && !a.type.equals("CHECKPOINT")) return "";
        for (Area b : m.areaTree().inOrder())
            if (b != a
                    && !b.restricted
                    && !b.evacuating
                    && b.danger == null
                    && b.type.equals(a.type)
                    && b.sector.equals(a.sector)
                    && b.level == CrowdLevel.LOW
                    && m.distancesFrom(a.id).distanceTo(b.id) <= 10) return ", or use " + b.name;
        return "";
    }

    // true if people may come into this area because they leave a danger or a zone: they are not held back
    private boolean peopleLeave(Area a) {
        if (m.leaving(a)) return true;
        Graph g = m.map();
        for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) if (m.findArea(g.name(e.to)).keepOut) return true;
        return false;
    }

    /** An evacuation or an alarm started: where people leave, nobody is held back or asked to wait any more. */
    void letPeopleLeave() {
        for (Area a : m.areaTree().inOrder()) {
            if (!peopleLeave(a)) continue;
            if (!m.evacuates(a.id)) signs.expireAbout(a.id); // "... is very busy. Please wait here"
            if (!a.flowHeld) continue;
            a.flowHeld = false;
            for (Unit u : unitsNextTo(a))
                m.notifyUnit(
                        u,
                        MessageKind.HOLD,
                        null,
                        "HOLD FLOW into " + a.id + " is OVER: hold nobody back, let people through to leave.",
                        a.id);
            m.alert(AlertKind.FLOW, a.id, "Flow into " + a.id + " is not held any more: people have to leave");
        }
    }

    /** @return units on duty standing in areas with a walking link to {@code a} */
    private LinkedList<Unit> unitsNextTo(Area a) {
        LinkedList<Unit> out = new LinkedList<>();
        Graph g = m.map();
        for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) {
            String n = g.name(e.to);
            for (Unit u : m.unitTree().inOrder())
                if (u.area.id.equals(n) && (u.status == UnitStatus.AVAILABLE || u.status == UnitStatus.BUSY))
                    out.addLast(u);
        }
        return out;
    }

    // ================================================================ 4 and 5. scheduled events, evacuation proposals

    /** See {@link ScheduledEvents#active}. */
    LinkedList<String> activeEvents() {
        return events.active();
    }

    /** See {@link Proposals#alarm}. */
    Result alarm(String areaId, String what) {
        return proposals.alarm(areaId, what);
    }

    /** See {@link Proposals#decide}. */
    Result decideProposal(boolean start, String by, String zone) {
        return proposals.decide(start, by, zone);
    }

    /** An evacuation started or grew: its proposal is settled, people are let through, and a public message is drafted. */
    void onEvacuation(String zone) {
        proposals.settle();
        letPeopleLeave();
        lost.lookAgain();
        if (v().signs) signs.draft(zone, leave(zone));
    }

    private String leave(String zone) {
        return "Attention please. For your safety, please leave " + zone + " calmly by the nearest exit (" + m.exits() + ")."
                + m.keepAway() + " Follow staff directions. Do not use lifts.";
    }

    /** The plan was worked out again: if people have to use other exits or keep away from more places, they are told again. */
    void onNewPlan(LinkedList<Evacuation.Zone> zones) {
        if (v().signs) for (Evacuation.Zone z : zones) signs.draftAgain(z.name(), leave(z.name()));
    }

    /** See {@link LostPersons#onReported}. */
    String onReported(Incident i) {
        return lost.onReported(i);
    }

    /** See {@link LostPersons#searchAreas}. */
    LinkedList<String> searchAreas(Incident i) {
        return lost.searchAreas(i);
    }

    /** See {@link LostPersons#found}. */
    Result found(int id, String areaId, String by) {
        return lost.found(id, areaId, by);
    }

    /** See {@link LostPersons#foundPerson}. */
    Result foundPerson(String areaId, String details, String contact, String by) {
        return lost.foundPerson(areaId, details, contact, by);
    }

    /** @return open lost-person cases, oldest first */
    Incident[] lostCases() {
        return lost.cases();
    }

    /**
     * @return true if a description mentions a child or a vulnerable adult: words such as child, boy,
     *         girl, baby, elderly, dementia or wheelchair, or an age of 12 or under or 75 or over
     */
    public static boolean vulnerable(String text) {
        return LostPersons.vulnerable(text);
    }

    /** @return true if a time is inside "HH:MM-HH:MM" (a shift may run past midnight) */
    static boolean inShift(String shift, LocalTime t) {
        return Shifts.inShift(shift, t);
    }

    /** @return the handover report for now */
    String handoverReport() {
        return handover.text();
    }

    /** @return handover reports written at shift changes, newest first */
    LinkedList<String[]> handovers() {
        return handover.all();
    }

    /** See {@link PublicSigns#decide}. */
    Result decideAnnouncement(int id, boolean approve, String by) {
        return signs.decide(id, approve, by);
    }

    /** See {@link PublicSigns#announce}. */
    Result announce(String text, String by) {
        return signs.announce(text, by);
    }

    /** @return drafts waiting for a decision, oldest first */
    Announcement[] pending() {
        return signs.pending();
    }

    /** @return all announcements in memory, newest first */
    LinkedList<Announcement> announcements() {
        return signs.all();
    }

    // ================================================================ the 15-second check

    /** Runs every rule that depends on time. Called by {@link CrowdMonitor#tick}. */
    void tick(LocalDateTime t, StringBuilder done) {
        if (v() == null) return;
        m.checks.run("sensors", () -> checkSensors(t, done));
        m.checks.run("working hours", () -> shifts.tick(t, done));
        m.checks.run("public messages", () -> signs.expire(t));
        if (auto()) {
            m.checks.run("tasks under way", () -> followThrough(t, done));
            m.checks.run("lost persons", () -> lost.tick(t, done));
        }
        // a peak that is over ends in any case, but none starts while automatic dispatch is off
        m.checks.run("scheduled peaks", () -> events.tick(t, auto(), done));
        if (auto()) {
            m.checks.run("reinforcement and cover", () -> staffing.tick(t, done));
            m.checks.run("evacuation proposals", () -> proposals.tick(t, done));
        }
    }

    /** @return the items separated by commas, or "none" for an empty list */
    static String join(LinkedList<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) sb.append(sb.length() == 0 ? "" : ", ").append(s);
        return sb.length() == 0 ? "none" : sb.toString();
    }

    /** @return today's date (for tests) */
    static LocalDate today(LocalDateTime t) {
        return t.toLocalDate();
    }
}
