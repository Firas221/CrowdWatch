package crowdwatch.model;

import java.time.LocalDateTime;
import java.util.function.Predicate;
import crowdwatch.ds.CircularBuffer;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.util.Pairs;

/**
 * A response team or staff member who can be sent to incidents: a security team, medical
 * responder, steward, wheelchair assistant, and so on.
 * <p>
 * A unit has a current area and a list of skills. Languages are stored in the same list
 * (for example "Arabic, English, first-aid, lost-person"), and dispatch checks it for both.
 */
public class Unit {
    public final String id;
    // display name, e.g. "Security Team Alpha"
    public String name;
    // where the unit is now; changed by CrowdMonitor.moveUnit and when it arrives at an incident
    public Area area;
    // AVAILABLE, BUSY or OFF_DUTY
    public UnitStatus status = UnitStatus.AVAILABLE;
    // skills and languages
    public final LinkedList<String> skills = new LinkedList<>();
    // what the unit did, newest last
    public final LinkedList<HistoryEntry> history = new LinkedList<>();
    // last 20 messages sent to the unit's device, oldest overwritten first; and how many there have been
    public final CircularBuffer<UnitMessage> inbox = new CircularBuffer<>(20);
    private int received;
    // last time the unit's device contacted the system, null if never; volatile because a poll sets it under the read
    // lock
    public volatile LocalDateTime lastContact;
    // last time the unit's phone asked for what is new, null if never: a call by radio is a contact, but no phone
    public volatile LocalDateTime phoneSeen;
    // battery of the unit's phone in percent as it last reported it, -1 if unknown; warned once when low
    public int battery = -1;
    public boolean batteryWarned;
    // working hours from the venue file, e.g. "06:00-14:00"; null for no shift
    public String shift;
    // true if the shift rule set this unit OFF_DUTY (it comes back at its next shift)
    public boolean shiftOff;
    // true if the shift ended during a task: the unit goes off duty when the task is closed
    public boolean offAfterTask;
    // area the unit was sent to in advance (pre-positioning or cover), or null
    public String stagedFor;
    public LocalDateTime stagedAt;
    // crowded area this unit was sent to as reinforcement, and the area it came from (it returns there), or null
    public String reinforcing, home;
    // the SOS it sent itself that were open when the last one was sent
    private LinkedList<Incident> calls = new LinkedList<>();

    /** Creates an available unit at a starting area. */
    public Unit(String id, String name, Area area) {
        this.id = id;
        this.name = name;
        this.area = area;
    }

    /**
     * Checks whether the unit has a skill or speaks a language (not case-sensitive).
     *
     * @param skill skill or language; null or blank counts as "no skill needed"
     * @return true if the unit qualifies
     */
    public boolean has(String skill) {
        if (skill == null || skill.isBlank()) return true;
        for (String s : skills) if (s.equalsIgnoreCase(skill.trim())) return true;
        return false;
    }

    /** Puts a message into the list that the unit's phone shows. */
    public void receive(UnitMessage x) {
        x.number = ++received;
        inbox.add(x);
    }

    /** Puts one back that was saved with its number; the oldest first. */
    public void received(UnitMessage x, int number) {
        received = number - 1;
        receive(x);
    }

    /**
     * After a restart: an order that still holds is put on the phone if it is not there, because the data of an earlier version has
     * no messages, or because it is older than those that are kept. One that newer messages have pushed out was read long ago.
     *
     * @param version tells from the text of a message of the same kind whether it is a version of this order; the newest one has to
     *     be this text if {@code exactly}
     */
    public void stillHolds(UnitMessage order, Predicate<String> version, boolean exactly) {
        UnitMessage last = null;
        for (int k = 0; k < inbox.size(); k++)
            if (inbox.get(k).kind == order.kind && version.test(inbox.get(k).text)) last = inbox.get(k);
        if (last == null ? inbox.size() < inbox.capacity() : exactly && !last.text.equals(order.text)) receive(order);
    }

    /** Remembers that the unit called for help itself, with this SOS. */
    public void called(Incident sos) {
        LinkedList<Incident> open = new LinkedList<>();
        for (Incident i : calls) if (i.open()) open.addLast(i);
        open.addLast(sos);
        calls = open;
    }

    /** @return true if the unit sent this SOS itself */
    public boolean sent(Incident sos) {
        return calls.contains(sos);
    }

    /** @return the open SOS that the unit sent itself, or null */
    public Incident call() {
        for (Incident i : calls) if (i.open()) return i;
        return null;
    }

    /**
     * @return true if the program may give the unit something to do: it is AVAILABLE, and it has not called for help itself.
     *         Whoever did is in danger, or beside somebody who is, until that SOS is closed
     */
    public boolean free() {
        return status == UnitStatus.AVAILABLE && call() == null;
    }

    /** @return what the rules must still know about this unit after a restart, in one text, or null if nothing */
    public String rules() {
        return new Pairs()
                .put("shiftOff", shiftOff)
                .put("offAfterTask", offAfterTask)
                .put("stagedFor", stagedFor)
                .put("stagedAt", stagedAt)
                .put("reinforcing", reinforcing)
                .put("home", home)
                .text();
    }

    /** Puts back what {@link #rules} gave. */
    public void rules(String saved) {
        shiftOff = Pairs.is(saved, "shiftOff");
        offAfterTask = Pairs.is(saved, "offAfterTask");
        stagedFor = Pairs.get(saved, "stagedFor");
        stagedAt = Pairs.time(saved, "stagedAt");
        reinforcing = Pairs.get(saved, "reinforcing");
        home = Pairs.get(saved, "home");
    }

    /** @return skills and languages joined with commas */
    public String skillList() {
        StringBuilder sb = new StringBuilder();
        for (String s : skills) sb.append(sb.length() == 0 ? "" : ", ").append(s);
        return sb.toString();
    }

    /** @return the unit ID */
    @Override
    public String toString() {
        return id;
    }
}
