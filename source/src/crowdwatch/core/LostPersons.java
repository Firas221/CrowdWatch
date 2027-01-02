package crowdwatch.core;

import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import crowdwatch.util.WallTime;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lost persons: a lookout goes to every unit, the search area widens with time, the case is escalated at 15 and
 * 30 minutes, and a found person is brought to the meeting point, which is never in a zone that is being evacuated. The
 * monitor holds its lock around every call.
 */
final class LostPersons {
    private final CrowdMonitor m;
    private final PublicSigns signs;

    LostPersons(CrowdMonitor m, PublicSigns signs) {
        this.m = m;
        this.signs = signs;
    }

    /** Called for every new incident; starts the lost-person workflow for lost-person categories. @return text for the result */
    String onReported(Incident i) {
        if (!i.lostCase() || i.foundAt != null || !m.automation()) return "";
        i.searchMinutes = m.venue().lostRadius;
        String extra = "";
        if (vulnerable(i.details) && i.priority != Priority.CRITICAL) {
            m.dispatch.raise(i, Priority.CRITICAL, "child or vulnerable person");
            extra = " Raised to CRITICAL (child or vulnerable person).";
        }
        int n = lookout(i, "LOOKOUT");
        String meet = i.toldMeeting = meeting(i), not = i.toldNotSearched = notSearched(i);
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Lookout sent to " + n + " unit(s); search " + AutoRules.join(searchAreas(i)) + "; reporter to wait at "
                        + meet));
        m.alert(
                AlertKind.LOST,
                i.toString(),
                "Lost person " + i + " last seen at " + i.area.id + ": lookout sent to " + n + " unit(s), search area "
                        + AutoRules.join(searchAreas(i)) + ", reporter to wait at " + meet
                        + (not.isEmpty() ? "" : "; " + tellBrigade(not)));
        return " LOOKOUT sent to " + n + " unit(s); ask the reporter to wait at " + meet + "." + extra
                + (not.isEmpty() ? "" : " N" + tellBrigade(not).substring(1) + ".");
    }

    /** Sends the description to every unit on duty except the one on the case; units at exits are asked to check people leaving. */
    private int lookout(Incident i, String head) {
        LinkedList<String> search = searchAreas(i);
        int n = 0;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status == UnitStatus.OFF_DUTY || u.id.equals(i.unitId) || u.call() != null) continue;
            boolean atExit = m.venue().exits.contains(u.area.id);
            boolean inSearch = search.contains(u.area.id);
            m.delivery.tell(
                    u,
                    MessageKind.LOOKOUT,
                    i,
                    head + " " + i + ": " + i.details + " - last seen at " + i.area.id + " "
                            + i.reported.toLocalTime().withNano(0).withSecond(0)
                            + (inSearch ? ". YOU ARE IN THE SEARCH AREA: search around " + u.area.id : "")
                            + (atExit ? ". YOU ARE AT AN EXIT: check everyone leaving" : "")
                            + ". If found, press Found on your device or call the control room; bring the person to "
                            + meeting(i) + ".");
            n++;
        }
        return n;
    }

    /** @return the meeting point for a case: the venue's, or the area where the person was reported */
    private String meeting(Incident i) {
        return m.meetingFor(i.area.id);
    }

    /**
     * An evacuation or a danger came or went: where the meeting point of an open case is another one now, every unit is told,
     * and the control room tells whoever waits there. It is also told when the person may be where nobody can search now.
     */
    void lookAgain() {
        for (Incident i : cases()) {
            String not = i.foundAt != null ? "" : notSearched(i);
            if (!not.isEmpty() && !not.equals(i.toldNotSearched))
                m.alert(AlertKind.EVACUATION, i.toString(), i + " (" + i.category.label + "): " + tellBrigade(not));
            i.toldNotSearched = not;
            String now = meeting(i), before = i.toldMeeting;
            i.toldMeeting = now;
            setGoal(i);
            if (before == null || before.equals(now)) continue;
            for (Unit u : m.unitTree().inOrder())
                if (u.status != UnitStatus.OFF_DUTY)
                    m.delivery.tell(
                            u,
                            MessageKind.LOOKOUT,
                            i,
                            "NEW MEETING POINT for " + i + ": " + now + ", NOT " + before + ". Bring the person there.");
            i.history.addLast(new HistoryEntry(m.now(), "Meeting point is " + now + " now, not " + before));
            m.alert(
                    AlertKind.LOST,
                    i.toString(),
                    "New meeting point for " + i + ": " + now + ", not " + before + ". Send whoever waits at " + before
                            + " to " + now);
        }
    }

    /** After a restart: see {@link CrowdMonitor#toldSoFar}. */
    void toldSoFar() {
        for (Incident i : cases()) {
            i.toldMeeting = meeting(i);
            i.toldNotSearched = i.foundAt != null ? "" : notSearched(i);
            Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
            i.withPerson = u != null && u.area.id.equals(i.foundWhere);
            setGoal(i);
        }
    }

    private static final String FOUND_PERSON = "FOUND PERSON: ";

    /** @return the unit that found the person and stays with them, or null if somebody else did */
    private Unit finderOf(Incident i) {
        Unit f = i.foundBy == null ? null : m.findUnit(i.foundBy);
        return f == null || f.status == UnitStatus.OFF_DUTY ? null : f;
    }

    // The unit of a case goes where the person is brought, or first fetches them if nobody of the staff is with them. Its phone went
    // on showing the way to where the person had been lost. Somebody who was found alone is no such case: the unit goes there
    private void setGoal(Incident i) {
        if (i.foundAt == null || i.details.startsWith(FOUND_PERSON)) return;
        Unit on = i.unitId == null ? null : m.findUnit(i.unitId);
        Area there = m.findArea(i.foundWhere), meet = m.findArea(i.toldMeeting);
        Area before = i.goal;
        i.goal = finderOf(i) == null && !i.withPerson && there != null ? there : meet;
        if (on != null && i.goal != before) i.toldWay = m.dispatch.way(on.area, i.place()); // what is pressed for the order before does not count for this
    }

    /** A unit has said where it is: if the person of its case was found there, it brings them to the meeting point now. */
    void isAt(Unit u) {
        Incident i = m.activeIncident(u.id);
        if (i == null || i.foundAt == null || i.withPerson || !u.area.id.equals(i.foundWhere)) return;
        i.withPerson = true;
        setGoal(i);
    }

    /** @return what the unit of a case has to do now that the person was found */
    String nowFor(Incident i) {
        Unit finder = finderOf(i);
        String to = i.toldMeeting;
        return "FOUND at " + i.foundWhere + ": "
                + (finder != null && !finder.id.equals(i.unitId)
                        ? "go to " + to + " to reunite the person with the reporter, then resolve."
                        : finder != null || i.withPerson
                                ? "bring the person to " + to + ", then resolve."
                                : "go there, then bring the person to " + to + ".");
    }

    /** @return for a unit that found somebody whose case another unit has: whom it brings, where to and which way; or null */
    String brings(Unit u) {
        for (Incident i : cases())
            if (i.foundAt != null && i.goal != null && !u.id.equals(i.unitId) && finderOf(i) == u)
                return "You are with the person of " + i + ": bring them to " + i.toldMeeting + ". Route: "
                        + m.dispatch.way(u.area, m.findArea(i.toldMeeting)) + ".";
        return null;
    }

    private static String tellBrigade(String not) {
        return "nobody is asked to search " + not + ": tell the fire brigade that the person may be there";
    }

    /** @return the places the person may be in although nobody is asked to search them, because they are not safe, or "" */
    private String notSearched(Incident i) {
        if (m.dangers.none() || i.searchMinutes <= 0) return "";
        Graph.Paths p = m.map().shortestPaths(i.area.id);
        LinkedList<String> out = new LinkedList<>();
        for (Area a : m.areaTree().inOrder())
            if (a.keepOut && !a.restricted && p.distanceTo(a.id) <= i.searchMinutes) out.addLast(m.dangers.at(a.id).toString());
        return out.isEmpty() ? "" : AutoRules.join(out);
    }

    /** @return areas within the case's search radius of where the person was last seen, nearest first */
    LinkedList<String> searchAreas(Incident i) {
        LinkedList<String> out = new LinkedList<>();
        if (i.searchMinutes <= 0) return out;
        Graph.Paths p = m.distancesFrom(i.area.id);
        for (int d = 0; d <= i.searchMinutes; d++)
            for (Area a : m.areaTree().inOrder())
                if (p.distanceTo(a.id) == d && !a.restricted && !a.keepOut) out.addLast(a.id); // nobody searches a fire
        return out;
    }

    /** Widens the search and escalates lost-person cases that are still open. */
    void tick(LocalDateTime t, StringBuilder done) {
        for (Incident i : m.incidentTree().inOrder()) {
            if (!i.open() || !i.lostCase() || i.foundAt != null || i.searchMinutes <= 0) continue;
            long min = WallTime.between(i.reported, t).toMinutes();
            int wanted = m.venue().lostRadius + (int) (min / m.venue().lostWiden) * m.venue().lostWiden;
            if (wanted > i.searchMinutes) {
                int before = searchAreas(i).size();
                i.searchMinutes = wanted;
                if (searchAreas(i).size() > before) {
                    lookout(i, "LOOKOUT UPDATE (missing " + min + " min, search widened)");
                    i.history.addLast(new HistoryEntry(
                            t, "Search widened to " + wanted + " min walk: " + AutoRules.join(searchAreas(i))));
                    done.append("WIDENED ").append(i).append(' ');
                }
            }
            if (i.lostSteps == 0 && min >= AutoRules.LOST_ESCALATE_MINUTES) {
                i.lostSteps = 1;
                if (i.priority != Priority.CRITICAL)
                    m.dispatch.raise(i, Priority.values()[i.priority.ordinal() - 1], "still missing after " + min + " min");
                m.alert(
                        AlertKind.LOST,
                        i.toString(),
                        i + " still missing after " + min + " min: search widened to "
                                + searchAreas(i).size() + " areas; ask every exit to check");
                done.append("LOST15 ").append(i).append(' ');
            } else if (i.lostSteps == 1 && min >= AutoRules.LOST_AUTHORITIES_MINUTES) {
                i.lostSteps = 2;
                m.alert(
                        AlertKind.LOST,
                        i.toString(),
                        i + " missing for " + min
                                + " min: consider calling the police / authorities and a public announcement");
                if (m.venue().signs)
                    signs.draft(
                            i.toString(),
                            "Attention please: we are looking for " + i.details + ", last seen near " + i.area.name
                                    + ". If you see this person, please tell any member of staff.");
                done.append("LOST30 ").append(i).append(' ');
            }
        }
    }

    /**
     * @return the unit that stays with a found person: the finder if on duty, else the unit on the case; if nobody
     *         was on the case yet, the finder (when free) or the nearest free unit takes it
     */
    private Unit escortFor(Incident i, Area a, Unit finder) {
        Unit escort = finder != null && finder.status != UnitStatus.OFF_DUTY
                ? finder
                : i.unitId != null ? m.findUnit(i.unitId) : null;
        if (i.unitId == null) {
            Unit u = finder != null && finder.status == UnitStatus.AVAILABLE
                    ? finder
                    : m.dispatch.unitFor(i, null, null);
            if (u != null) {
                if (i.status == IncidentStatus.WAITING) m.queue(i.priority).remove(i);
                m.dispatch.assign(i, u, true);
                escort = u;
            }
        }
        return escort;
    }

    // the unit on the case goes to the meeting point; the escort brings the person there
    private void tellCaseUnits(Incident i, Area a, String meet, Unit escort) {
        Unit onCase = i.unitId == null ? null : m.findUnit(i.unitId);
        if (onCase != null && onCase != escort)
            m.delivery.tell(
                    onCase,
                    MessageKind.TASK,
                    i,
                    i + " FOUND at " + a.id + " by " + i.foundBy + ": go to " + meet
                            + " to reunite the person with the reporter, then resolve.");
        if (escort == null) return;
        CrowdMonitor.Route r = m.route(a.id, meet, false, false);
        m.delivery.tell(
                escort,
                MessageKind.TASK,
                i,
                "FOUND " + i + " at " + a.id + ": stay with the person and bring them to " + meet
                        + (a.id.equals(meet) ? "" : r.found() ? " via " + r.path + " (" + r.walk + " min)" : "")
                        + ". Check who they are with the reporter, then resolve.");
    }

    /** Records that a lost person was found; tells every unit and brings the person to the meeting point. */
    Result found(int id, String areaId, String by) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.lostCase()) return Result.fail(i + " is not a lost-person case.");
        if (!i.open()) return Result.fail(i + " is already closed.");
        if (i.foundAt != null) return Result.fail(i + " was already found at " + i.foundWhere + ".");
        Unit finder = by == null ? null : m.findUnit(by);
        Area a = areaId == null || areaId.isBlank() ? (finder != null ? finder.area : i.area) : m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (CrowdMonitor.tooLong("Found by", by, 40) != null) return CrowdMonitor.tooLong("Found by", by, 40);
        i.foundAt = m.now();
        i.foundWhere = a.id;
        i.foundBy = by == null || by.isBlank() ? "control room" : by.trim();
        String meet = i.toldMeeting = meeting(i);
        i.history.addLast(new HistoryEntry(
                m.now(),
                "FOUND at " + a.id + " by " + i.foundBy + " after " + i.minutesOpen(m.now()) + " min; bring to "
                        + meet));
        for (Unit u : m.unitTree().inOrder())
            if (u.status != UnitStatus.OFF_DUTY && !u.id.equals(i.unitId) && u != finder)
                m.delivery.tell(
                        u, MessageKind.LOOKOUT, i, "STAND DOWN lookout " + i + ": found at " + a.id + ". Thank you.");
        i.goal = a; // whoever is sent now goes to the person
        Unit escort = escortFor(i, a, finder), on = i.unitId == null ? null : m.findUnit(i.unitId);
        i.withPerson = on != null && on.area == a;
        setGoal(i);
        if (on != null) m.onTheWay.divert(on, i.place());
        tellCaseUnits(i, a, meet, escort);
        signs.expireAbout(i.toString());
        m.alert(
                AlertKind.LOST,
                i.toString(),
                i + " FOUND at " + a.id + " by " + i.foundBy + " after " + i.minutesOpen(m.now()) + " min"
                        + (escort != null ? "; " + escort.id + " brings them to " + meet : "; send a unit to " + a.id));
        m.changed();
        return Result.ok(i + " found at " + a.id + ". Lookout stopped"
                + (escort != null ? "; " + escort.id + " brings the person to " + meet : "")
                + ". Resolve the case when they are reunited.");
    }

    /** Someone found an unaccompanied person: a lost-person case is opened as already found, and open cases are listed to compare. */
    Result foundPerson(String areaId, String details, String contact, String by) {
        Unit finder = by == null ? null : m.findUnit(by);
        Area a = (areaId == null || areaId.isBlank()) && finder != null ? finder.area : m.findArea(areaId);
        if (a == null) return Result.fail("Where was the person found? Choose an area.");
        if (details == null || details.isBlank()) return Result.fail("Describe the person who was found.");
        Category c = null;
        for (Category k : m.categoryTree().inOrder())
            if (k.skill != null && k.skill.equalsIgnoreCase("lost-person")) {
                c = k;
                break;
            }
        if (c == null) return Result.fail("This venue has no lost-person category.");
        if (CrowdMonitor.tooLong("Details", details, 380) != null) return CrowdMonitor.tooLong("Details", details, 380);
        if (CrowdMonitor.tooLong("Contact", contact, 120) != null) return CrowdMonitor.tooLong("Contact", contact, 120);
        Incident i = m.dispatch.create(c, a, FOUND_PERSON + details.trim(), contact, null);
        i.foundAt = m.now();
        i.foundWhere = a.id;
        i.foundBy = by == null || by.isBlank() ? "control room" : by.trim();
        String outcome = m.dispatch.dispatchNew(i);
        StringBuilder open = new StringBuilder();
        for (Incident o : cases())
            if (o != i && o.foundAt == null)
                open.append(open.length() == 0 ? "" : "; ")
                        .append(o)
                        .append(" (")
                        .append(o.details)
                        .append(", last seen ")
                        .append(o.area.id)
                        .append(')');
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Unaccompanied person found at " + a.id + "; open lost cases to compare: "
                        + (open.length() == 0 ? "none" : open)));
        m.alert(
                AlertKind.LOST,
                i.toString(),
                "Unaccompanied person found at " + a.id + ": " + details.trim() + ". Compare with "
                        + (open.length() == 0 ? "no open lost case" : open));
        m.changed();
        return Result.ok(i + " recorded" + outcome
                + (open.length() == 0 ? " No open lost-person case to compare with." : " Compare with: " + open + "."));
    }

    /** @return open lost-person cases, oldest first */
    Incident[] cases() {
        LinkedList<Incident> out = new LinkedList<>();
        for (Incident i : m.incidentTree().inOrder()) if (i.open() && i.lostCase()) out.addLast(i);
        return out.toArray(new Incident[0]);
    }

    // in the two languages of the consoles; the Arabic ones as plain() writes them
    private static final Pattern VULNERABLE = Pattern.compile(" (?:child|children|kid|boy|girl|baby|toddler|infant|son|daughter|elderly"
            + "|old man|old woman|dementia|alzheimer|disabled|wheelchair|autistic|autism|blind) "
            + "| (?:و|ف|ب|ل|لل|ال|وال|بال)?(?:طفل|طفله|طفلي|طفلتي|اطفال|ولد|ولدي|بنت|بنتي|صبي|صبيه|رضيع|رضيعه|ابني|ابنتي|ابنه|ابنها"
            + "|ابنته|ابنتها|مسن|مسنه|عجوز|كبير السن|كبيره السن|خرف|زهايمر|معاق|معاقه|كرسي متحرك|توحد|متوحد|كفيف|كفيفه|اعمي) ");
    // "age 7", "aged 80" or "7 years", "7yo", "7 y"
    private static final Pattern AGE = Pattern.compile(" (?:(?:aged?|عمره|عمرها|عمر) (\\d{1,3})"
            + "|(\\d{1,3}) ?(?:y|yo|yr|yrs|year|years|سنه|سنوات|سنين|عام|عاما|اعوام))(?= )");

    /**
     * @return true if a description mentions a child or a vulnerable adult, in English or Arabic: words such as child, boy,
     *         girl, baby, elderly, dementia or wheelchair, or an age of 12 or under or 75 or over
     */
    static boolean vulnerable(String text) {
        if (text == null) return false;
        String t = plain(text);
        if (VULNERABLE.matcher(t).find()) return true;
        Matcher age = AGE.matcher(t);
        while (age.find()) {
            int n = Integer.parseInt(age.group(1) != null ? age.group(1) : age.group(2));
            if (n <= 12 || n >= 75 && n < 120) return true;
        }
        return false;
    }

    // small letters and 0-9 with one space between the words; letters that Arabic writes in several ways in one of them
    private static String plain(String text) {
        StringBuilder sb = new StringBuilder(" ");
        for (char c : Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD).toCharArray()) {
            if (Character.getType(c) == Character.NON_SPACING_MARK) continue;
            if (Character.isDigit(c)) sb.append(Character.digit(c, 10));
            else if (Character.isLetter(c)) sb.append(c == 'ة' ? 'ه' : c == 'ى' ? 'ي' : c);
            else if (sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
        }
        return sb.append(' ').toString();
    }
}
