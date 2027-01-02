package crowdwatch.core;

import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.ds.MergeSort;
import crowdwatch.ds.Queue;
import crowdwatch.model.Area;
import crowdwatch.model.Category;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;

/**
 * An incident's life from report to close: its number, the nearest suitable unit or a place in its priority
 * queue, the task sent to the unit, arrival, escalation, hand-over and closing, and the waiting queues served
 * CRITICAL first. The monitor holds its lock around every call and tells its listeners afterwards.
 * <p>
 * <b>Nobody is sent into danger by the program alone</b> ({@link #heldBack}): in a zone that is being evacuated only somebody
 * in danger there gets a unit, by a way around the fire, and into the burning area itself nobody is sent at all. Whoever
 * cannot leave without help counts as in danger ({@link #cannotLeaveAlone}). What is held back waits in its queue, the
 * control room is told, and a person can still send a unit ({@link #reassign}).
 */
final class Dispatch {
    private final CrowdMonitor m;
    // waiting incidents, one queue per priority, indexed by Priority.ordinal()
    private final Queue<Incident>[] queues = newQueues();
    // number given to the next reported incident
    private int nextIncidentId = 1001;

    Dispatch(CrowdMonitor m) {
        this.m = m;
    }

    /** Creates one empty queue for each priority level. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Queue<Incident>[] newQueues() {
        Queue<Incident>[] q = (Queue<Incident>[]) new Queue[Priority.values().length];
        for (int i = 0; i < q.length; i++) q[i] = new Queue<>();
        return q;
    }

    /** Empties the queues and starts numbering at 1001 again (a new venue). */
    void reset() {
        for (Queue<Incident> q : queues) q.clear();
        nextIncidentId = 1001;
    }

    int nextIncidentId() {
        return nextIncidentId;
    }

    void setNextIncidentId(int id) {
        nextIncidentId = id;
    }

    Queue<Incident> queue(Priority p) {
        return queues[p.ordinal()];
    }

    /** @return the total number of incidents waiting in all queues */
    int waitingCount() {
        int n = 0;
        for (Queue<Incident> q : queues) n += q.size();
        return n;
    }

    /**
     * Why the program sends nobody to an incident by itself, or null if it does. Where the danger is certain, because a
     * person has said so or evacuates because of it, is no place to send anybody; in the rest of the zone, and where there is
     * only an alarm so far, only somebody in danger (CRITICAL) is worth it.
     */
    static String heldBack(Incident i) {
        boolean certain = i.place().keepOut && (i.place().evacuating || i.place().confirmed);
        return certain || i.priority != Priority.CRITICAL ? unsafe(i.place()) : null;
    }

    /** @return why nobody is sent to an area, in words, or null if it is neither evacuated nor dangerous */
    static String unsafe(Area a) {
        String danger = a.keepOut ? " (" + a.danger + ")" : "";
        return a.evacuating ? a.id + " is being evacuated" + danger : a.keepOut ? a.id + " is not safe" + danger : null;
    }

    // skills that are needed for a person, not for a thing or a crowd
    private static final String[] FOR_PERSONS = {"wheelchair", "mobility", "first-aid", "medical", "lost-person"};

    /** @return true if this is about somebody who may not get out of a zone alone: hurt, in a wheelchair, a lost child */
    static boolean cannotLeaveAlone(Category c) {
        for (String s : FOR_PERSONS) if (s.equalsIgnoreCase(c.skill)) return true;
        return false;
    }

    /**
     * The unit to send to an incident, or null if none is suitable or nobody is sent there ({@link #heldBack}). Somebody in
     * danger in a burning area can still get a unit that stands there already. Whoever called for help themselves is not sent
     * ({@link Unit#free}).
     *
     * @param skill   the skill it needs, or null for any unit
     * @param exclude a unit that is not chosen, or null
     */
    Unit unitFor(Incident i, String skill, Unit exclude) {
        return unitFor(i, skill, exclude, false);
    }

    // hears: only one that hears its phone
    private Unit unitFor(Incident i, String skill, Unit exclude, boolean hears) {
        boolean critical = i.priority == Priority.CRITICAL;
        if (heldBack(i) == null) return bestUnit(i.place(), skill, i.language, exclude, critical, hears);
        if (critical)
            for (Unit u : m.unitTree().inOrder())
                if (u != exclude
                        && u.free()
                        && u.area == i.place()
                        && u.has(skill)
                        && !(hears && m.phones.silent(u))) return u;
        return null;
    }

    /**
     * The nearest available unit with the skill, preferring one that speaks the language when two are equally
     * close, and one that hears its phone to one that is only a little nearer ({@link Phones#delay}); never
     * {@code exclude}, and no unit that guides people out of a zone.
     *
     * @return the unit, or null if none is suitable
     */
    Unit bestUnit(Area area, String skill, String language, Unit exclude) {
        return bestUnit(area, skill, language, exclude, false, false);
    }

    // urgent: also a unit that guides people out of a zone; hears: only one that hears its phone
    private Unit bestUnit(
            Area area, String skill, String language, Unit exclude, boolean urgent, boolean hears) {
        Graph.Paths p = m.distancesFrom(area.id);
        Unit best = null;
        long bestScore = Long.MAX_VALUE;
        for (Unit u : m.unitTree().inOrder()) {
            if (u == exclude || !u.free() || !u.has(skill)) continue;
            if (u.area.evacuating && !urgent || hears && m.phones.silent(u)) continue;
            int d = m.onTheWay.minutes(u, p);
            if (d >= Graph.INF) continue;
            // the language penalty (5) is half a minute, so a nearer unit always wins
            long score = (d + m.phones.delay(u)) * 10L + (language != null && !u.has(language) ? 5 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = u;
            }
        }
        return best;
    }

    /** See {@link CrowdMonitor#choices}. */
    LinkedList<CrowdMonitor.Choice> choices(Incident i) {
        Graph.Paths p = m.distancesFrom(i.place().id);
        LinkedList<CrowdMonitor.Choice> free = new LinkedList<>();
        for (Unit u : m.unitTree().inOrder()) {
            if (!u.free() || !u.has(i.category.skill)) continue;
            int d = m.onTheWay.minutes(u, p);
            free.addLast(new CrowdMonitor.Choice(u, d >= Graph.INF ? -1 : d));
        }
        CrowdMonitor.Choice[] near = free.toArray(new CrowdMonitor.Choice[0]);
        MergeSort.sort(
                near, (x, y) -> Integer.compare(x.minutes() & Integer.MAX_VALUE, y.minutes() & Integer.MAX_VALUE));
        free.clear();
        for (CrowdMonitor.Choice c : near) free.addLast(c);
        return free;
    }

    /** Creates an incident, gives it the next number and stores it in the incident tree. */
    Incident create(Category c, Area a, String details, String contact, String lang) {
        Incident i = new Incident(
                nextIncidentId++,
                c,
                c.priority,
                a,
                details == null ? "" : details.trim(),
                contact == null ? "" : contact.trim(),
                lang,
                m.now());
        i.history.addLast(new HistoryEntry(m.now(), c.label + " reported at " + a.id + " (" + c.priority + ")"));
        if (nowInDanger(i)) {
            i.priority = Priority.CRITICAL;
            i.history.addLast(new HistoryEntry(m.now(), "CRITICAL: " + whyInDanger(a)));
        }
        m.incidentTree().insert(i.id, i);
        return i;
    }

    private static boolean nowInDanger(Incident i) {
        return i.priority != Priority.CRITICAL && (i.place().evacuating || i.place().keepOut) && cannotLeaveAlone(i.category);
    }

    private static String whyInDanger(Area a) {
        return (a.evacuating ? a.id + " is being evacuated" : a.id + " is not safe (" + a.danger + ")")
                + " and this person may not get out alone";
    }

    /**
     * Sends a new incident to the best unit, or puts it in its priority queue if none is suitable.
     *
     * @return the end of the result sentence: " and assigned to U at AREA." or ". No suitable unit is free, ..."
     */
    String dispatchNew(Incident i) {
        Unit u = unitFor(i, i.category.skill, null);
        if (u != null) {
            String call = assign(i, u, true);
            return " and assigned to " + u.id + " at " + u.area.id + "." + sentence(call);
        }
        queue(i.priority).enqueue(i);
        String held = heldBack(i);
        if (held != null) {
            tellNobodyIsSent(i, held);
            return ". NOBODY IS SENT: " + held + ". " + instead(i) + ".";
        }
        i.history.addLast(new HistoryEntry(m.now(), "No suitable unit free: queued at " + i.priority));
        m.alert(
                AlertKind.NO_UNIT,
                i.toString(),
                i + " " + i.category.label + " at " + i.place().id + " waiting (" + i.priority + " queue, position "
                        + queue(i.priority).size() + ")");
        return ". No suitable unit is free, so it waits in the " + i.priority + " queue (position "
                + queue(i.priority).size() + ").";
    }

    /**
     * @return what the control room does about an incident to which the program sends nobody ({@link #heldBack}): for somebody
     *     in danger it calls the emergency services now, everything else can wait
     */
    static String instead(Incident i) {
        if (i.priority != Priority.CRITICAL) return "It waits; if somebody must go, choose the unit yourself";
        return "TELL THE EMERGENCY SERVICES" + (cannotLeaveAlone(i.category) ? ": this person may not get out alone" : "")
                + ". If one of your units must go, choose it yourself";
    }

    private void tellNobodyIsSent(Incident i, String held) {
        i.toldNobody = true;
        i.history.addLast(new HistoryEntry(m.now(), "Nobody is sent: " + held));
        m.alert(
                held(i),
                i.toString(),
                i + " " + i.category.label + " at " + i.place().id + ": NOBODY IS SENT, " + held + ". " + instead(i));
    }

    /**
     * @return why nobody is sent to somebody in danger who waits for help, and what the control room has to do; or null if a
     *     unit is on its way or will be sent as soon as one is free
     */
    String nobodySent(Incident i) {
        boolean waits = i.status == IncidentStatus.WAITING && i.priority == Priority.CRITICAL && !Proposals.checksAlarm(i);
        String held = waits ? heldBack(i) : null;
        return held == null ? null : held + ". " + instead(i);
    }

    /**
     * Tells the control room, once, of everybody in danger to whom nobody is sent any more. Somebody may have been waiting for
     * a free unit when the fire broke out, and the list would go on saying that they wait for one.
     */
    void tellNobodySent() {
        for (Incident i : m.incidentTree().inOrder()) {
            boolean nobody = nobodySent(i) != null;
            if (nobody && !i.toldNobody) tellNobodyIsSent(i, heldBack(i));
            i.toldNobody = nobody;
        }
    }

    // a person has to decide about it: in an evacuation, and for somebody in danger, the consoles sound for that
    private static AlertKind held(Incident i) {
        return i.place().evacuating || i.priority == Priority.CRITICAL ? AlertKind.EVACUATION : AlertKind.NO_UNIT;
    }

    private static String sentence(String s) {
        return s.isEmpty() ? "" : " " + s + ".";
    }

    /**
     * Links an incident and a unit: the incident becomes ASSIGNED and the unit BUSY.
     *
     * @param tell whether the control room is told by an alert if the unit does not hear its phone
     * @return what the control room has to do then ({@link Phones#call}), or ""
     */
    String assign(Incident i, Unit u, boolean tell) {
        u.stagedFor = null;
        m.onTheWay.divert(u, i.place());
        if (u.reinforcing != null && !u.reinforcing.equals(i.place().id)) {
            u.reinforcing = null;
            u.home = null;
        } // it leaves for another task
        i.status = IncidentStatus.ASSIGNED;
        i.unitId = u.id;
        u.status = UnitStatus.BUSY;
        i.history.addLast(new HistoryEntry(m.now(), "Assigned to " + u.id));
        u.history.addLast(new HistoryEntry(m.now(), "Assigned " + i + " " + i.category.label + " at " + i.place().id));
        i.sentAnyway = false;
        tellTask(i, u, "");
        i.history.addLast(new HistoryEntry(
                m.now(), "Task sent to " + u.id + "'s device" + (m.delivery.hasChannels() ? " and radio" : "")));
        String call = m.phones.call(u);
        if (call.isEmpty()) return "";
        // somebody in danger does not wait until the call was answered: one who hears goes as well
        Unit b = i.priority == Priority.CRITICAL ? backup(i, u, "may not have heard it: its phone is silent", true) : null;
        if (b != null) call += "; " + b.id + " sent as backup";
        i.history.addLast(new HistoryEntry(m.now(), call));
        if (tell) m.alert(AlertKind.DELIVERY, i.toString(), i + " " + i.category.label + " at " + i.place().id + ": " + call);
        return call;
    }

    // the whole task, which has to be acknowledged; also if the unit had another order for it before
    private void tellTask(Incident i, Unit u, String first) {
        i.toldToStop = false;
        i.toldToGoOn = !first.isEmpty();
        i.toldWay = way(u.area, i.place());
        toAcknowledge(i);
        m.delivery.tell(u, i.category == m.sos ? MessageKind.SOS : MessageKind.TASK, i, first + taskText(i, u));
    }

    private void toAcknowledge(Incident i) {
        i.notified = m.now();
        i.acknowledged = null;
        i.reminders = i.followUps = 0;
    }

    /**
     * Sends the best other free unit after one that has not arrived or may not know of its task.
     *
     * @param hears whether only a unit that hears its phone is any use
     * @return the unit, or null if there is none
     */
    Unit backup(Incident i, Unit u, String why, boolean hears) {
        Unit b = unitFor(i, i.category.skill, u, hears);
        if (b == null) b = unitFor(i, null, u, hears);
        if (b == null) return null;
        m.delivery.tell(
                b,
                MessageKind.BACKUP,
                i,
                "BACKUP for " + i + " " + i.category.label + " at " + i.place().id + ": " + u.id + " " + why + ". Route: "
                        + way(b.area, i.place()) + ". Tell the control room when you are there.");
        b.history.addLast(new HistoryEntry(m.now(), "Sent as backup for " + i));
        m.onTheWay.sent(b, i.place());
        return b;
    }

    /**
     * The task as it is shown on the unit's device or read out on the radio: incident, priority, place, walking
     * route from where the unit is, and details.
     */
    String taskText(Incident i, Unit u) {
        return (i.category == m.sos ? "SOS " : "TASK ") + i + " " + i.priority + ": " + i.category.label
                + " at " + i.place().id + " (" + i.place().name + "). Route: " + way(u.area, i.place()) + "."
                + warning(i.place())
                + (i.place().danger != null || m.dangers.none() ? "" : " Keep away from " + m.dangers.list() + ".")
                + (i.goal == null ? "" : " " + m.rules.lost.nowFor(i))
                + (i.details.isEmpty() ? "" : " Details: " + i.details + ".")
                + " Acknowledge on your device or by radio.";
    }

    /**
     * @return the way for a unit, in words: around every danger and, if possible, around a zone that is being evacuated; or
     *     that there is none
     */
    String way(Area from, Area to) {
        if (from == to) return THERE;
        CrowdMonitor.Route r = m.route(from.id, to.id, false, true);
        if (!r.found()) r = m.route(from.id, to.id, false, false);
        if (r.found()) return r.path + " (" + r.walk + " min)";
        String danger = m.inTheWay(from, to);
        return danger.isEmpty()
                ? "no public route, ask the control room"
                : NO_WAY + danger + ": ask the control room";
    }

    private static final String NO_WAY = "NO WAY that avoids ";

    /** The way for a unit that is at the place already. */
    static final String THERE = "you are there";

    /** @return what whoever goes to an area must know: " WARNING, ..." or that it is blocked, or "" */
    String warning(Area a) {
        if (a.keepOut) return " WARNING, " + a.danger + " at " + a.id + ": do not put yourself at risk.";
        return a.danger == null ? "" : " " + a.id + " is blocked: " + a.danger + ".";
    }

    /**
     * An evacuation or a danger changed, or a unit is somewhere else now: every open incident is looked at again.
     * <ul>
     * <li>Whoever cannot leave alone is in danger now, whatever the priority was.
     * <li>A unit on the way to where nobody is sent any more is called back, and the incident waits again; if somebody is in
     *     danger there, the unit is told to stop before the area and the control room decides ({@link #decide}). When the danger
     *     is over it is told to go on.
     * <li>A unit whose way led through a place that is dangerous now is told another one.
     * <li>The control room hears of everybody in danger who waits and to whom nobody is sent now ({@link #tellNobodySent}).
     * </ul>
     * Who has arrived stays: the person there sees more than the program. So does whom a person sent in spite of the danger.
     */
    void lookAgain() {
        m.onTheWay.turnBack();
        LinkedList<String> back = new LinkedList<>();
        for (Incident i : m.incidentTree().inOrder()) {
            if (!i.open()) continue;
            if (nowInDanger(i)) raise(i, Priority.CRITICAL, whyInDanger(i.place()));
            Unit u = i.status == IncidentStatus.ASSIGNED ? m.findUnit(i.unitId) : null;
            if (u == null) continue;
            String held = i.sentAnyway ? null : heldBack(i);
            if (held == null) {
                if (i.toldToStop) goOn(i, u, "GO ON: ", u.id + " told to go on");
                else newWay(i, u);
            } else if (u.area == i.place() && i.priority == Priority.CRITICAL) {
                if (i.toldToStop) isInside(i, held);
            } else if (i.priority == Priority.CRITICAL) stopBefore(i, u, held);
            else {
                release(i, held);
                i.unitId = null;
                i.status = IncidentStatus.WAITING;
                queue(i.priority).enqueue(i);
                i.history.addLast(new HistoryEntry(m.now(), u.id + " called back: " + held));
                back.addLast(u.id + " (" + i + ")");
            }
        }
        if (!back.isEmpty())
            m.alert(
                    AlertKind.NO_UNIT,
                    "dispatch",
                    "Called back: " + AutoRules.join(back) + ". What they were sent for waits, because nobody is sent there "
                            + "now; if somebody must go, choose the unit yourself");
        tellNobodySent();
    }

    // It was told to stop before the area and has gone in. Nobody asks any more whether it goes in, and nobody tells it to go on
    private void isInside(Incident i, String held) {
        i.toldToStop = false;
        i.history.addLast(new HistoryEntry(m.now(), i.unitId + " is inside, although it was told to stop"));
        m.alert(
                AlertKind.EVACUATION,
                i.toString(),
                i.unitId + " IS INSIDE " + i.place().id + " for " + i + ", although it was told to stop before it: " + held);
    }

    private void newWay(Incident i, Unit u) {
        if (i.toldWay == null || u.area == i.place()) return;
        String now = way(u.area, i.place()), danger = m.dangers.on(EvacuationPlanner.ids(i.toldWay.replaceFirst("\\].*", "")), false);
        if (now.equals(i.toldWay) || danger.isEmpty() && !i.toldWay.startsWith(NO_WAY)) return;
        i.toldWay = now;
        if (now.startsWith(NO_WAY))
            m.alert(
                    i.priority == Priority.CRITICAL ? AlertKind.EVACUATION : AlertKind.NO_UNIT,
                    i.toString(),
                    u.id + " cannot get to " + i + " (" + i.category.label + ") at " + i.place().id + " any more: "
                            + now.replaceFirst(": ask the control room$", "")
                            + ". Send somebody from another side, or tell the emergency services");
        m.delivery.tell(
                u,
                MessageKind.TASK,
                i,
                "ANOTHER WAY to " + i + " at " + i.place().id + ": " + now + "."
                        + (danger.isEmpty() ? "" : " Keep away from " + danger + "."));
    }

    // somebody is in danger where the program sends nobody: whoever is on the way does not walk in without a decision
    private void stopBefore(Incident i, Unit u, String held) {
        if (i.toldToStop) return;
        i.toldToStop = true;
        i.toldToGoOn = false;
        toAcknowledge(i); // that the task was acknowledged before says nothing about this
        m.delivery.tell(u, MessageKind.TASK, i, order(i, u));
        i.history.addLast(new HistoryEntry(m.now(), u.id + " told to stop before " + i.place().id + ": " + held));
        String call = m.phones.call(u);
        boolean toDecide = undecided(i);
        m.alert(
                toDecide ? AlertKind.EVACUATION : AlertKind.FOLLOW_UP,
                i.toString(),
                u.id + " is on the way to " + i + " (" + i.category.label + ") at " + i.place().id + " and was told to stop before "
                        + "it: " + held + (toDecide ? ". Decide whether somebody goes in" : ". Ask it what it sees")
                        + (call.isEmpty() ? "" : ". " + call));
    }

    /** @return true if a unit waits before a dangerous area for the decision whether it goes in to somebody who needs help */
    boolean undecided(Incident i) {
        return stopped(i) != null && !Proposals.checksAlarm(i);
    }

    /** @return why the unit of an incident was told to stop before its area, or null if it was not or may go on */
    String stopped(Incident i) {
        return i.toldToStop && i.status == IncidentStatus.ASSIGNED ? heldBack(i) : null;
    }

    /** @return in words which units go on into these areas if nothing keeps them out any more, for the question before it; or "" */
    String goOnInto(LinkedList<Area> areas) {
        boolean any = false;
        for (Area a : areas) any |= unsafe(a) != null;
        if (!any) return ""; // nobody waits there
        StringBuilder sb = new StringBuilder();
        for (Incident i : m.openIncidentsByPriority())
            if (stopped(i) != null && areas.contains(i.place()))
                sb.append(sb.length() == 0 ? "" : " ").append(i.unitId + " goes on into " + i.place().id + " at once.");
        return sb.toString();
    }

    /** @return what the unit of an incident has to do now, as it was told last: its task, or to stop before the area */
    String order(Incident i, Unit u) {
        String held = stopped(i);
        return held == null
                ? goesOn(i) + taskText(i, u)
                : "STOP before " + i.place().id + ": " + held + ". Do not put yourself at risk; tell the control room what you see. "
                        + "It decides whether you go in for " + i + ".";
    }

    /** @return "GO ON: " or "GO IN: " if the unit was told so after it had been told to stop, and has not answered; or "" */
    static String goesOn(Incident i) {
        return !i.toldToGoOn || i.acknowledged != null ? "" : i.sentAnyway ? "GO IN: " : "GO ON: ";
    }

    /** After a restart: what the unit of an incident was told before, as far as it can be worked out. */
    void toldSoFar(Incident i) {
        i.toldNobody = nobodySent(i) != null;
        Unit u = i.status == IncidentStatus.ASSIGNED ? m.findUnit(i.unitId) : null;
        if (u == null) return;
        i.toldWay = way(u.area, i.place());
        i.toldToStop = !i.sentAnyway && u.area != i.place() && heldBack(i) != null;
    }

    private String goOn(Incident i, Unit u, String first, String why) {
        tellTask(i, u, first);
        i.history.addLast(new HistoryEntry(m.now(), why));
        return m.phones.call(u);
    }

    /**
     * The control room decides about a unit that was told to stop before a dangerous area ({@link #lookAgain}).
     *
     * @param goIn true if it goes in, false if it is called back; then the incident waits, and nobody is sent by the program
     */
    Result decide(int id, boolean goIn) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        String held = stopped(i);
        Unit u = held == null ? null : m.findUnit(i.unitId);
        if (u == null) return Result.fail("No unit waits before the area of " + i + ".");
        if (goIn) {
            i.sentAnyway = true;
            String call = goOn(i, u, "GO IN: ", "Sent by the control room although " + held);
            return Result.ok(u.id + " goes in for " + i + "." + sentence(call));
        }
        release(i, "Called back by the control room");
        i.unitId = null;
        i.status = IncidentStatus.WAITING;
        queue(i.priority).enqueue(i);
        i.toldNobody = true; // it decided so
        i.history.addLast(new HistoryEntry(m.now(), u.id + " called back by the control room"));
        m.evacuation.tell(u);
        return Result.ok(u.id + " called back. NOBODY IS SENT: " + held + ". " + instead(i) + "." + dispatchWaiting());
    }

    /**
     * Frees the unit of an incident (back to AVAILABLE) and notes why in its history.
     *
     * @return the freed unit, or null if the incident had none
     */
    Unit release(Incident i, String why) {
        return release(i, why, true);
    }

    /** @param tell false if the caller tells the unit itself, because it has more to say */
    Unit release(Incident i, String why, boolean tell) {
        if (i.unitId == null) return null;
        Unit u = m.findUnit(i.unitId);
        if (u != null) {
            u.status = UnitStatus.AVAILABLE;
            if (u.offAfterTask && !Shifts.needed(m, u)) { // the shift ended during the task
                u.offAfterTask = false;
                u.shiftOff = true;
                u.status = UnitStatus.OFF_DUTY;
                u.history.addLast(new HistoryEntry(m.now(), "Shift over: OFF_DUTY after " + i));
            }
            u.history.addLast(new HistoryEntry(m.now(), why + " (" + i + ")"));
            boolean done = why.equals("Resolved");
            if (tell) m.delivery.tell(
                    u,
                    done ? MessageKind.RELEASED : MessageKind.CANCELLED,
                    i,
                    done
                            ? i + " closed. You are free for the next task."
                            : "STAND DOWN from " + i + ": " + why + ". Wait for your next task.");
        }
        return u;
    }

    /**
     * Moves an incident's unit to the incident area, because that is where it now is. Without this, later
     * "nearest unit" decisions would use the unit's old area.
     */
    private void arrive(Incident i) {
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        if (u == null || u.area == i.place()) return;
        u.history.addLast(new HistoryEntry(m.now(), "Arrived at " + i.place().id + " from " + u.area.id + " for " + i));
        u.area = i.place();
        m.rules.lost.isAt(u);
    }

    /**
     * The assigned unit has arrived: only an ASSIGNED incident can go ON_SCENE; the unit is now at its area.
     *
     * @param inside true if the unit says that it is inside although it was told to stop before the area. "On scene" alone could
     *     mean that it has arrived in front of the fire: the control room would believe that somebody is with the person inside
     */
    Result confirmOnScene(int id, boolean inside) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (i.status != IncidentStatus.ASSIGNED)
            return Result.fail(i + " is " + i.status + "; only an ASSIGNED incident can be marked on scene.");
        String held = stopped(i);
        if (held != null && !inside)
            return Result.fail("NOT DONE: " + i.unitId + " was told to stop before " + i.place().id + ". If it is inside, or goes in, press "
                    + "\"Send in\" first.");
        i.status = IncidentStatus.ON_SCENE;
        i.onScene = m.now();
        i.history.addLast(new HistoryEntry(m.now(), i.unitId + " on scene"));
        if (held != null) isInside(i, held);
        if (i.acknowledged == null) i.acknowledged = m.now();
        Unit su = m.findUnit(i.unitId);
        if (su != null) m.phones.contact(su);
        arrive(i);
        return Result.ok(i.unitId + " is on scene at " + i + ".");
    }

    /**
     * Closes an incident: it leaves its queue if it was waiting, its unit is at the incident area and free for the
     * next waiting incident, and for personal-data categories the details and contact are erased.
     */
    Result resolve(int id, String note) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is already resolved.");
        Result tooLong = CrowdMonitor.tooLong("Note", note, CrowdMonitor.MAX_NOTE);
        if (tooLong != null) return tooLong;
        if (i.status == IncidentStatus.WAITING) queue(i.priority).remove(i);
        boolean waitsOutside = stopped(i) != null; // before the fire: it does not count as somebody who is in there
        i.status = IncidentStatus.RESOLVED;
        i.resolved = m.now();
        if (i.category.personalData) m.personal.forgetClosed(i);
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Resolved after " + i.minutesOpen(m.now()) + " min"
                        + (note == null || note.isBlank() ? "" : ": " + note.trim())
                        + (i.category.personalData ? "; personal data erased" : "")));
        if (!waitsOutside) arrive(i);
        Unit free = release(i, "Resolved");
        if (free != null) {
            m.evacuation.tell(free);
            m.rules.flowAgain(); // it may stand in a dangerous place, and it was sent in only for this
        }
        m.sosResponse.closed(i);
        String extra = dispatchWaiting();
        return Result.ok(i + " resolved after " + i.minutesOpen(m.now()) + " min."
                + (i.category.personalData ? " Personal data erased." : "") + extra);
    }

    /**
     * Hands an open incident to a different available unit that has the required skill. If the incident was
     * waiting it leaves its queue; if it had a unit, that unit becomes free.
     */
    Result reassign(int id, String unitId, String reason) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is resolved.");
        Unit nu = m.findUnit(unitId);
        if (nu == null) return Result.fail("No unit " + unitId + ".");
        Result tooLong = CrowdMonitor.tooLong("Reason", reason, CrowdMonitor.MAX_NOTE);
        if (tooLong != null) return tooLong;
        Incident call = nu.call();
        if (call == i) return Result.fail(nu.id + " called for this help itself: choose somebody else.");
        if (call != null)
            return Result.fail(nu.id + " called for help (" + call + ") and gets nothing else to do until that " + SosResponse.kind(call)
                    + " is closed.");
        if (nu.status != UnitStatus.AVAILABLE) return Result.fail("Unit " + nu.id + " is not available.");
        if (!nu.has(i.category.skill))
            return Result.fail("Unit " + nu.id + " lacks the skill '" + i.category.skill + "'.");
        String old = i.unitId, held = heldBack(i);
        if (old == null) queue(i.priority).remove(i);
        else release(i, "Handed over");
        i.onScene = null;
        String silent = assign(i, nu, false);
        i.sentAnyway = held != null && nu.area != i.place();
        if (i.sentAnyway) i.history.addLast(new HistoryEntry(m.now(), "Sent by the control room although " + held));
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Reassigned " + (old == null ? "from queue" : old) + " -> " + nu.id + ": "
                        + (reason == null || reason.isBlank() ? "no reason given" : reason.trim())));
        String extra = dispatchWaiting();
        return Result.ok(i + " reassigned " + (old == null ? "from the queue" : "from " + old) + " to " + nu.id + "."
                + sentence(silent) + extra);
    }

    /** Raises an open incident's priority by one level (LOW -&gt; NORMAL -&gt; HIGH -&gt; CRITICAL). */
    Result escalate(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is resolved.");
        if (i.priority == Priority.CRITICAL) return Result.fail(i + " is already CRITICAL.");
        Priority from = i.priority;
        // enum order is CRITICAL, HIGH, NORMAL, LOW, so one level up is ordinal - 1
        Priority to = Priority.values()[from.ordinal() - 1];
        raise(i, to, null);
        return Result.ok(i + " escalated from " + from + " to " + to + ".");
    }

    /**
     * Raises an incident's priority: a waiting incident moves to the rear of the higher queue, an assigned unit is
     * told, and an ESCALATED alert is raised.
     *
     * @param why reason written to the history, or null
     */
    void raise(Incident i, Priority to, String why) {
        Priority from = i.priority;
        if (i.status == IncidentStatus.WAITING) {
            queue(from).remove(i);
            queue(to).enqueue(i);
        }
        i.priority = to;
        i.history.addLast(
                new HistoryEntry(m.now(), "Escalated " + from + " -> " + to + (why == null ? "" : ": " + why)));
        m.alert(AlertKind.ESCALATED, i.toString(), i + " escalated to " + to + (why == null ? "" : " (" + why + ")"));
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        if (u != null)
            m.delivery.tell(
                    u,
                    MessageKind.TASK,
                    i,
                    "PRIORITY RAISED to " + to + " for " + i + " at " + i.place().id + (why == null ? "" : ": " + why)
                            + ".");
        // as CRITICAL it may get a unit that was not sent before: nobody, or only by a way that does not cross the zone
        if (i.status == IncidentStatus.WAITING && heldBack(i) == null) dispatchWaiting();
    }

    /**
     * Gives waiting incidents to free units, CRITICAL queue first, then HIGH, NORMAL and LOW, first in first out
     * within each queue. After each assignment the scan starts again from CRITICAL, because the unit just used may
     * have been the only one for a higher-priority incident; it stops when a full pass assigns nothing. An incident
     * no free unit can serve is skipped, so it does not block the ones behind it.
     *
     * @return text describing each assignment made, or an empty string
     */
    String dispatchWaiting() {
        return dispatchWaiting(queues.length);
    }

    /**
     * The regular check: whatever has changed since no unit was free, nobody in danger waits while there is one now.
     *
     * @param done text about what the checks did
     */
    void sendToUrgent(StringBuilder done) {
        boolean free = false;
        for (Unit u : m.unitTree().inOrder()) free |= u.free();
        if (free) done.append(dispatchWaiting(Priority.CRITICAL.ordinal() + 1));
    }

    // from so many queues, beginning with the most urgent one
    private String dispatchWaiting(int most) {
        StringBuilder sb = new StringBuilder();
        boolean progress = true;
        while (progress) {
            progress = false;
            for (int n = 0; n < most; n++) {
                Queue<Incident> q = queues[n];
                for (Incident i : q) {
                    Unit u = unitFor(i, i.category.skill, null);
                    if (u == null) continue;
                    q.remove(i);
                    assign(i, u, true);
                    sb.append(" Next from queue: ")
                            .append(i)
                            .append(" -> ")
                            .append(u.id)
                            .append('.');
                    progress = true;
                    // the queue was changed while iterating it, so stop and rescan from CRITICAL
                    break;
                }
                if (progress) break;
            }
        }
        return sb.toString();
    }

    /** Records a new incident and dispatches it straight away ({@link CrowdMonitor#reportIncident}). */
    Result report(String categoryCode, String areaId, String details, String contact, String language) {
        Category c = m.findCategory(categoryCode);
        if (c == null) return Result.fail("Unknown incident category: " + categoryCode);
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("The location is required.");
        if (c.personalData && (details == null || details.isBlank()))
            return Result.fail(c.label + " needs a description.");
        Result tooLong = CrowdMonitor.tooLong("Details", details, 400);
        if (tooLong == null) tooLong = CrowdMonitor.tooLong("Contact", contact, 120);
        if (tooLong == null) tooLong = CrowdMonitor.tooLong("Language", language, 40);
        if (tooLong != null) return tooLong;
        String lang = language == null || language.isBlank() ? null : language.trim();
        Incident i = create(c, a, details, contact, lang);
        String outcome = dispatchNew(i);
        outcome += m.rules.onReported(i);
        String self = m.sosResponse.perhapsItself(i);
        m.changed();
        return Result.ok(i + " recorded" + outcome + (self.isEmpty() ? "" : self.substring(1) + "."));
    }

    /** Tells the control room of a visitor's report that was not made an incident by itself. */
    void show(Area a, String kind, String details, String contact) {
        int open = 0;
        for (Incident i : m.incidents.inOrder()) if (i.area == a && i.status != IncidentStatus.RESOLVED) open++;
        m.alert(
                AlertKind.VISITOR,
                a.id,
                "VISITOR REPORT at " + a.id + " (" + kind + "), no unit sent because many reports are coming in; "
                        + open + " incident(s) open there. Report it as an incident if it is another case: " + details
                        + (contact == null || contact.isEmpty() ? "" : " - contact " + contact));
        m.changed();
    }

    /** @return a sign of what the unit of an incident was told last about it */
    String sign(Incident i) {
        return Integer.toHexString((i.id + " " + i.unitId + " " + stopped(i) + " " + i.toldWay).hashCode());
    }
}
