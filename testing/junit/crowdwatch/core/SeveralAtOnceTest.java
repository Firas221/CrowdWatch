package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.ds.Graph;
import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Several emergencies at the same time. Every rule had tests of its own, and all of them passed while an evacuation in one stand
 * ended the protection of a crush in another. So this plays a chance sequence of crowds, fires, false alarms, evacuations, blocked
 * doors and calls for help in the three sample venues, and after every step it looks whether the last word that anybody has is
 * still right. What is right it works out by itself, from the levels, the zones and the plan. A failure names the seed and the
 * last steps; -Dcrowdwatch.seeds=N tries more.
 */
class SeveralAtOnceTest {
    private static final int SEEDS = Integer.getInteger("crowdwatch.seeds", 14), STEPS = 90;

    private LocalDateTime time;
    private CrowdMonitor m;
    private Random random;
    private List<String> steps;
    // areas that became too full and are not back yet; and which were full in the last step
    private Set<String> tooFull, high;
    // "unit|area" -> the last word about the people who go into the area
    private Map<String, String> word;
    // areas that a person has marked as dangerous; and those where an officer has said of an alarm that it is true
    private Set<String> marked, sure;
    // areas with an alarm that is not over
    private Set<String> alarms;
    private Map<String, UnitMessage> read;

    @ParameterizedTest
    @ValueSource(strings = {"airport", "stadium", "umrah"})
    void whateverHappensAtOnceTheLastWordIsRight(String venue) throws Exception {
        play(venue, SEEDS, null);
    }

    // a power cut in the middle of it. Since round 11 every restart had told every phone of an "EVACUATION of null"
    @ParameterizedTest
    @ValueSource(strings = {"airport", "stadium", "umrah"})
    void alsoWhenTheServerIsRestartedOrAnotherTakesOver(String venue, @TempDir Path dir) throws Exception {
        play(venue, Math.max(3, SEEDS / 5), dir);
    }

    private void play(String venue, int seeds, Path restarts) throws Exception {
        for (int seed = 1; seed <= seeds; seed++) {
            time = LocalDateTime.of(2026, 12, 27, 14, 0);
            random = new Random(seed * 7919L);
            m = new CrowdMonitor(() -> time);
            m.loadVenue(VenueProfile.builtIn(venue), true);
            steps = new ArrayList<>();
            tooFull = new HashSet<>();
            high = new HashSet<>();
            word = new HashMap<>();
            read = new HashMap<>();
            marked = new HashSet<>();
            sure = new HashSet<>();
            alarms = new HashSet<>();
            for (Area a : m.areaTree().inOrder())
                if (full(a) && !a.restricted) { // the sample data has already been counted
                    high.add(a.id);
                    tooFull.add(a.id);
                }
            int first = restarts == null ? -1 : 15 + random.nextInt(35), second = restarts == null ? -1 : 50 + random.nextInt(35);
            for (int k = 0; k < STEPS; k++) {
                if (k == first || k == second) restart(restarts.resolve(seed + "-" + k));
                else steps.add(step());
                for (Unit u : m.unitTree().inOrder()) m.acknowledge(u.id);
                m.tick(); // the regular check, every 15 seconds
                look(venue + ", seed " + seed + ", step " + k);
            }
        }
    }

    /** The venue is saved and loaded again, by another server or the same one. */
    private void restart(Path folder) throws Exception {
        Database db = new Database(folder.resolve(m.venue().code).toString());
        Map<String, List<String>> before = lists();
        try {
            db.save(m);
            m = new CrowdMonitor(() -> time);
            assertTrue(db.load(m));
        } finally {
            db.close();
        }
        steps.add("RESTART");
        // Every phone shows the same as before: nothing that somebody has not read yet is lost, and nothing is told twice. Only the
        // plan is worked out again, with the crowds of now, and whoever has another way out than before is told
        Map<String, List<String>> after = lists();
        for (Unit u : m.unitTree().inOrder()) {
            List<String> was = new ArrayList<>(before.get(u.id)), is = after.get(u.id);
            String order = m.evacuationOrder(u);
            if (order != null && !is.equals(was)) {
                String last = was.stream().filter(x -> x.contains("EVACUAT")).reduce("", (x, y) -> y);
                assertFalse(last.endsWith("  " + order), () -> wrong("after the restart", u.id + " is told the same again"));
                assertEquals(order, u.inbox.last().text);
                if (was.size() == u.inbox.capacity()) was.remove(0);
                was.add(is.get(is.size() - 1));
            }
            assertEquals(was, is, () -> wrong("after the restart", u.id + " reads something else"));
            read.put(u.id, u.inbox.last());
        }
    }

    private Map<String, List<String>> lists() {
        Map<String, List<String>> all = new LinkedHashMap<>();
        for (Unit u : m.unitTree().inOrder()) {
            List<String> l = new ArrayList<>();
            for (int k = 0; k < u.inbox.size(); k++) l.add(u.inbox.get(k).time + " " + u.inbox.get(k));
            all.put(u.id, l);
        }
        return all;
    }

    // ------------------------------------------------------------------ what happens

    private void over(String area) {
        sure.remove(area);
        alarms.remove(area);
    }

    private Area any() {
        while (true) {
            Area[] all = m.areaTree().inOrder().toArray(new Area[0]);
            Area a = all[random.nextInt(all.length)];
            if (!a.restricted) return a;
        }
    }

    private Unit anybody() {
        Unit[] all = m.unitTree().inOrder().toArray(new Unit[0]);
        return all[random.nextInt(all.length)];
    }

    private String step() {
        int dice = random.nextInt(100);
        Area a = any();
        if (dice < 5) {
            Unit u = anybody();
            m.reportPosition(u.id, a.id);
            return u.id + " is at " + a.id;
        }
        if (dice < 7) {
            Unit u = anybody();
            if (random.nextBoolean()) m.sos(null, u.id, "help");
            else m.sosByRadio(random.nextBoolean() ? null : a.id, u.id, "help");
            return u.id + " calls for help";
        }
        if (dice < 9) {
            for (Incident i : m.openIncidentsByPriority())
                if (m.mayBeOwnCall(i)) {
                    Unit u = i.unitId != null && random.nextBoolean() ? m.findUnit(i.unitId) : anybody();
                    m.sosCaller(i.id, u.id);
                    return u.id + " itself has called for " + i;
                }
            return "-";
        }
        if (dice < 38) {
            int percent = new int[] {5, 30, 60, 82, 97, 130}[random.nextInt(6)];
            m.updateOccupancy(a.id, a.capacity * percent / 100, Source.STAFF);
            return a.id + " at " + percent + "%";
        }
        if (dice < 46) {
            m.alarm(a.id, "Fire");
            alarms.add(a.id);
            return "FIRE at " + a.id;
        }
        if (dice < 55) {
            if (m.proposals().isEmpty()) return "-";
            boolean start = random.nextBoolean();
            String[] p = m.proposals().get(random.nextInt(m.proposals().size()));
            if (start) m.decideProposal(true, "Ann", p[0]);
            else {
                asked("dismiss " + p[0], p[3], () -> m.decideProposal(false, "Ann", p[0]));
                if (!p[3].startsWith("It is not proposed again")) for (Area x : m.zoneAreas(p[0])) over(x.id);
            }
            return (start ? "start " : "dismiss ") + p[0];
        }
        if (dice < 63) {
            String zone = random.nextBoolean() ? a.sector : a.id, danger = random.nextInt(3) == 0 ? any().id : null;
            boolean known = danger != null && m.findArea(danger).keepOut; // then the alarm there is the reason, and ends with it
            if (m.evacuate(zone, "Ann", danger).ok && danger != null) {
                if (!known) marked.add(danger);
                else if (alarms.contains(danger)) sure.add(danger);
            }
            return "evacuate " + zone + (danger == null ? "" : ", danger at " + danger);
        }
        if (dice < 72) {
            if (m.evacuationZones().isEmpty()) return "-";
            String one = random.nextBoolean() ? null : m.evacuationZones().getFirst()[0];
            Set<String> before = new HashSet<>();
            for (Area x : m.areaTree().inOrder()) if (x.evacuating) before.add(x.id);
            asked("end " + one, m.ifEvacuationEnded(one), () -> m.endEvacuation("Ann", one));
            for (String x : before) if (!m.findArea(x).evacuating) over(x);
            return "end " + (one == null ? "all" : one);
        }
        if (dice < 78) {
            Graph g = m.map();
            List<String> next = new ArrayList<>();
            for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) next.add(g.name(e.to));
            String to = next.isEmpty() || random.nextBoolean() ? null : next.get(random.nextInt(next.size()));
            boolean danger = random.nextBoolean();
            if (to == null) if (danger) marked.add(a.id); else marked.remove(a.id);
            m.block(a.id, to, "x", danger, "Bob");
            return (danger ? "dangerous " : "blocked ") + a.id + (to == null ? "" : " - " + to);
        }
        if (dice < 86) {
            if (m.dangers().isEmpty()) return "-";
            String[] d = m.dangers().get(random.nextInt(m.dangers().size()));
            String place = d[0] + (d[1].isEmpty() ? "" : " - " + d[1]) + " (" + d[2] + ")";
            if (d[1].isEmpty()) {
                marked.remove(d[0]);
                over(d[0]);
            }
            asked("open " + place, "From then on routes and units lead through " + place + " again. "
                    + (d[1].isEmpty() ? m.ifOpened(d[0]) : ""), () -> m.unblock(d[0], d[1], "Bob"));
            return "open " + d[0] + (d[1].isEmpty() ? "" : " - " + d[1]);
        }
        if (dice < 90) {
            m.sos(a.id, null, "help");
            return "SOS at " + a.id;
        }
        if (dice < 93) {
            m.reportIncident("MEDICAL", a.id, "hurt", "", null);
            return "somebody hurt at " + a.id;
        }
        if (dice < 96) {
            for (Incident i : m.incidentTree().inOrder())
                if (i.open() && random.nextInt(3) == 0) {
                    m.resolve(i.id, "over");
                    return "resolved " + i;
                }
            return "-";
        }
        int minutes = 1 + random.nextInt(4);
        for (int k = 0; k < minutes; k++) {
            time = time.plusMinutes(1);
            m.tick();
            for (Unit u : m.unitTree().inOrder()) m.acknowledge(u.id);
        }
        return minutes + " min";
    }

    /** Whoever is asked "is the danger over?" reads what follows from a yes. Afterwards exactly that has happened. */
    private void asked(String question, String said, Runnable yes) {
        String state = m.dangerState();
        List<String> units = new ArrayList<>();
        Map<String, String> places = new LinkedHashMap<>(); // with why nobody is led through
        for (String[] d : m.dangers()) places.put(d[0] + "|" + d[1], d[0] + (d[1].isEmpty() ? "" : " - " + d[1]) + " (" + d[2] + ")");
        List<Incident> waiting = new ArrayList<>();
        for (Incident i : m.openIncidentsByPriority()) if (m.stopped(i) != null) waiting.add(i);
        yes.run();
        for (String[] d : m.dangers()) places.remove(d[0] + "|" + d[1]);
        for (Incident i : waiting)
            if (i.status == IncidentStatus.ASSIGNED && m.stopped(i) == null) units.add(i.unitId + " goes on into " + i.area.id + " at once.");
        String is = (places.isEmpty() ? "" : "From then on routes and units lead through " + String.join(", ", places.values()) + " again. ")
                + String.join(" ", units);
        if (!said.startsWith("It is not proposed again for ") || !is.isEmpty())
            assertEquals(is.trim(), said.trim(), () -> wrong("question", question + ": what it said is not what happened"));
        if (!is.isEmpty()) assertNotEquals(state, m.dangerState());
    }

    // ------------------------------------------------------------------ what is right

    private static boolean full(Area a) {
        return a.level.compareTo(CrowdLevel.HIGH) >= 0;
    }

    private List<Area> next(Area a) {
        List<Area> out = new ArrayList<>();
        Graph g = m.map();
        for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) out.add(m.findArea(g.name(e.to)));
        return out;
    }

    /** The passages that people from the zones are led through, "A>B". */
    private Set<String> ways() {
        Set<String> out = new HashSet<>();
        for (String[] r : m.evacuationRows(null)) {
            if (!r[4].equals("zone") || r[1].equals("-")) continue;
            String[] path = r[2].substring(1, r[2].length() - 1).split(" -> ");
            for (int k = 1; k < path.length; k++) out.add(path[k - 1] + ">" + path[k]);
        }
        return out;
    }

    /** The areas that may be evacuated any moment, because an officer has not decided about a fire yet. */
    private Set<String> undecided() {
        Set<String> out = new HashSet<>();
        for (String[] p : m.proposals()) if (p[1].startsWith("Fire at ")) for (Area a : m.zoneAreas(p[0])) out.add(a.id);
        return out;
    }

    private void look(String when) {
        Set<String> ways = ways(), undecided = undecided();
        for (Area a : m.areaTree().inOrder()) {
            if (full(a) && !high.contains(a.id) && !a.restricted) tooFull.add(a.id);
            if (!full(a)) tooFull.remove(a.id);
            if (full(a)) high.add(a.id);
            else high.remove(a.id);
        }
        for (Unit u : m.unitTree().inOrder()) {
            for (int k = 0; k < u.inbox.size(); k++) written(u.inbox.get(k).text, u.id, when);
            listen(u);
        }
        for (Alert x : m.alerts()) written(x.text, "the control room", when);
        for (Area a : m.areaTree().inOrder()) flow(a, ways, undecided, when);
        for (Unit u : m.unitTree().inOrder()) if (duty(u)) evacuationOrder(u, when);
        for (Unit u : m.unitTree().inOrder()) if (u.status != UnitStatus.OFF_DUTY) inside(u, when);
        for (Incident i : m.openIncidentsByPriority()) incident(i, when);
        for (AutoRules.Announcement s : m.pendingAnnouncements())
            if (s.text.contains("Please wait here") && m.evacuationZone() != null) {
                Area a = m.findArea(s.ref); // two areas may have the same name
                assertTrue(alone(a), () -> wrong(when, "a sign asks people to wait at " + a.id + " in an evacuation"));
            }
    }

    private void written(String text, String reader, String when) {
        if (text.contains("null") && text.matches("(?s).*\\bnull\\b.*")) fail(wrong(when, reader + " reads: " + text));
    }

    // no way leads from an area to a zone that is evacuated
    private boolean alone(Area a) {
        for (Area z : m.areaTree().inOrder())
            if (z.evacuating && m.map().shortestPaths(a.id).distanceTo(z.id) < Graph.INF) return false;
        return true;
    }

    /** On duty, and not on its way to the area where it is counted already. */
    private boolean duty(Unit u) {
        return (u.status == UnitStatus.AVAILABLE || u.status == UnitStatus.BUSY) && m.onTheWay.goal(u) == null && u.call() == null;
    }

    /** Reads what a unit was told since the last step about people who go into an area. */
    private void listen(Unit u) {
        int size = u.inbox.size(), from = size;
        while (from > 0 && u.inbox.get(from - 1) != read.get(u.id)) from--; // old ones are dropped, so it is no use to count them
        for (int k = from; k < size; k++) {
            UnitMessage x = u.inbox.get(k);
            if (x.kind == MessageKind.BROADCAST && x.text.contains("Resume normal duties"))
                word.entrySet().removeIf(w -> w.getKey().startsWith(u.id + "|") && w.getValue().equals("LEAVE"));
            if (x.kind != MessageKind.HOLD) continue;
            String area = x.text.replaceFirst("(?i)^(?:OPEN AGAIN:|STILL BLOCKED:|GET OUT of|OPEN: .*? from|.*? into) (\\S+).*$", "$1");
            assertNotNull(m.findArea(area), x.text);
            word.put(
                    u.id + "|" + area,
                    x.text.startsWith("HOLD FLOW into " + area + " (")
                            ? "HOLD"
                            : x.text.startsWith("OPEN: ")
                                    ? "LET"
                                    : x.text.matches("(OPEN AGAIN|STILL BLOCKED): .*")
                                            ? "NORMAL"
                                            : x.text.startsWith("LET NOBODY INTO") ? "STOP" : x.text.startsWith("GET OUT of") ? "LEAVE" : "?");
            if (x.text.startsWith("OPEN AGAIN: ") && m.findArea(area).danger != null)
                fail(wrong("now", u.id + " leads people through " + area + ", which is blocked: " + x.text));
        }
        if (size > 0) read.put(u.id, u.inbox.last());
    }

    private String right(Area from, Area a, Set<String> ways, Set<String> undecided) {
        boolean leave = from.evacuating || from.keepOut || undecided.contains(from.id) || ways.contains(from.id + ">" + a.id);
        if (a.keepOut || a.evacuating && !leave) return "STOP";
        return !tooFull.contains(a.id) ? "NORMAL" : leave ? "LET" : "HOLD";
    }

    private void flow(Area a, Set<String> ways, Set<String> undecided, String when) {
        boolean somebody = false, holds = false, held = false;
        for (Area from : next(a)) {
            String right = right(from, a, ways, undecided);
            held |= right.equals("HOLD");
            for (Unit u : m.unitTree().inOrder()) {
                if (u.area != from || !duty(u)) continue;
                somebody = true;
                String key = u.id + "|" + a.id, last = word.get(key);
                if (last == null) {
                    assertNotEquals("HOLD", right, () -> wrong(when, u.id + " does not hold people back who go from " + from.id
                            + " into " + a.id + " (" + a.percent() + "%)"));
                    continue;
                }
                // whoever lets people through has nothing to change when it is not too full any more; and whoever never had to hold
                // anybody back, or not since it was normal again, has the order of the evacuation
                boolean fits = last.equals(right)
                        || last.equals("LET") && right.equals("NORMAL")
                        || last.equals("NORMAL") && !right.equals("HOLD");
                assertTrue(
                        fits,
                        () -> wrong(when, u.id + " at " + from.id + " was told " + last + " for people who go into " + a.id + " ("
                                + a.percent() + "%), but it should be " + right));
                holds |= last.equals("HOLD");
            }
        }
        if (a.flowHeld != (holds || !somebody && held))
            fail(wrong(when, a.id + ": the consoles show " + (a.flowHeld ? "HOLD" : "no hold")));
    }

    /** Whoever is where a person says it is dangerous has read, as the last word, that they have to get out; and nobody else. */
    private void inside(Unit u, String when) {
        Area a = m.onTheWay.where(u);
        Incident task = m.activeIncident(u.id);
        boolean certain = marked.contains(a.id) || sure.contains(a.id), sent = task != null && task.area == a && task.sentAnyway;
        String hold = word.get(u.id + "|" + a.id), order = "";
        for (int k = 0; k < u.inbox.size(); k++) if (u.inbox.get(k).kind == MessageKind.EVACUATE) order = u.inbox.get(k).text;
        if (certain && !a.evacuating && !sent) {
            String last = m.evacuationZone() == null ? hold : order.startsWith("GET OUT of " + a.id + " ") ? "LEAVE" : order;
            assertEquals("LEAVE", last, () -> wrong(when, u.id + " stands in " + a.id + " (" + a.danger + ") and does not know it"));
        } else if (!a.keepOut && !a.evacuating)
            assertNotEquals("LEAVE", hold, () -> wrong(when, u.id + " was told to get out of " + a.id + ", and nobody has told it that it is over"));
    }

    private void evacuationOrder(Unit u, String when) {
        if (m.evacuationZone() == null) return;
        String last = "";
        for (int k = 0; k < u.inbox.size(); k++) if (u.inbox.get(k).kind == MessageKind.EVACUATE) last = u.inbox.get(k).text;
        String order = last;
        if (!u.area.evacuating) {
            for (Area n : next(u.area))
                if (n.evacuating && !n.restricted)
                    assertTrue(
                            order.replaceFirst("Keep everyone away.*", "").matches(".* Let nobody into [^.]*\\b" + n.id + "\\b.*"),
                            () -> wrong(when, u.id + " stands at " + u.area.id + " next to the zone (" + n.id + "): " + order));
            return;
        }
        if (!order.contains(" via [")) return;
        String[] path = order.replaceAll("^.*? via \\[|\\].*$", "").split(" -> ");
        for (int k = 1; k < path.length; k++) {
            Area b = m.findArea(path[k]);
            if (b.danger != null) fail(wrong(when, u.id + " leads people through " + b.id + " (" + b.danger + "): " + order));
        }
    }

    private void incident(Incident i, String when) {
        if (i.toldToStop && i.status == IncidentStatus.ASSIGNED)
            assertNotNull(m.stopped(i), () -> wrong(when, i.unitId + " was told to stop before " + i.area.id
                    + " and may go on, but nobody has told it so"));
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        if (u != null && m.sosCaller(i) == u) fail(wrong(when, u.id + " is sent to their own call for help, " + i));
        // an alarm alone may be false; where people are evacuated because of it, or a person has said so, it is certain
        boolean urgent = i.priority == Priority.CRITICAL, certain = i.area.keepOut && i.area.evacuating || marked.contains(i.area.id)
                || sure.contains(i.area.id);
        if (u == null) {
            if (!urgent || i.details.endsWith("check and report")) return;
            if (certain) {
                boolean said = false;
                for (Alert a : m.alerts()) said |= i.toString().equals(a.ref) && a.text.toLowerCase().contains("nobody");
                for (Alert a : m.alerts()) said |= i.toString().equals(a.ref) && a.kind == AlertKind.EVACUATION;
                assertTrue(said, () -> wrong(when, i + " at " + i.area.id + ": nobody is sent, and nobody was told"));
                return;
            }
            for (CrowdMonitor.Choice c : m.choices(i))
                if (c.minutes() >= 0)
                    fail(wrong(when, i + " (" + i.category.code + ") at " + i.area.id + " waits, although " + c.unit() + " is free"));
            return;
        }
        if (i.status != IncidentStatus.ASSIGNED || u.area == i.area || i.sentAnyway) return;
        if (certain && !i.toldToStop) fail(wrong(when, u.id + " walks into " + i.area.id + " (" + i.area.danger + ") for " + i));
        if (i.toldToStop) return;
        if (i.toldWay != null && i.toldWay.startsWith("[")) {
            String[] path = i.toldWay.replaceAll("^\\[|\\].*$", "").split(" -> ");
            for (int k = 1; k < path.length - 1; k++)
                if (m.findArea(path[k]).danger != null)
                    fail(wrong(when, u.id + " walks through " + path[k] + " for " + i + ": " + i.toldWay));
        }
    }

    private String wrong(String when, String what) {
        int n = steps.size();
        StringBuilder sb = new StringBuilder(what + "\n" + when + "; the last steps: " + steps.subList(Math.max(0, n - 14), n));
        sb.append("\nevacuated: ").append(m.evacuationZone()).append(", dangers:");
        for (String[] d : m.dangers()) sb.append(' ').append(d[0]).append(d[1].isEmpty() ? "" : "-" + d[1]).append('(').append(d[3]).append(')');
        sb.append("\nalerts:");
        int k = 0;
        for (Alert a : m.alerts()) if (k++ < 6) sb.append("\n  ").append(a.kind).append(' ').append(a.text);
        Unit u = m.findUnit(what.split(" ")[0]);
        if (u != null) {
            sb.append("\n").append(u.id).append(' ').append(u.status).append(" at ").append(u.area.id).append(" was told:");
            for (k = Math.max(0, u.inbox.size() - 6); k < u.inbox.size(); k++)
                sb.append("\n  ").append(u.inbox.get(k).kind).append(' ').append(u.inbox.get(k).text);
        }
        return sb.toString();
    }
}
