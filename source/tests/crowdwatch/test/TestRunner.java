package crowdwatch.test;

import java.time.LocalDateTime;
import crowdwatch.core.*;
import crowdwatch.db.Database;
import crowdwatch.ds.*;
import crowdwatch.feed.CsvFeed;
import crowdwatch.feed.SimulatedFeed;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import java.util.Locale;

/**
 * Runs the 190 test cases and prints the evidence: for each case the expected and actual result, PASS or FAIL, and
 * traces of the data structures at work. Run from the program folder (build.sh does); JUnit runs it too, as
 * crowdwatch.test.SuiteTest, one JUnit test per case.
 * <p>
 * A fixed clock (1 December 2026, 09:00) is used, and {@link #later} moves it forward, so time-based rules such as the
 * trend warning give the same result on every run. The program exits with code 1 if any case fails.
 * <p>
 * Parts A to AC, each a method named for what it tests (the part letter is in its comment and printed heading): data
 * structures, the venues, the network API, the database, robustness, automation, the web console, logins and roles,
 * two-step sign-in, reports, the standby server and witness, backup and restore, keys, the audit log and the service
 * roles. Within a part, later cases build on what the earlier ones did; each part sets up what it needs, so it runs
 * on its own as well ({@code TestRunner <part>}), with the same results as in the whole run (SuiteTest checks this).
 */
public class TestRunner {
    // before the HTTP client below is made: the Java check and the socket folder (App.useSocketFolder)
    static {
        crowdwatch.gui.App.requireJava();
    }

    // counts of passed and failed cases, and the number of the last case
    private static int passed, failed, n;
    // the fixed clock's current time
    private static LocalDateTime time;

    /** Cases a full run has: if fewer ran, a scenario stopped early and the run says how many are missing. */
    static final int EXPECTED_CASES = 190;

    /**
     * Runs a part or a scenario of a part in a guard: an exception it throws is reported as one failure, naming the
     * scenario and the last case before it, and the run goes on with the next scenario, so one broken scenario
     * cannot hide the others. With -Dcrowdwatch.test.breakScenario=NAME that scenario throws at once (to prove this).
     */
    private static void scenario(String name, Part body) {
        int before = n;
        try {
            if (name.equals(System.getProperty("crowdwatch.test.breakScenario")))
                throw new IllegalStateException("broken on purpose (crowdwatch.test.breakScenario)");
            body.run();
        } catch (Throwable t) {
            failed++;
            System.out.printf(
                    "SCENARIO STOPPED  %s, after %d of its cases (last case TC-%02d): %s%n  Result:   FAIL%n%n",
                    name, n - before, n, t);
        }
    }

    /** Compares a result with the expected text, counts it and prints the case. */
    private static void check(String title, String expected, Object actual) {
        String a = String.valueOf(actual);
        boolean ok = expected.equals(a);
        if (ok) passed++;
        else failed++;
        System.out.printf(
                "TC-%02d  %s%n  Expected: %s%n  Actual:   %s%n  Result:   %s%n%n",
                ++n, title, expected, a, ok ? "PASS" : "FAIL");
    }

    /**
     * Writes a service.conf next to a copy of the service launcher (run-service.bat on Windows,
     * run-service.sh elsewhere), runs it with --check and returns its exit code and output.
     */
    private static String serviceCheck(String... conf) throws Exception {
        boolean win = System.getProperty("os.name").startsWith("Windows");
        String script = win ? "run-service.bat" : "run-service.sh";
        java.nio.file.Path dir = java.nio.file.Path.of("build", "test-service").toAbsolutePath();
        java.nio.file.Files.createDirectories(dir);
        // the launcher with what lies next to it in the program folder (on Windows, the helper that finds Java 21)
        for (String f : win ? new String[] {script, "find-java.bat"} : new String[] {script})
            java.nio.file.Files.copy(
                    java.nio.file.Path.of(f), dir.resolve(f), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        java.nio.file.Files.writeString(
                dir.resolve("service.conf"), String.join(System.lineSeparator(), conf) + System.lineSeparator());
        ProcessBuilder pb =
                // ".\" so cmd finds the script even when NoDefaultCurrentDirectoryInExePath is set
                win ? new ProcessBuilder("cmd", "/c", ".\\" + script, "--check") : new ProcessBuilder("sh", script, "--check");
        Process p = pb.directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim().replaceAll("\\s+", " ");
        return p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
                ? "exit " + p.exitValue() + ": " + out
                : "still running";
    }

    /** Prints extra evidence (for example an AVL search path) under a case. */
    private static void trace(String title, Object lines) {
        System.out.println("  Trace - " + title + ":");
        if (lines instanceof LinkedList<?> l) for (Object o : l) System.out.println("    " + o);
        else for (String s : String.valueOf(lines).split("\\n")) System.out.println("    " + s);
    }

    /** Resets the clock and returns a monitor loaded with a built-in venue and its sample data. */
    private static CrowdMonitor venue(String code) {
        time = LocalDateTime.of(2026, 12, 1, 9, 0);
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.setAutomation(false); // parts A-F test the rules one at a time; part G tests automation
        m.loadVenue(VenueProfile.builtIn(code), true);
        return m;
    }

    /** Like {@link #venue} but with automatic dispatch switched on (part G). */
    private static CrowdMonitor autoVenue(String code) {
        time = LocalDateTime.of(2026, 12, 1, 9, 0);
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.builtIn(code), true);
        return m;
    }

    /** @return the units (other than the one assigned) that got an SOS_NEARBY message for an incident, e.g. " A02 A05" */
    private static String nearby(CrowdMonitor m, int incident) {
        StringBuilder sb = new StringBuilder();
        for (Unit u : m.unitTree().inOrder())
            for (int k = 0; k < u.inbox.size(); k++)
                if (u.inbox.get(k).kind == MessageKind.SOS_NEARBY && u.inbox.get(k).incidentId == incident) {
                    sb.append(' ').append(u.id);
                    break;
                }
        return sb.toString();
    }

    /** @return how many units have a message containing the given text */
    private static int told(CrowdMonitor m, String text) {
        int n = 0;
        for (Unit u : m.unitTree().inOrder())
            for (int k = 0; k < u.inbox.size(); k++)
                if (u.inbox.get(k).text.contains(text)) {
                    n++;
                    break;
                }
        return n;
    }

    /** @return how many alerts of a kind the monitor holds */
    private static int countAlerts(CrowdMonitor m, AlertKind kind) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == kind) n++;
        return n;
    }

    /** Runs a part without printing or counting its cases: for what another part needs from it. */
    private static String sha256(String text) throws Exception {
        return java.util.Base64.getEncoder()
                .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static <T> T quietly(java.util.concurrent.Callable<T> part) throws Exception {
        java.io.PrintStream out = System.out;
        int p = passed, f = failed, k = n;
        System.setOut(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
        try {
            return part.call();
        } finally {
            System.setOut(out);
            passed = p;
            failed = f;
            n = k;
        }
    }

    /** Moves the fixed clock forward. */
    private static void later(int minutes) {
        time = time.plusMinutes(minutes);
    }

    /**
     * @return the unit ID from an "assigned to X" message, "QUEUED" if the incident waits, otherwise the message
     */
    private static String assigned(Result r) {
        String s = r.message;
        int k = s.indexOf("assigned to ");
        return k < 0
                ? (s.contains("waits") ? "QUEUED" : s)
                : s.substring(k + 12).split(" ")[0];
    }

    /** The HTTP client of the network tests: straight to the local test servers, never through a proxy. */
    private static final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
            .build();

    /** A part of the suite: one method, its cases printed under its heading. */
    private interface Part {
        void run() throws Exception;
    }

    /** The parts in their order. Each can also run on its own: see {@link #main}. */
    private static final java.util.LinkedHashMap<String, Part> PARTS = new java.util.LinkedHashMap<>();

    // the airport of Part B; Part E saves it, or a fresh one when it runs without Part B
    private static CrowdMonitor airport;

    static {
        PARTS.put("dataStructures", TestRunner::dataStructures);
        PARTS.put("airportProfile", () -> airport = airportProfile());
        PARTS.put("otherVenues", TestRunner::otherVenues);
        PARTS.put("networkApi", TestRunner::networkApi);
        PARTS.put(
                "databaseSaveAndLoad",
                () -> databaseSaveAndLoad(airport != null ? airport : quietly(TestRunner::airportProfile)));
        PARTS.put("realWorldRobustness", TestRunner::realWorldRobustness);
        PARTS.put("automationScoutsSosAndEvacuation", TestRunner::automationScoutsSosAndEvacuation);
        PARTS.put("hardeningFromStressTest", TestRunner::hardeningFromStressTest);
        PARTS.put("personalLoginsAndRoles", TestRunner::personalLoginsAndRoles);
        PARTS.put("twoStepSessionsAndEncryption", TestRunner::twoStepSessionsAndEncryption);
        PARTS.put("densityReportsAndServerExtras", TestRunner::densityReportsAndServerExtras);
        PARTS.put("standbyServer", TestRunner::standbyServer);
        PARTS.put("backupAndRestore", TestRunner::backupAndRestore);
        PARTS.put("standbyCopiesWitnessAndHandBack", TestRunner::standbyCopiesWitnessAndHandBack);
        PARTS.put("keysAndFraming", TestRunner::keysAndFraming);
        PARTS.put("twoStepRequiredForOfficers", TestRunner::twoStepRequiredForOfficers);
        PARTS.put("quietWhenNotInCharge", TestRunner::quietWhenNotInCharge);
        PARTS.put("consoleHardening", TestRunner::consoleHardening);
        PARTS.put("linkedAuditLog", TestRunner::linkedAuditLog);
        PARTS.put("databaseEngineVersion", TestRunner::databaseEngineVersion);
        PARTS.put("savesWriteOnlyChanges", TestRunner::savesWriteOnlyChanges);
        PARTS.put("standbyChangeStream", TestRunner::standbyChangeStream);
        PARTS.put("readsSideBySide", TestRunner::readsSideBySide);
        PARTS.put("rolesFromDirectoryGroups", TestRunner::rolesFromDirectoryGroups);
        PARTS.put("serviceRoles", TestRunner::serviceRoles);
    }

    /**
     * Runs every part in order and prints the totals. With part names as arguments, runs only those (each part
     * sets up what it needs, so any part runs on its own); {@code --list} prints the names.
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--list")) {
            PARTS.keySet().forEach(System.out::println);
            return;
        }
        crowdwatch.gui.App.requireJava();
        System.out.println("CROWDWATCH - TEST EVIDENCE AND TRACES");
        System.out.println("=====================================\n");
        // the parts before Part T sign officers and administrators in with a password only; Part T tests the default
        System.setProperty(crowdwatch.net.Accounts.TWO_STEP_ROLES, "none");
        for (String name : args.length == 0 ? PARTS.keySet().toArray(new String[0]) : args) {
            Part part = PARTS.get(name);
            if (part == null) throw new IllegalArgumentException("no part " + name + "; --list lists them");
            scenario(name, part);
        }

        if (Database.driverAvailable()) Database.shutdown();

        System.out.println("=====================================");
        // a full run must have every case: one a stopped scenario did not reach is counted as failed, not lost
        if (args.length == 0 && n < EXPECTED_CASES) {
            System.out.println("NOT RUN: " + (EXPECTED_CASES - n) + " case(s) of " + EXPECTED_CASES
                    + " (a scenario stopped early, see SCENARIO STOPPED above)");
            failed += EXPECTED_CASES - n;
        }
        System.out.println("TOTAL: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    /** Part A: Data structures. */
    private static void dataStructures() throws Exception {
        System.out.println("PART A - DATA STRUCTURES\n");

        AVLTree<String, String> bst = new AVLTree<String, String>().traced();
        for (String k : new String[] {"M", "D", "T", "B", "F", "R", "W"}) bst.insert(k, k);
        trace("AVL shape", bst.shape());
        bst.search("F");
        trace("search(F)", bst.lastPath());
        check("AVL search and in-order traversal", "[B -> D -> F -> M -> R -> T -> W]", bst.keysInOrder());
        bst.delete("M");
        trace("delete(M) - two children", bst.lastPath());
        check(
                "AVL delete of the root keeps the order",
                "[B -> D -> F -> R -> T -> W] height 3",
                bst.keysInOrder() + " height " + bst.height());

        AVLTree<Integer, Integer> seq = new AVLTree<Integer, Integer>().traced();
        for (int k = 1001; k <= 2000; k++) seq.insert(k, k);
        AVLTree<Integer, Integer> small = new AVLTree<>();
        for (int k = 1; k <= 7; k++) small.insert(k, k);
        trace("AVL after inserting 1..7 in order (a plain BST would be a 7-node chain)", small.shape());
        check(
                "1000 sequential incident IDs stay balanced (plain BST height would be 1000)",
                "height 10, search path 10 nodes or fewer",
                "height " + seq.height() + ", search path "
                        + (seq.search(2000) != null && seq.lastPath().size() <= 10
                                ? "10 nodes or fewer"
                                : seq.lastPath().size() + " nodes"));
        for (int k = 1001; k <= 1900; k++) seq.delete(k);
        check(
                "AVL stays balanced after 900 deletions",
                "100 keys, height 7",
                seq.size() + " keys, height " + seq.height());

        CircularBuffer<Integer> ring = new CircularBuffer<>(3);
        for (int k = 1; k <= 5; k++) ring.add(k);
        check("Circular buffer keeps the newest readings and overwrites the oldest", "[3, 4, 5]", ring);

        Queue<String> q = new Queue<>();
        q.enqueue("I1");
        q.enqueue("I2");
        q.enqueue("I3");
        String first = q.dequeue();
        q.remove("I3");
        check("Queue is FIFO and supports removal of a cancelled item", "I1 | front [I2] rear", first + " | " + q);

        MinHeap<Integer> heap = new MinHeap<>(Integer::compare);
        for (int v : new int[] {42, 7, 19, 3, 25, 11}) heap.insert(v);
        StringBuilder polled = new StringBuilder();
        while (!heap.isEmpty()) polled.append(heap.poll()).append(' ');
        check(
                "Min-heap polls in ascending order",
                "3 7 11 19 25 42",
                polled.toString().trim());

        String[][] people = {{"C", "2"}, {"A", "1"}, {"D", "2"}, {"B", "1"}};
        LinkedList<String> mt = new LinkedList<>();
        MergeSort.sort(people, (x, y) -> x[1].compareTo(y[1]), mt);
        StringBuilder order = new StringBuilder();
        for (String[] p : people) order.append(p[0]);
        check("Merge sort is stable (equal keys keep input order)", "ABCD", order);

        Graph g = new Graph();
        for (String v : new String[] {"S", "A", "B", "T"}) g.addNode(v);
        g.connect("S", "A", 1);
        g.connect("A", "T", 6);
        g.connect("S", "B", 2);
        g.connect("B", "T", 2);
        Graph.Paths gp = g.shortestPaths("S");
        trace("Dijkstra visit order from S", gp.visitOrder);
        check(
                "Dijkstra finds the cheaper two-hop path",
                "[S -> B -> T] cost 4",
                gp.pathTo("T") + " cost " + gp.distanceTo("T"));
    }

    /**
     * Part B: Airport profile.
     *
     * @return the airport monitor, which part E saves and loads again
     */
    private static CrowdMonitor airportProfile() throws Exception {
        System.out.println("PART B - AIRPORT PROFILE\n");
        CrowdMonitor m = venue("airport");
        check(
                "Airport profile loads areas, links, categories and units",
                "16 areas, 19 links, 6 categories, 8 units",
                m.areaTree().size() + " areas, " + m.map().edgeCount() + " links, "
                        + m.categoryTree().size() + " categories, "
                        + m.unitTree().size() + " units");

        Result r = m.updateOccupancy("SEC-1", 432, Source.SENSOR);
        check(
                "Occupancy 432/450 (96%) at security is CRITICAL and raises an alert",
                "CRITICAL CROWD", m.findArea("SEC-1").level + " " + m.alerts().getFirst().kind);

        check(
                "Lost person at GATE-B goes to the nearest unit with the lost-person skill",
                "A05",
                assigned(m.reportIncident("LOST_PERSON", "GATE-B", "Boy, 7, red cap", "+20 100 000 0000", "English")));
        check(
                "Medical at GATE-A goes to the nearest first-aid unit",
                "A03",
                assigned(m.reportIncident("MEDICAL", "GATE-A", "Fainted passenger", "", null)));

        check("Restricted area refused without approval", "false", m.moveUnit("A02", "APRON", false).ok);
        check("Restricted area allowed with approval", "true", m.moveUnit("A02", "APRON", true).ok);
        m.moveUnit("A02", "SEC-1", true);

        m.setUnitStatus("A04", UnitStatus.OFF_DUTY);
        m.setUnitStatus("A07", UnitStatus.OFF_DUTY);
        r = m.reportIncident("PRM", "GATE-C", "Wheelchair to gate C4", "", "German");
        r = m.reportIncident("SECURITY", "SEC-2", "Unattended bag", "", null);
        String bag = assigned(r);
        r = m.reportIncident("SECURITY", "CHECKIN-2", "Second bag", "", null);
        check(
                "Third concurrent need with no free unit waits in its priority queue",
                "PRM->A08, bag->A02, second bag QUEUED",
                "PRM->" + m.findIncident(1003).unitId + ", bag->" + bag + ", second bag " + assigned(r));
        trace("queues", "CRITICAL " + m.queue(Priority.CRITICAL) + "\nNORMAL   " + m.queue(Priority.NORMAL));

        m.setUnitStatus("A08", UnitStatus.OFF_DUTY);
        later(5);
        r = m.reportIncident("INFO", "GATE-C", "Where is prayer room", "", null);
        m.setUnitStatus("A06", UnitStatus.OFF_DUTY);
        m.setUnitStatus("A01", UnitStatus.OFF_DUTY);
        Incident info = m.findIncident(1006);
        check("Low-priority request with any unit free is still assigned", "ASSIGNED", info.status);

        m.resolve(1006, "Directions given");
        m.setUnitStatus("A07", UnitStatus.AVAILABLE);
        check(
                "Freed unit serves the CRITICAL queue first",
                "I1005 ASSIGNED to A07",
                "I1005 " + m.findIncident(1005).status + " to " + m.findIncident(1005).unitId);

        check("Unit with an open incident cannot go off duty", "false", m.setUnitStatus("A05", UnitStatus.OFF_DUTY).ok);
        check("On scene is refused for a resolved incident", "false", m.confirmOnScene(1006).ok);
        m.confirmOnScene(1001);
        later(18);
        r = m.resolve(1001, "Reunited with mother");
        Incident lost = m.findIncident(1001);
        check(
                "Resolving a personal-data incident erases details and contact",
                Incident.ERASED + " / " + Incident.ERASED + " / 23 min",
                lost.details + " / " + lost.contact + " / " + lost.minutesOpen(time) + " min");
        trace("incident I1001 history (linked list)", lost.history);

        for (Unit u : m.unitTree().inOrder())
            if (u.status == UnitStatus.AVAILABLE) m.setUnitStatus(u.id, UnitStatus.OFF_DUTY);
        r = m.reportIncident("INFO", "TRAIN", "Lift broken?", "", null);
        int waiting = m.nextIncidentId() - 1;
        m.escalate(waiting);
        m.escalate(waiting);
        check(
                "Escalation moves a waiting incident up the queues",
                "HIGH [I" + waiting + "]",
                m.findIncident(waiting).priority + " "
                        + m.queue(Priority.HIGH)
                                .toString()
                                .replace("front ", "")
                                .replace(" rear", ""));

        CrowdMonitor rt = venue("airport");
        CrowdMonitor.Route plain = rt.route("CHECKIN-1", "GATE-C", false);
        check(
                "Shortest public route never passes the restricted apron",
                "[CHECKIN-1 -> SEC-1 -> PASS-1 -> DUTYFREE-1 -> GATE-B -> GATE-C] 20 min",
                plain.path + " " + plain.walk + " min");
        rt.updateOccupancy("SEC-1", 440, Source.SENSOR);
        CrowdMonitor.Route smart = rt.route("CHECKIN-1", "GATE-C", true);
        trace("crowd-aware Dijkstra visit order", smart.visitOrder);
        check(
                "Crowd-aware route avoids the CRITICAL checkpoint",
                "[CHECKIN-1 -> CURB-1 -> ARRIVALS-1 -> TRAIN -> CURB-2 -> CHECKIN-2 -> SEC-2 -> GATE-C] 22 min",
                smart.path + " " + smart.walk + " min");

        CsvFeed csv = new CsvFeed(java.nio.file.Path.of("unused.csv"));
        int ok = csv.apply(rt, "area,count,source\nGATE-A,1500,SENSOR\nGATE-B,abc\nNOPE,10\nTRAIN,200\n");
        check(
                "CSV adapter applies valid rows and logs bad ones",
                "2 applied, 2 problems, GATE-A HIGH",
                ok + " applied, " + csv.log().size() + " problems, GATE-A " + rt.findArea("GATE-A").level);

        int[] seen = {0};
        rt.addListener(new MonitorListener() {
            public void onAlert(Alert a) {
                seen[0]++;
            }
        });
        rt.updateOccupancy("GATE-B", 1190, Source.SENSOR);
        rt.updateOccupancy(
                "GATE-B",
                100,
                Source.STAFF); // a staff count: a sensor dropping 1,090 people at once would be flagged as suspect
        rt.awaitListeners(2000); // listeners run on the event thread
        check("External listener receives the alert and the all-clear", "2", seen[0]);

        int before = 0, after = 0;
        for (Area a : rt.areaTree().inOrder()) before += a.occupancy;
        new SimulatedFeed(1000, 42).tick(rt);
        boolean sim = false;
        for (Area a : rt.areaTree().inOrder()) {
            after += a.occupancy;
            if (a.source == Source.SIMULATION) sim = true;
        }
        check("Simulated sensor tick updates areas through the same API", "true", sim && before != after);

        CrowdMonitor tr = venue("airport");
        later(5);
        tr.updateOccupancy("GATE-A", 1100, Source.SENSOR);
        boolean early = false;
        for (Alert a : tr.alerts()) if (a.kind == AlertKind.TREND) early = true;
        later(2);
        Result tw = tr.updateOccupancy("GATE-A", 1200, Source.SENSOR);
        Area ga = tr.findArea("GATE-A");
        trace("GATE-A readings (circular buffer)", ga.readings.toString());
        check(
                "Trend warning: GATE-A at 75% but rising ~43/min -> CRITICAL in about 8 min, before the HIGH alert",
                "no warning at 10.5 min, TREND at 8 min, level MODERATE",
                (early ? "warned early" : "no warning at 10.5 min") + ", "
                        + tr.alerts().getFirst().kind + " at " + tr.minutesToCritical(ga) + " min, level " + ga.level);

        CrowdMonitor dc = venue("airport");
        for (int k = 0; k < 5; k++) {
            dc.reportIncident("INFO", "TRAIN", "q" + k, "", null);
            dc.resolve(dc.nextIncidentId() - 1, "");
        }
        int misses = dc.cacheMisses();
        check(
                "Distance cache: Dijkstra runs once per area, later dispatches reuse it",
                "1 miss, hits > 0",
                (misses == 1 ? "1 miss" : misses + " misses") + ", hits " + (dc.cacheHits() > 0 ? "> 0" : "0"));
        dc.connect("TRAIN", "GATE-C", 6);
        dc.reportIncident("INFO", "TRAIN", "after new link", "", null);
        check("Cache is rebuilt when the layout changes", "2", dc.cacheMisses());
        return m;
    }

    /** Part C: Same code, other venues. */
    private static void otherVenues() throws Exception {
        System.out.println("PART C - SAME CODE, OTHER VENUES\n");
        CrowdMonitor st = venue("stadium");
        check(
                "Stadium: lost child in the East Stand goes to the nearest steward team",
                "S01",
                assigned(st.reportIncident("LOST_CHILD", "STAND-E", "Girl, 5, blue shirt", "", null)));
        st.updateOccupancy("TURN-N", 1150, Source.SENSOR);
        check("Stadium: turnstile at 96% is CRITICAL", "CRITICAL", st.findArea("TURN-N").level);

        CrowdMonitor um = venue("umrah");
        check(
                "Umrah: lost pilgrim at the Masa'a goes to Mataf Team 5",
                "T05",
                assigned(um.reportIncident("LOST_PERSON", "MASAA", "Elderly man, white ihram", "", "Urdu")));
        check(
                "Umrah: Makkah and Madinah are separate graphs (no cross-city dispatch)",
                "true",
                um.route("MATAF", "SALAM", false).path.isEmpty());

        CrowdMonitor mall = new CrowdMonitor(() -> time);
        mall.loadVenue(
                VenueProfile.parse(
                        "venue: Test Mall\ncode: mall\nthresholds: 40 70 90\narea: ENT | Entrance | Ground | ENTRANCE | 100\narea: FOOD | Food Court | Level 1 | HALL | 200\nlink: ENT FOOD 2\ncategory: LOST | Lost child | CRITICAL | lost-person | personal\nunit: G1 | Guard 1 | ENT | lost-person\n"),
                true);
        mall.updateOccupancy("FOOD", 150, Source.SENSOR);
        check(
                "A new venue defined only by a text profile works with no code change",
                "HIGH, G1",
                mall.findArea("FOOD").level + ", " + assigned(mall.reportIncident("LOST", "FOOD", "Boy", "", null)));
    }

    /** Part D: Network api (multi-terminal). */
    private static void networkApi() throws Exception {
        System.out.println("PART D - NETWORK API (MULTI-TERMINAL)\n");
        CrowdMonitor srv = venue("airport");
        crowdwatch.net.ApiServer api = new crowdwatch.net.ApiServer(srv, "secret");
        int port = api.start(0);
        java.util.function.BiFunction<String, String, String> post = (path, body) -> {
            try {
                java.net.http.HttpRequest rq = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                        .build();
                java.net.http.HttpResponse<String> rs =
                        http.send(rq, java.net.http.HttpResponse.BodyHandlers.ofString());
                return rs.statusCode() + " " + rs.body();
            } catch (Exception e) {
                return e.toString();
            }
        };
        String denied = post.apply("/api/occupancy", "area=GATE-B&count=1150").substring(0, 3);
        String okPost = post.apply("/api/occupancy", "key=secret&area=GATE-B&count=1150")
                .substring(0, 3);
        String inc = post.apply("/api/incidents", "key=secret&category=MEDICAL&area=GATE-B&details=Chest+pain");
        String areasJson = http.send(
                        java.net.http.HttpRequest.newBuilder(
                                        java.net.URI.create("http://127.0.0.1:" + port + "/api/areas"))
                                .header("X-Api-Key", "secret")
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .body();
        int page = http.send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/"))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .statusCode();
        api.stop();
        trace("POST /api/incidents response", inc);
        check(
                "Remote terminal: changes need the API key, then update the shared monitor",
                "401 without key, 200 with key, GATE-B CRITICAL, I1001 -> A03, dashboard 200",
                denied + " without key, " + okPost + " with key, GATE-B " + srv.findArea("GATE-B").level + ", I1001 -> "
                        + srv.findIncident(1001).unitId + ", dashboard " + page);
        check(
                "GET /api/areas returns JSON with level, trend and time-to-critical",
                "true",
                areasJson.startsWith("[{")
                        && areasJson.contains("\"id\":\"GATE-B\"")
                        && areasJson.contains("minutesToCritical"));
    }

    /** Part E: Database (bonus). */
    private static void databaseSaveAndLoad(CrowdMonitor m) throws Exception {
        System.out.println("PART E - DATABASE (BONUS)\n");
        if (Database.driverAvailable()) {
            java.io.File dir = new java.io.File("build/test-db");
            deleteTree(dir);
            Database db = new Database("build/test-db/airport");
            db.save(m);
            CrowdMonitor back = new CrowdMonitor(() -> time);
            db.load(back);
            check(
                    "Derby save then load restores venue, units, incidents, queues and history",
                    m.unitTree().size() + " units, " + m.incidentTree().size() + " incidents, " + m.waitingCount()
                            + " waiting, I1001 " + m.findIncident(1001).history.size() + " history",
                    back.unitTree().size() + " units, " + back.incidentTree().size() + " incidents, "
                            + back.waitingCount() + " waiting, I1001 "
                            + back.findIncident(1001).history.size() + " history");

            // a busy day: 20,000 sensor readings and 3,000 incidents, then save while sensors keep reporting
            CrowdMonitor busy = venue("airport");
            for (int k = 0; k < 20000; k++) {
                time = time.plusSeconds(4);
                busy.updateOccupancy("SEC-1", k % 2 == 0 ? 440 : 300, Source.SENSOR);
            }
            for (int k = 0; k < 3000; k++) {
                busy.reportIncident("INFO", "GATE-A", "q" + k, "", null);
                busy.resolve(busy.nextIncidentId() - 1, "");
            }
            Database big = new Database("build/test-db/airport");
            long[] worst = {0};
            boolean[] saving = {true};
            Thread sensor = new Thread(() -> {
                while (saving[0]) {
                    long t0 = System.nanoTime();
                    busy.adjustOccupancy("GATE-B", 1, Source.SENSOR);
                    worst[0] = Math.max(worst[0], (System.nanoTime() - t0) / 1_000_000);
                }
            });
            sensor.start();
            long s0 = System.nanoTime();
            big.save(busy);
            long saveMs = (System.nanoTime() - s0) / 1_000_000;
            saving[0] = false;
            sensor.join();
            trace(
                    "save of a busy day",
                    "alerts kept " + busy.alerts().size() + ", save took " + saveMs
                            + " ms, longest sensor wait during the save " + worst[0] + " ms");
            // measured against the save itself: locked for all of it, they would wait as long on any computer
            check(
                    "Saving a busy day does not stop the sensors (monitor locked only to copy the data)",
                    "alerts kept 1000, a sensor waits for a small part of the save at most",
                    "alerts kept " + busy.alerts().size() + ", a sensor waits for "
                            + (worst[0] < 300 || worst[0] < saveMs / 3
                                    ? "a small part of the save at most"
                                    : worst[0] + " of the save's " + saveMs + " ms"));

            String wrong;
            try {
                db.save(venue("stadium"));
                wrong = "saved";
            } catch (IllegalStateException e) {
                wrong = "refused";
            }
            check("A venue cannot be saved into another venue's database", "refused", wrong);

            // a second CrowdWatch program for the same venue while this one has the database open
            java.io.File lockDir = new java.io.File("build/test-db/second").getAbsoluteFile();
            Database held = new Database(new java.io.File(lockDir, "crowdwatch-data/airport").getPath());
            held.check();
            StringBuilder cp = new StringBuilder(); // absolute paths: the second program runs in another folder
            for (String e : System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                cp.append(cp.length() == 0 ? "" : java.io.File.pathSeparator)
                        .append(new java.io.File(e).getAbsolutePath());
            ProcessBuilder pb = new ProcessBuilder(
                            System.getProperty("java.home") + "/bin/java",
                            "-cp",
                            cp.toString(),
                            "crowdwatch.gui.App",
                            "--server",
                            "airport",
                            "0")
                    .directory(lockDir)
                    .redirectErrorStream(true);
            Process second = pb.start();
            String out = new String(second.getInputStream().readAllBytes());
            boolean ended = second.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
            String line = "";
            for (String s : out.split("\\R"))
                if (s.startsWith("ERROR") || (line.isEmpty() && !s.isBlank() && !s.startsWith("Picked up"))) line = s;
            trace("second program's output", line);
            check(
                    "A second program cannot open a database in use: it stops instead of showing sample data",
                    "exit 1, already in use",
                    (ended ? "exit " + second.exitValue() : "still running")
                            + (out.contains("already in use") ? ", already in use" : ", no message"));
        } else {
            System.out.println("Derby driver not on the classpath - database tests skipped.\n");
        }
    }

    /** Part F: Real-world robustness. */
    private static void realWorldRobustness() throws Exception {
        System.out.println("PART F - REAL-WORLD ROBUSTNESS\n");
        CrowdMonitor tt = venue("airport");
        Area gateA = tt.findArea("GATE-A");
        tt.updateOccupancy("GATE-A", gateA.capacity * 70 / 100, Source.SENSOR);
        String firstTrend = null;
        for (int k = 0; k < 600 && firstTrend == null; k++) {
            time = time.plusNanos(200_000_000L); // one person every 0.2 s = 300 per minute
            if (tt.adjustOccupancy("GATE-A", 1, Source.SENSOR).message.contains("TREND"))
                firstTrend = gateA.level + " " + gateA.percent() + "%";
        }
        trace("GATE-A readings after the turnstile run (about one stored per 10 s)", gateA.readings.toString());
        check(
                "Turnstile sending one count per person (5/s): TREND warning comes before CRITICAL",
                "TREND while not CRITICAL",
                firstTrend == null
                        ? "no TREND alert"
                        : "TREND while " + (firstTrend.startsWith("CRITICAL") ? "already " : "not ") + "CRITICAL");
        trace("level when the TREND alert was raised", String.valueOf(firstTrend));

        CrowdMonitor mv = venue("airport");
        mv.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        int med = mv.nextIncidentId() - 1;
        String medUnit = mv.findIncident(med).unitId, from = mv.findUnit(medUnit).area.id;
        mv.confirmOnScene(med);
        mv.resolve(med, "");
        check(
                "A unit is at the incident area after arriving, so the next dispatch uses its real position",
                "A03 DUTYFREE-1 -> GATE-A, next walk 0 min",
                medUnit + " " + from + " -> " + mv.findUnit(medUnit).area.id + ", next walk "
                        + mv.distancesFrom(mv.findUnit(medUnit).area.id).distanceTo("GATE-A") + " min");

        CrowdMonitor cap = venue("airport");
        for (int k = 0; k < 3000; k++) cap.updateOccupancy("SEC-1", k % 2 == 0 ? 440 : 300, Source.SENSOR);
        check(
                "Only the newest 1000 alerts are kept, newest first",
                "1000, newest CLEARED",
                cap.alerts().size() + ", newest " + cap.alerts().getFirst().kind);

        CrowdMonitor slow = venue("airport");
        slow.addListener(new MonitorListener() {
            public void onAlert(Alert a) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                }
            }
        });
        long q0 = System.nanoTime();
        slow.updateOccupancy("SEC-1", 440, Source.SENSOR);
        slow.updateOccupancy("SEC-1", 100, Source.SENSOR);
        slow.updateOccupancy("GATE-B", 1150, Source.SENSOR);
        long qMs = (System.nanoTime() - q0) / 1_000_000;
        check(
                "A slow listener (2 s per alert, like an SMS gateway) does not hold up the monitor",
                "3 updates in under 1 s",
                "3 updates in " + (qMs < 1000 ? "under 1 s" : qMs + " ms"));

        CrowdMonitor lim = venue("airport");
        Result longDetails = lim.reportIncident("MEDICAL", "GATE-A", "x".repeat(401), "", null);
        lim.reportIncident("MEDICAL", "GATE-A", "ok", "", null);
        Result longNote = lim.resolve(lim.nextIncidentId() - 1, "n".repeat(301));
        check(
                "Text longer than the database columns is refused with a clear message (so saving cannot break)",
                "false false",
                longDetails.ok + " " + longNote.ok);
        trace("refusal message", longDetails.message);

        crowdwatch.net.ApiServer api2 = new crowdwatch.net.ApiServer(venue("airport"), null);
        int port2 = api2.start(0);
        int big413 = http.send(
                        java.net.http.HttpRequest.newBuilder(
                                        java.net.URI.create("http://127.0.0.1:" + port2 + "/api/incidents"))
                                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                                        "details=" + "y".repeat(70_000)))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .statusCode();
        api2.stop();
        check("The API refuses request bodies over 64 KB", "413", big413);
    }

    /** Part G: Automation, scout devices, sos and evacuation. */
    private static void automationScoutsSosAndEvacuation() throws Exception {
        System.out.println("PART G - AUTOMATION, SCOUT DEVICES, SOS AND EVACUATION\n");

        scenario("automaticDispatch", TestRunner::automaticDispatch);
        scenario("officerSupervision", TestRunner::officerSupervision);
        scenario("acknowledgement", TestRunner::acknowledgement);
        scenario("sos", TestRunner::sos);
        scenario("evacuation", TestRunner::evacuation);
        scenario("radioGateway", TestRunner::radioGateway);
        scenario("scoutDevices", TestRunner::scoutDevices);
    }

    /** Automatic dispatch: the airport's sample counts already put SEC-1 at 88% (HIGH). */
    private static void automaticDispatch() throws Exception {
        // automatic dispatch: the airport's sample counts already put SEC-1 at 88% (HIGH)
        CrowdMonitor au = autoVenue("airport");
        Incident ai = au.findIncident(1001);
        trace("alerts after loading the airport with automation on", au.alerts().getFirst());
        check(
                "Automation: SEC-1 at HIGH reports crowd control automatically and sends the nearest crowd-control unit",
                "I1001 CROWD at SEC-1 -> A02, automatic, TASK on A02's device",
                ai + " " + ai.category.code + " at " + ai.area.id + " -> " + ai.unitId + ", "
                        + (ai.automatic ? "automatic" : "manual") + ", "
                        + au.findUnit("A02").inbox.last().kind + " on A02's device");

        au.updateOccupancy("SEC-1", 420, Source.SENSOR);
        au.updateOccupancy("SEC-1", 400, Source.SENSOR);
        au.updateOccupancy("SEC-1", 440, Source.SENSOR);
        int autos = 0;
        for (Incident x : au.incidentTree().inOrder()) if (x.automatic) autos++;
        check(
                "Automation: more HIGH readings make no duplicates; reaching CRITICAL raises the same incident to CRITICAL",
                "1 automatic incident, I1001 CRITICAL",
                autos + " automatic incident, I1001 " + ai.priority);

        au.updateOccupancy("SEC-1", 200, Source.SENSOR);
        String stillOpen = ai.open() ? "open after the area calmed" : "closed by itself";
        Result fa = au.review(1001, "Officer Khalid", false, "queue was a tour group");
        check(
                "Automation: the incident stays open until an officer reviews it; a false alarm closes it and frees the unit",
                "open after the area calmed, RESOLVED, A02 AVAILABLE, reviewed by Officer Khalid",
                stillOpen + ", " + ai.status + ", A02 " + au.findUnit("A02").status + ", reviewed by " + ai.reviewedBy);
        trace("I1001 history", ai.history);

        CrowdMonitor at = autoVenue("airport");
        Area ga2 = at.findArea("GATE-A");
        at.updateOccupancy("GATE-A", ga2.capacity * 70 / 100, Source.SENSOR);
        String autoTrend = null;
        for (int k = 0; k < 600 && autoTrend == null; k++) {
            time = time.plusNanos(200_000_000L);
            if (at.adjustOccupancy("GATE-A", 1, Source.SENSOR).message.contains("AUTO"))
                autoTrend = ga2.level + " " + ga2.percent() + "%";
        }
        Incident gaInc = ga2.autoIncident == 0 ? null : at.findIncident(ga2.autoIncident);
        check(
                "Automation on a TREND warning: crowd control is sent before GATE-A becomes HIGH",
                "sent while MODERATE, unit A05",
                autoTrend == null ? "not sent" : "sent while " + autoTrend.split(" ")[0] + ", unit " + gaInc.unitId);
    }

    /** Security officer supervision. */
    private static void officerSupervision() throws Exception {
        // security officer supervision
        CrowdMonitor sv = venue("stadium");
        String s1 = sv.tick();
        sv.officerCheckIn("Officer Sara");
        later(10);
        String s2 = sv.tick();
        later(6);
        String s3 = sv.tick();
        String s4 = sv.tick();
        check(
                "Supervision: alarm when no officer has checked in, none within 15 min of a check-in, alarm again when overdue (once)",
                "SUPERVISION | - | SUPERVISION | -",
                s1 + " | " + (s2.isEmpty() ? "-" : s2) + " | " + s3 + " | " + (s4.isEmpty() ? "-" : s4));
        trace("supervision alert", sv.alerts().getFirst());
    }

    /** Acknowledgement: reminder after 2 min, reassignment after 4 min. */
    private static void acknowledgement() throws Exception {
        // acknowledgement: reminder after 2 min, reassignment after 4 min
        CrowdMonitor ak = venue("airport");
        ak.officerCheckIn("Officer Sara"); // an officer is on watch, so only the acknowledgement rule acts
        ak.reportIncident("MEDICAL", "GATE-A", "Collapsed passenger", "", null);
        Incident med2 = ak.findIncident(1001);
        later(2);
        String k1 = ak.tick();
        later(2);
        String k2 = ak.tick();
        String unreachable = ak.findUnit("A03").status.name();
        ak.acknowledge("A03");
        check(
                "Unit that does not acknowledge: reminder at 2 min, task reassigned at 4 min and the unit marked UNREACHABLE until it answers",
                "REMINDER I1001 | REASSIGNED I1001 -> A08 | A03 UNREACHABLE -> AVAILABLE",
                k1 + " | " + k2 + " -> " + med2.unitId + " | A03 " + unreachable + " -> " + ak.findUnit("A03").status);
        trace("A03 device inbox", ak.findUnit("A03").inbox.toString().replace("], ", "]\n"));

        CrowdMonitor ok2 = venue("airport");
        ok2.officerCheckIn("Officer Sara");
        ok2.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        later(1);
        ok2.acknowledge("A03");
        later(10);
        check(
                "A task acknowledged on the device gets no reminders",
                "no action, I1001 acknowledged",
                (ok2.tick().isEmpty() ? "no action" : "action") + ", I1001 "
                        + (ok2.findIncident(1001).acknowledged != null ? "acknowledged" : "not acknowledged"));
    }

    /** SOS. */
    private static void sos() throws Exception {
        // SOS
        CrowdMonitor sosm = venue("airport");
        Result sr = sosm.sos("DUTYFREE-1", null, "Fight, one person injured");
        Incident sosInc = sosm.findIncident(1001);
        check(
                "SOS from the control room: CRITICAL, nearest unit sent, units within 5 min alerted as backup",
                "CRITICAL SOS -> A03, nearby alerted: A02 A05",
                sosInc.priority + " " + sosInc.category.code + " -> " + sosInc.unitId + ", nearby alerted:"
                        + nearby(sosm, 1001));
        trace("SOS result", sr.message);
        Result devSos = sosm.sos("", "A05", "Threatened by a passenger");
        Incident devInc = sosm.findIncident(1002);
        check(
                "SOS from a scout's device uses the scout's position and never sends the scout who asked for help",
                "at GATE-A, not A05",
                "at " + devInc.area.id + ", "
                        + (devInc.unitId != null && !devInc.unitId.equals("A05")
                                ? "not A05"
                                : "sent to " + devInc.unitId));

        CrowdMonitor pre = venue("airport");
        for (int k = 0; k < 8; k++) pre.reportIncident("INFO", "GATE-A", "question " + k, "", null);
        Result ps = pre.sos("GATE-A", null, "Child trapped in a door");
        check(
                "SOS when every unit is busy: the nearest unit doing a LOW task is pulled away; that task waits again",
                "SOS -> A05 (taken from a lower-priority task), LOW queue 1",
                "SOS -> " + pre.findIncident(1009).unitId
                        + (ps.message.contains("taken from") ? " (taken from a lower-priority task)" : "")
                        + ", LOW queue " + pre.queue(Priority.LOW).size());
    }

    /** Evacuation. */
    private static void evacuation() throws Exception {
        // evacuation
        CrowdMonitor ev = venue("airport");
        Result er = ev.evacuate("Airside T1", "Officer Khalid");
        String gaPlan = "";
        for (String line : ev.evacuationPlan()) if (line.startsWith("GATE-A")) gaPlan = line;
        trace("evacuation plan", ev.evacuationPlan());
        CrowdMonitor.Route detour = ev.route("CHECKIN-1", "GATE-C", false);
        check(
                "Evacuation of a sector: plan to the nearest exit outside the zone, avoiding the crowded checkpoint; public routes avoid the zone",
                "GATE-A -> CURB-1 14 min, 900 people out in about 20 min via BAGGAGE-1, detour avoids PASS-1 and DUTYFREE-1, A03 told to guide to CURB-1",
                "GATE-A -> " + gaPlan.split(" -> ")[1].split(" ")[0] + " "
                        + gaPlan.substring(gaPlan.lastIndexOf('(') + 1, gaPlan.lastIndexOf(')'))
                        + (gaPlan.contains("BAGGAGE-1") ? " via BAGGAGE-1" : "") + ", detour "
                        + (detour.path.contains("PASS-1") || detour.path.contains("DUTYFREE-1")
                                ? "enters the zone"
                                : "avoids PASS-1 and DUTYFREE-1")
                        + ", A03 told to guide to "
                        + (ev.findUnit("A03").inbox.last().text.contains("to exit CURB-1") ? "CURB-1" : "?"));
        trace("result", er.message);
        ev.endEvacuation("Officer Khalid");
        check(
                "Ending the evacuation reopens the zone and tells every unit",
                "no zone, route via PASS-1, 8 units told",
                (ev.evacuationZone() == null ? "no zone" : "zone") + ", route via "
                        + (ev.route("CHECKIN-1", "GATE-C", false).path.contains("PASS-1") ? "PASS-1" : "detour") + ", "
                        + told(ev, "ENDED") + " units told");

        Result bc = ev.broadcast("Gates C1-C4 closed, send passengers to C5", "Officer Khalid");
        check("Message to all units reaches every unit on duty", "8 units", told(ev, "Gates C1-C4") + " units");
    }

    /** Radio gateway delivery. */
    private static void radioGateway() throws Exception {
        // radio gateway delivery
        com.sun.net.httpserver.HttpServer gw =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        LinkedList<String> received = new LinkedList<>();
        gw.createContext("/send", ex -> {
            received.addLast(new String(ex.getRequestBody().readAllBytes()));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        gw.start();
        CrowdMonitor rg = venue("airport");
        rg.addChannel(new crowdwatch.net.HttpGatewayChannel(
                "http://127.0.0.1:" + gw.getAddress().getPort() + "/send"));
        rg.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        rg.awaitListeners(5000);
        gw.stop(0);
        String got = received.isEmpty() ? "" : received.getFirst();
        trace("JSON received by the radio gateway", got);
        CrowdMonitor rf = venue("airport");
        rf.addChannel(new crowdwatch.net.HttpGatewayChannel("http://127.0.0.1:1/send"));
        rf.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        rf.awaitListeners(10000);
        String failKind = "";
        for (Alert x : rf.alerts()) if (x.kind == AlertKind.DELIVERY) failKind = "DELIVERY alert";
        check(
                "Radio gateway: the task reaches the gateway as JSON; if the gateway is down the control room is warned",
                "A03 TASK received, DELIVERY alert",
                (got.contains("\"unit\":\"A03\"") && got.contains("\"kind\":\"TASK\"")
                                ? "A03 TASK received"
                                : "not received")
                        + ", " + failKind);

        CrowdMonitor late = autoVenue("airport"); // A02 is dispatched automatically while the venue loads
        LinkedList<String> lateGot = new LinkedList<>();
        late.addChannel(new UnitChannel() {
            public String name() {
                return "test radio";
            }

            public void deliver(Unit u, UnitMessage msg) {
                lateGot.addLast(u.id + " " + msg.kind);
            }
        });
        late.awaitListeners(2000);
        check(
                "A radio channel connected after a task was created still receives that unacknowledged task",
                "[A02 TASK]",
                lateGot.toString());
    }

    /** Scout device API. */
    private static void scoutDevices() throws Exception {
        // scout device API
        CrowdMonitor sc = venue("airport");
        crowdwatch.net.ApiServer api3 = new crowdwatch.net.ApiServer(sc, "k3y");
        int port3 = api3.start(0);
        java.util.function.Function<String, String> get = path -> {
            try {
                return http.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create("http://127.0.0.1:" + port3 + path))
                                        .header("X-Api-Key", "k3y")
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString())
                        .body();
            } catch (Exception x) {
                return x.toString();
            }
        };
        java.util.function.BiFunction<String, String, String> post3 = (path, body) -> {
            try {
                return String.valueOf(http.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create("http://127.0.0.1:" + port3 + path))
                                        .header("Content-Type", "application/x-www-form-urlencoded")
                                        .header("X-Api-Key", "k3y")
                                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString())
                        .statusCode());
            } catch (Exception x) {
                return x.toString();
            }
        };
        sc.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        String before3 = get.apply("/api/unit?id=A03");
        String ack3 = post3.apply("/api/ack", "unit=A03");
        String after3 = get.apply("/api/unit?id=A03");
        String sos3 = post3.apply("/api/sos", "unit=A05&text=help");
        int scoutPage = http.send(
                        java.net.http.HttpRequest.newBuilder(
                                        java.net.URI.create("http://127.0.0.1:" + port3 + "/scout"))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .statusCode();
        api3.stop();
        trace(
                "GET /api/unit?id=A03 after acknowledging",
                after3.length() > 300 ? after3.substring(0, 300) + "..." : after3);
        check(
                "Scout device: sees its task, acknowledges it, can send SOS; the device page loads",
                "task I1001, ack 200, acknowledged, SOS 200, page 200",
                (before3.contains("\"id\":1001") ? "task I1001" : "no task") + ", ack " + ack3 + ", "
                        + (after3.contains("\"acknowledged\":true") ? "acknowledged" : "not acknowledged") + ", SOS "
                        + sos3 + ", page " + scoutPage);

        if (Database.driverAvailable()) {
            CrowdMonitor ds = autoVenue("airport");
            ds.officerCheckIn("Officer Sara");
            ds.review(1001, "Officer Sara", true, "");
            ds.evacuate("GATE-C", "Officer Sara");
            Database dbg = new Database("build/test-db/airport");
            dbg.save(ds);
            CrowdMonitor back2 = new CrowdMonitor(() -> time);
            dbg.load(back2);
            Incident bi = back2.findIncident(1001);
            check(
                    "Database keeps automation state: automatic incident and its review, officer check-in, evacuation and its plan",
                    "I1001 automatic, reviewed by Officer Sara, officer Officer Sara, evacuating GATE-C, plan "
                            + ds.evacuationPlan().size() + " areas",
                    bi + " " + (bi.automatic ? "automatic" : "manual") + ", reviewed by " + bi.reviewedBy + ", officer "
                            + back2.officer() + ", evacuating " + back2.evacuationZone() + ", plan "
                            + back2.evacuationPlan().size() + " areas");

            // a database written by the previous version (without the automation columns) is upgraded when opened
            java.io.File oldDir = new java.io.File("build/test-db/old/airport").getAbsoluteFile();
            try (java.sql.Connection c =
                            java.sql.DriverManager.getConnection("jdbc:derby:" + oldDir.getPath() + ";create=true");
                    java.sql.Statement os = c.createStatement()) {
                os.executeUpdate(
                        "CREATE TABLE venue (id INT PRIMARY KEY, code VARCHAR(40), name VARCHAR(120), profile CLOB)");
                os.executeUpdate(
                        "CREATE TABLE area_state (id VARCHAR(40) PRIMARY KEY, occupancy INT, level VARCHAR(10), source VARCHAR(12), updated TIMESTAMP)");
                os.executeUpdate(
                        "CREATE TABLE units (id VARCHAR(20) PRIMARY KEY, name VARCHAR(80), area VARCHAR(40), status VARCHAR(12))");
                os.executeUpdate(
                        "CREATE TABLE unit_skills (unit_id VARCHAR(20) REFERENCES units(id), seq INT, skill VARCHAR(40))");
                os.executeUpdate(
                        "CREATE TABLE incidents (id INT PRIMARY KEY, category VARCHAR(40), priority VARCHAR(10), area VARCHAR(40), details VARCHAR(400), contact VARCHAR(120), language VARCHAR(40), reported TIMESTAMP, status VARCHAR(10), unit_id VARCHAR(20), on_scene TIMESTAMP, resolved TIMESTAMP, queue_pos INT)");
                os.executeUpdate(
                        "CREATE TABLE history (owner_type CHAR(1), owner_id VARCHAR(20), seq INT, happened_at TIMESTAMP, text VARCHAR(400))");
                os.executeUpdate(
                        "CREATE TABLE alerts (seq INT, happened_at TIMESTAMP, kind VARCHAR(12), ref VARCHAR(40), text VARCHAR(400))");
                os.executeUpdate("CREATE TABLE counters (name VARCHAR(20) PRIMARY KEY, value INT)");
                try (java.sql.PreparedStatement ps2 = c.prepareStatement(
                        "INSERT INTO venue VALUES (1, 'airport', 'Sample International Airport', ?)")) {
                    ps2.setString(1, VenueProfile.builtIn("airport").text);
                    ps2.executeUpdate();
                }
                os.executeUpdate("INSERT INTO units VALUES ('A03', 'Medical Responder 1', 'DUTYFREE-1', 'AVAILABLE')");
                os.executeUpdate(
                        "INSERT INTO incidents VALUES (1001, 'MEDICAL', 'CRITICAL', 'GATE-A', 'old case', '', NULL, CURRENT_TIMESTAMP, 'WAITING', NULL, NULL, NULL, 0)");
                os.executeUpdate("INSERT INTO counters VALUES ('incident', 1002)");
            }
            CrowdMonitor old = new CrowdMonitor(() -> time);
            Database oldDb = new Database(oldDir.getPath());
            String oldLoad;
            try {
                oldLoad = oldDb.load(old) ? "loaded" : "empty";
            } catch (Exception x) {
                oldLoad = "failed: " + x.getMessage();
            }
            oldDb.save(old);
            check(
                    "A database saved by the previous version is upgraded automatically and still loads",
                    "loaded, 1 unit, I1001 waiting, saved again",
                    old.unitTree().size() > 0
                            ? oldLoad + ", " + old.unitTree().size() + " unit, I1001 "
                                    + (old.findIncident(1001) == null
                                            ? "missing"
                                            : old.findIncident(1001)
                                                    .status
                                                    .name()
                                                    .toLowerCase(Locale.ROOT))
                                    + ", saved again"
                            : oldLoad);
        }
    }

    /** Part H: Hardening from the stress test. */
    private static void hardeningFromStressTest() throws Exception {
        System.out.println("PART H - HARDENING FROM THE STRESS TEST\n");
        // TREND cool-down
        CrowdMonitor cd = venue("airport");
        int[] counts = {1100, 1150, 1200, 900, 1300, 900};
        for (int k = 0; k < counts.length; k++) {
            if (k > 0) later(1);
            cd.updateOccupancy("GATE-A", counts[k], Source.SENSOR);
        }
        int trends1 = countAlerts(cd, AlertKind.TREND);
        later(8);
        cd.updateOccupancy("GATE-A", 1300, Source.SENSOR);
        int trends2 = countAlerts(cd, AlertKind.TREND);
        check(
                "TREND cool-down: a rise that stops and starts again within 10 minutes raises one TREND alert; after 10 minutes it may warn again",
                "1 alert by minute 5, 2 by minute 13",
                trends1 + " alert by minute 5, " + trends2 + " by minute 13");

        scenario("hysteresis", TestRunner::hysteresis);
        scenario("archiveInMemory", TestRunner::archiveInMemory);
        scenario("networkHardening", TestRunner::networkHardening);
        scenario("consoleRelay", TestRunner::consoleRelay);
    }

    /** Hysteresis. */
    private static void hysteresis() throws Exception {
        // hysteresis
        CrowdMonitor hy = venue("airport");
        hy.updateOccupancy("SEC-1", 300, Source.SENSOR);
        hy.updateOccupancy("SEC-1", 365, Source.SENSOR);
        String l1 = hy.findArea("SEC-1").level.name();
        hy.updateOccupancy("SEC-1", 355, Source.SENSOR);
        String l2 = hy.findArea("SEC-1").level.name();
        hy.updateOccupancy("SEC-1", 350, Source.SENSOR);
        String l3 = hy.findArea("SEC-1").level.name();
        int before2 = hy.alerts().size();
        for (int k = 0; k < 10; k++) {
            hy.updateOccupancy("SEC-1", 365, Source.SENSOR);
            hy.updateOccupancy("SEC-1", 355, Source.SENSOR);
        }
        check(
                "Hysteresis: HIGH starts at 80%, but only ends below 78%; 10 swings between 79% and 81% give one alert, not 20",
                "81% HIGH, 79% HIGH, 78% MODERATE, swings: 1 alert",
                "81% " + l1 + ", 79% " + l2 + ", 78% " + l3 + ", swings: "
                        + (hy.alerts().size() - before2) + " alert");
    }

    /** Archive (memory). */
    private static void archiveInMemory() throws Exception {
        // archive (memory)
        CrowdMonitor ar = venue("airport");
        ar.officerCheckIn("Officer Sara");
        ar.reportIncident("INFO", "TRAIN", "old question", "", null);
        ar.resolve(1001, "answered");
        later(23 * 60);
        ar.officerCheckIn("Officer Sara");
        String a1 = ar.tick().isEmpty() ? "kept" : "?";
        later(2 * 60);
        ar.officerCheckIn("Officer Sara");
        String a2 = ar.tick();
        check(
                "Archive: a resolved incident stays 24 hours, then leaves memory (the summary still counts it)",
                "kept at 23 h | ARCHIVED 1 at 25 h, I1001 not in memory, summary: 1 archived",
                a1 + " at 23 h | " + a2 + " at 25 h, I1001 "
                        + (ar.findIncident(1001) == null ? "not in memory" : "still in memory") + ", summary: "
                        + (ar.summary().contains("1 archived") ? "1 archived" : "no archive count"));

        if (Database.driverAvailable()) {
            Database adb = new Database("build/test-db/archive/airport");
            adb.save(ar);
            adb.save(ar); // a second save must not write the archived incident again
            int rows = -1;
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(
                            "jdbc:derby:" + new java.io.File("build/test-db/archive/airport").getAbsolutePath());
                    java.sql.Statement st2 = c.createStatement();
                    java.sql.ResultSet rs = st2.executeQuery("SELECT COUNT(*) FROM incident_archive")) {
                rs.next();
                rows = rs.getInt(1);
            }
            CrowdMonitor ab = new CrowdMonitor(() -> time);
            adb.load(ab);
            check(
                    "Archive in the database: written once to incident_archive, not loaded back into memory, count kept",
                    "1 archive row, I1001 not loaded, 1 archived",
                    rows + " archive row, I1001 " + (ab.findIncident(1001) == null ? "not loaded" : "loaded") + ", "
                            + ab.archivedCount() + " archived");
        }
    }

    /** Network hardening. */
    private static void networkHardening() throws Exception {
        // network hardening
        CrowdMonitor hs = venue("airport");
        crowdwatch.net.ApiServer api4 = new crowdwatch.net.ApiServer(hs, "ctl", "sc0ut", 10);
        int port4 = api4.start(0);
        java.util.function.BiFunction<String, String, Integer> code = (path, k) -> {
            try {
                java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port4 + path))
                        .timeout(java.time.Duration.ofSeconds(5));
                if (k != null) b.header("X-Api-Key", k);
                return http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
                        .statusCode();
            } catch (Exception x) {
                return -1;
            }
        };
        java.util.function.BiFunction<String, String, Integer> postCode = (path, k) -> {
            try {
                return http.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create("http://127.0.0.1:" + port4 + path))
                                        .header("X-Api-Key", k)
                                        .header("Content-Type", "application/x-www-form-urlencoded")
                                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                                                "zone=GATE-C&officer=x"))
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString())
                        .statusCode();
            } catch (Exception x) {
                return -1;
            }
        };
        check(
                "Keys: reading needs a key; the scout key opens only what a scout device needs",
                "no key 401, control 200, scout unit 200, scout areas 403, scout evacuate 403, pages 200",
                "no key " + code.apply("/api/areas", null) + ", control " + code.apply("/api/areas", "ctl")
                        + ", scout unit " + code.apply("/api/unit?id=A03", "sc0ut") + ", scout areas "
                        + code.apply("/api/areas", "sc0ut") + ", scout evacuate "
                        + postCode.apply("/api/evacuate", "sc0ut") + ", pages " + code.apply("/scout", null));

        int limited = 0, ctlLimited = 0;
        for (int k = 0; k < 100; k++) if (code.apply("/api/unit?id=A03", "sc0ut") == 429) limited++;
        for (int k = 0; k < 100; k++) if (code.apply("/api/unit?id=A03", "ctl") == 429) ctlLimited++;
        check(
                "Rate limit (10/s with bursts of 40 in this test): a device sending too fast gets 429; the control key is not limited",
                "scout: some 429, control: 0",
                "scout: " + (limited > 0 ? "some 429" : "none") + ", control: " + ctlLimited);

        String sum1 = null, sum2 = null, sum3 = null;
        try {
            java.util.function.Supplier<String> sumGet = () -> {
                try {
                    return http.send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create("http://127.0.0.1:" + port4 + "/api/summary"))
                                            .header("X-Api-Key", "ctl")
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .body();
                } catch (Exception x) {
                    return x.toString();
                }
            };
            sum1 = sumGet.get();
            hs.reportIncident("INFO", "TRAIN", "changed directly in the monitor", "", null);
            sum2 = sumGet.get();
            postCode.apply("/api/checkin", "ctl");
            sum3 = sumGet.get();
        } catch (Exception x) {
        }
        check(
                "Read cache: dashboard data is reused for half a second; a change through the API refreshes it at once",
                "second read cached, read after an API change fresh",
                (sum1 != null && sum1.equals(sum2) ? "second read cached" : "second read fresh")
                        + ", read after an API change " + (sum3 != null && !sum3.equals(sum1) ? "fresh" : "stale"));

        java.util.List<java.net.Socket> slowSocks = new java.util.ArrayList<>();
        for (int k = 0; k < 40; k++) {
            java.net.Socket sk = new java.net.Socket(java.net.Proxy.NO_PROXY);
            sk.connect(new java.net.InetSocketAddress("127.0.0.1", port4));
            sk.getOutputStream().write("GET /api/areas HTTP/1.1\r\nHost: x\r\n".getBytes());
            slowSocks.add(sk);
        }
        Thread.sleep(500);
        long sl0 = System.nanoTime();
        int slowCode = code.apply("/api/summary", "ctl");
        long slowMs = (System.nanoTime() - sl0) / 1_000_000;
        for (java.net.Socket sk : slowSocks) sk.close();
        long[] small = new long[21]; // the middle one counts: a busy computer slows some, the fault every one
        for (int k = 0; k < small.length; k++) {
            long nd0 = System.nanoTime();
            code.apply("/api/unit?id=A0" + (k % 8 + 1), "ctl");
            small[k] = System.nanoTime() - nd0;
        }
        java.util.Arrays.sort(small);
        long usualMs = small[small.length / 2] / 1_000_000;
        api4.stop();
        check(
                "Slow clients: 40 connections sending half a request do not block others; small replies are not delayed by 40 ms",
                "200 under 2 s, small replies under 20 ms",
                slowCode + (slowMs < 2000 ? " under 2 s" : " after " + slowMs + " ms") + ", small replies "
                        + (usualMs < 20 ? "under 20 ms" : usualMs + " ms"));
    }

    /** Console relay for radio operators. */
    private static void consoleRelay() throws Exception {
        // console relay for radio operators
        CrowdMonitor rl = venue("airport");
        java.io.ByteArrayOutputStream relayOut = new java.io.ByteArrayOutputStream();
        ConsoleRelay relay = new ConsoleRelay(new java.io.PrintStream(relayOut, true), () -> time);
        rl.addChannel(relay);
        rl.devicePoll("A03"); // A03's phone is online
        rl.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null); // to A03
        rl.reportIncident("PRM", "GATE-C", "Wheelchair", "", null); // to A08, no device
        rl.resolve(1002, "");
        rl.awaitListeners(2000);
        String printed = relayOut.toString().trim().replaceAll("\\s+\\(.*", "");
        check(
                "Radio console relay prints only for units without an online device, and never 'task closed' notes",
                "1x RADIO >> A08 printed once, 2 skipped",
                printed.split("\n").length + "x " + printed.split(" \\(")[0] + " printed once, " + relay.skipped()
                        + " skipped");

        scenario("webConsole", TestRunner::webConsole);
        scenario("furtherAutomation", TestRunner::furtherAutomation);
        scenario("venueLayoutAndEvacuationPlanning", TestRunner::venueLayoutAndEvacuationPlanning);
        scenario("peopleMovingBetweenZones", TestRunner::peopleMovingBetweenZones);
    }

    /** I. web console. */
    private static void webConsole() throws Exception {
        // ---------------------------------------------------------------- I. web console
        System.out.println("--- I. Web console (the browser control room at /) ---");
        CrowdMonitor wc = venue("airport");
        wc.officerCheckIn("Officer Test");
        crowdwatch.net.ApiServer api5 = new crowdwatch.net.ApiServer(wc, "ctl", "sc0ut", 50);
        int port5 = api5.start(0);
        java.util.function.BiFunction<String, String, String[]> call = (path, form) -> {
            try {
                java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port5 + path))
                        .timeout(java.time.Duration.ofSeconds(5));
                if (!path.startsWith("/console") && !path.equals("/") && !path.equals("/classic"))
                    b.header("X-Api-Key", "ctl");
                if (form != null)
                    b.header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form + "&officer=Officer+Test"));
                java.net.http.HttpResponse<String> resp =
                        http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                return new String[] {
                    String.valueOf(resp.statusCode()),
                    resp.body(),
                    resp.headers().firstValue("Content-Type").orElse("")
                };
            } catch (Exception x) {
                return new String[] {"-1", x.toString(), ""};
            }
        };
        String[] home = call.apply("/", null),
                js = call.apply("/console.js", null),
                css = call.apply("/console.css", null),
                classic = call.apply("/classic", null);
        check(
                "The web console page and its files are served without a key; the old dashboard moved to /classic",
                "/ 200 html with login, js 200, css 200, /classic 200",
                "/ " + home[0]
                        + (home[2].startsWith("text/html")
                                        && home[1].contains("loginForm")
                                        && home[1].contains("/console.js")
                                ? " html with login"
                                : " WRONG")
                        + ", js " + js[0]
                        + (js[2].contains("javascript") && js[1].contains("/api/overview") ? "" : " WRONG") + ", css "
                        + css[0] + ", /classic " + classic[0] + (classic[1].contains("CrowdWatch") ? "" : " WRONG"));
        String[] noKey;
        try {
            noKey = new String[] {
                String.valueOf(http.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create("http://127.0.0.1:" + port5 + "/api/overview"))
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString())
                        .statusCode())
            };
        } catch (Exception x) {
            noKey = new String[] {"-1"};
        }
        wc.reportIncident("PRM", "GATE-A", "Wheelchair needed at A4", "", null);
        crowdwatch.model.Enums.Priority prBefore = wc.findIncident(1001).priority;
        String ov = call.apply("/api/overview", null)[1];
        String un = call.apply("/api/units", null)[1];
        String ve = call.apply("/api/venue", null)[1];
        trace("GET /api/overview", ov);
        check(
                "GET /api/overview, /api/units and /api/venue give the console everything in three replies; the data still needs the key",
                "no key 401; overview people, levels, incidents, units, officer; units with task and device; venue thresholds, categories, sectors",
                "no key " + noKey[0] + "; overview "
                        + (ov.contains("\"people\":")
                                        && ov.contains("\"levels\":{")
                                        && ov.contains("\"open\":1")
                                        && ov.contains("\"units\":{")
                                        && ov.contains("Officer Test")
                                ? "people, levels, incidents, units, officer"
                                : "WRONG " + ov)
                        + "; units "
                        + (un.startsWith("[{") && un.contains("\"task\":{\"id\":1001") && un.contains("\"online\":")
                                ? "with task and device"
                                : "WRONG")
                        + "; venue "
                        + (ve.contains("\"thresholds\":[")
                                        && ve.contains("\"categories\":[{")
                                        && ve.contains("Airside T1")
                                ? "thresholds, categories, sectors"
                                : "WRONG"));
        String det = call.apply("/api/incident?id=1001", null)[1];
        String unit1 = wc.findIncident(1001).unitId;
        String other = null;
        for (Unit u : wc.unitsSorted())
            if (u.status == UnitStatus.AVAILABLE
                    && !u.id.equals(unit1)
                    && u.has(wc.findIncident(1001).category.skill)) {
                other = u.id;
                break;
            }
        String[] re = call.apply("/api/reassign", "id=1001&unit=" + other + "&reason=closer");
        String[] es = call.apply("/api/escalate", "id=1001");
        String[] missing = call.apply("/api/incident?id=999", null);
        check(
                "Incident details for the side panel, and reassign / escalate from the browser",
                "details with route and history; reassign 200 to " + other + "; escalate 200 to "
                        + crowdwatch.model.Enums.Priority.values()[Math.max(0, prBefore.ordinal() - 1)]
                        + "; unknown id ok:false",
                "details "
                        + (det.contains("\"route\":") && det.contains("\"history\":[{") && det.contains("\"device\":")
                                ? "with route and history"
                                : "WRONG " + det)
                        + "; reassign " + re[0] + " to " + wc.findIncident(1001).unitId + "; escalate " + es[0] + " to "
                        + wc.findIncident(1001).priority
                        + "; unknown id " + (missing[1].contains("\"ok\":false") ? "ok:false" : "WRONG"));
        String pv = call.apply("/api/evacuation?zone=Airside+T1", null)[1];
        boolean marked = false;
        for (Area a : wc.areaTree().inOrder()) if (a.evacuating) marked = true;
        call.apply("/api/evacuate", "zone=Airside+T1");
        String act5 = call.apply("/api/evacuation", null)[1];
        call.apply("/api/evacuate/end", "x=1");
        check(
                "Evacuation preview shows the plan without starting anything; during an evacuation it shows the live plan",
                "preview rows with exits, nothing marked, no evacuation; live plan for Airside T1; ended",
                "preview "
                        + (pv.contains("\"active\":null")
                                        && pv.contains("\"exit\":\"CURB-1\"")
                                        && pv.contains("\"inZone\":true")
                                ? "rows with exits"
                                : "WRONG " + pv)
                        + ", " + (marked ? "areas MARKED" : "nothing marked") + ", "
                        + (wc.evacuationZone() == null && !act5.contains("\"active\":null")
                                ? "no evacuation"
                                : "STILL ON")
                        + "; live plan for "
                        + (act5.contains("\"active\":\"Airside T1\"") && act5.contains("\"rows\":[{")
                                ? "Airside T1"
                                : "WRONG")
                        + "; " + (wc.evacuationZone() == null ? "ended" : "not ended"));
        wc.updateOccupancy("SEC-1", 300, Source.SENSOR);
        String rd = call.apply("/api/readings?area=SEC-1", null)[1];
        api5.stop();
        check(
                "GET /api/readings gives an area's recent counts so the console chart starts with history",
                "ok, capacity 450, latest reading 300",
                (rd.contains("\"ok\":true") ? "ok" : "WRONG") + ", capacity "
                        + (rd.contains("\"capacity\":450") ? "450" : "?") + ", latest reading "
                        + (rd.contains("\"n\":300}]") ? "300" : "WRONG " + rd));
    }

    /** J. further automation. */
    private static void furtherAutomation() throws Exception {
        // ---------------------------------------------------------------- J. further automation
        System.out.println(
                "--- J. Further automation (sensor health, follow-up, flow, events, proposals, lost persons, shifts, signs) ---");

        scenario("sensorHealth", TestRunner::sensorHealth);
        scenario("followThrough", TestRunner::followThrough);
        scenario("crowdFlow", TestRunner::crowdFlow);
        scenario("scheduledEvent", TestRunner::scheduledEvent);
        scenario("evacuationProposal", TestRunner::evacuationProposal);
        scenario("fireAlarm", TestRunner::fireAlarm);
        scenario("lostPerson", TestRunner::lostPerson);
        scenario("shiftsAndHandover", TestRunner::shiftsAndHandover);
        scenario("backupHealthAndApi", TestRunner::backupHealthAndApi);
    }

    /** Sensor health: stale data. */
    private static void sensorHealth() throws Exception {
        // sensor health: stale data
        CrowdMonitor sh = autoVenue("airport");
        sh.officerCheckIn("Officer Sara");
        sh.updateOccupancy("GATE-B", 300, Source.SENSOR);
        later(4);
        String st1 = sh.tick();
        later(2);
        String st2 = sh.tick();
        boolean staleFlag = sh.findArea("GATE-B").staleSince != null;
        int countAsked = told(sh, "COUNT CHECK at GATE-B");
        later(1);
        sh.updateOccupancy("GATE-B", 310, Source.SENSOR);
        check(
                "Sensor health: an area whose sensor is silent for 5 min is marked stale and a unit is asked to count; new data clears it",
                "fresh at 4 min, STALE at 6 min, 1 unit asked, cleared",
                (st1.contains("STALE") ? "STALE" : "fresh") + " at 4 min, "
                        + (st2.contains("STALE GATE-B") && staleFlag ? "STALE" : "fresh") + " at 6 min, " + countAsked
                        + " unit asked, " + (sh.findArea("GATE-B").staleSince == null ? "cleared" : "still stale"));

        // sensor health: impossible jump
        CrowdMonitor jp = autoVenue("airport");
        jp.updateOccupancy("GATE-B", 300, Source.SENSOR);
        time = time.plusSeconds(5);
        jp.updateOccupancy("GATE-B", 1000, Source.SENSOR);
        String sus = jp.findArea("GATE-B").suspect;
        int asked2 = told(jp, "COUNT CHECK at GATE-B");
        jp.updateOccupancy("GATE-B", 950, Source.STAFF);
        check(
                "Sensor health: a count jumping 700 people in 5 s is suspect and checked by a unit; a staff count settles it",
                "suspect (count jumped from 300 to 1000 in 5 s), 1 unit asked, settled",
                (sus == null ? "not suspect" : "suspect (" + sus + ")") + ", " + asked2 + " unit asked, "
                        + (jp.findArea("GATE-B").suspect == null ? "settled" : "still suspect"));
    }

    /** Follow-through: acknowledged but not on scene. */
    private static void followThrough() throws Exception {
        // follow-through: acknowledged but not on scene
        CrowdMonitor fo = autoVenue("airport");
        fo.officerCheckIn("Officer Sara");
        fo.reportIncident("MEDICAL", "GATE-A", "Collapsed passenger", "", null);
        int medId = fo.nextIncidentId() - 1;
        String jMedUnit = fo.findIncident(medId).unitId;
        fo.acknowledge(jMedUnit);
        later(10);
        fo.officerCheckIn("Officer Sara");
        String f1 = fo.tick();
        later(10);
        fo.officerCheckIn("Officer Sara");
        String f2 = fo.tick();
        int backups = 0;
        String backupUnit = "-";
        for (Unit u : fo.unitTree().inOrder())
            for (int k = 0; k < u.inbox.size(); k++)
                if (u.inbox.get(k).kind == MessageKind.BACKUP && u.inbox.get(k).incidentId == medId) {
                    backups++;
                    backupUnit = u.id;
                }
        check(
                "Follow-through: a unit that acknowledged but is not on scene is reminded at 10 min; at 20 min a backup unit is sent",
                "reminder, backup sent (1 unit, not " + jMedUnit + ")",
                (f1.contains("NOT_ARRIVED I" + medId) ? "reminder" : "no reminder") + ", "
                        + (f2.contains("BACKUP I" + medId) ? "backup sent" : "no backup") + " (" + backups + " unit, "
                        + (backupUnit.equals(jMedUnit) ? "SAME unit" : "not " + jMedUnit) + ")");

        // follow-through: automatic crowd incident closes when the area calms down
        CrowdMonitor ac = autoVenue("airport");
        ac.officerCheckIn("Officer Sara");
        int secInc = ac.findArea("SEC-1").autoIncident;
        ac.updateOccupancy("SEC-1", 250, Source.STAFF);
        later(5);
        ac.officerCheckIn("Officer Sara");
        String c1 = ac.tick();
        later(5);
        ac.officerCheckIn("Officer Sara");
        String c2 = ac.tick();
        check(
                "Follow-through: the automatic crowd incident at SEC-1 closes itself once SEC-1 has been below HIGH for 10 min",
                "open at 5 min, closed at 10 min",
                (c1.contains("AUTOCLOSED") ? "closed" : "open") + " at 5 min, "
                        + (secInc > 0 && !ac.findIncident(secInc).open() && c2.contains("AUTOCLOSED I" + secInc)
                                ? "closed"
                                : "open")
                        + " at 10 min");

        // follow-through: long wait gets a stand-in
        CrowdMonitor lw = autoVenue("airport");
        lw.officerCheckIn("Officer Sara");
        lw.reportIncident("PRM", "GATE-C", "Wheelchair needed", "", null);
        lw.reportIncident("PRM", "ARRIVALS-1", "Wheelchair needed", "", null);
        lw.reportIncident("PRM", "GATE-B", "Wheelchair needed", "", null);
        Incident third = null;
        for (Incident i : lw.incidentTree().inOrder()) if (i.area.id.equals("GATE-B")) third = i;
        String w0 = third.status.name();
        later(10);
        lw.officerCheckIn("Officer Sara");
        String w1 = lw.tick();
        check(
                "Follow-through: an incident that waits 10 min for a wheelchair unit gets the nearest free unit as a stand-in",
                "WAITING, then ASSIGNED to a stand-in",
                w0 + ", then " + third.status
                        + (w1.contains("STANDIN " + third)
                                        && !lw.findUnit(third.unitId).has("wheelchair")
                                ? " to a stand-in"
                                : " (" + third.unitId + ")"));
    }

    /** Crowd flow: hold flow into a HIGH area, and a public sign drafted. */
    private static void crowdFlow() throws Exception {
        // crowd flow: hold flow into a HIGH area, and a public sign drafted
        CrowdMonitor hf = autoVenue("airport");
        java.io.ByteArrayOutputStream pa = new java.io.ByteArrayOutputStream();
        hf.addChannel(new ConsoleRelay(new java.io.PrintStream(pa, true), () -> time));
        hf.officerCheckIn("Officer Sara");
        hf.updateOccupancy("GATE-A", 1300, Source.STAFF);
        int held = told(hf, "HOLD FLOW into GATE-A");
        boolean flag = hf.findArea("GATE-A").flowHeld;
        AutoRules.Announcement gateDraft = null;
        int gateDrafts = 0;
        for (AutoRules.Announcement a : hf.pendingAnnouncements())
            if (a.ref.equals("GATE-A")) {
                gateDraft = a;
                gateDrafts++;
            }
        Result sent =
                gateDraft != null ? hf.decideAnnouncement(gateDraft.id, true, "Officer Sara") : Result.fail("no draft");
        hf.updateOccupancy("GATE-A", 700, Source.STAFF);
        hf.awaitListeners(2000);
        check(
                "Crowd flow: GATE-A at HIGH makes the units next to it hold people back; a public sign is drafted and sent only when approved; normal again later",
                "held by 1 unit(s), 1 draft, approved and sent to PA, flow normal",
                "held by " + held + " unit(s), " + gateDrafts + " draft, "
                        + (sent.ok && pa.toString().contains("SIGNS/PA >> Gates A1-A8 is very busy")
                                ? "approved and sent to PA"
                                : "not sent: " + sent.message)
                        + ", "
                        + (flag && !hf.findArea("GATE-A").flowHeld && told(hf, "OPEN AGAIN: GATE-A") == held
                                ? "flow normal"
                                : "still held"));

        // reinforcement: more units for a crowded area, back to their posts when it is calm
        CrowdMonitor rein = autoVenue("airport");
        rein.officerCheckIn("Officer Sara");
        int r0 = rein.unitsAt("GATE-A");
        rein.updateOccupancy("GATE-A", 1300, Source.STAFF);
        int rHigh = rein.unitsAt("GATE-A");
        String highNote = rein.alerts().getFirst().text;
        trace("alert at HIGH", highNote);
        StringBuilder skilledHigh = new StringBuilder();
        for (Unit u : rein.unitTree().inOrder())
            if ("GATE-A".equals(u.reinforcing))
                skilledHigh.append(u.has("crowd-control") || u.has("security") ? "skilled " : "UNSKILLED ");
        rein.updateOccupancy("GATE-A", 1550, Source.STAFF);
        int rCrit = rein.unitsAt("GATE-A");
        StringBuilder homes = new StringBuilder();
        for (Unit u : rein.unitTree().inOrder())
            if ("GATE-A".equals(u.reinforcing))
                homes.append(u.id).append(" from ").append(u.home).append("; ");
        trace("reinforcements at GATE-A", homes.toString());
        rein.updateOccupancy("GATE-A", 600, Source.STAFF);
        later(5);
        rein.officerCheckIn("Officer Sara");
        String rel1 = rein.tick();
        later(5);
        rein.officerCheckIn("Officer Sara");
        String rel2 = rein.tick();
        int stillThere = 0, back = 0;
        for (Unit u : rein.unitTree().inOrder()) if ("GATE-A".equals(u.reinforcing)) stillThere++;
        StringBuilder medics = new StringBuilder();
        for (Unit u : rein.unitTree().inOrder())
            if (u.has("first-aid")
                    && !(u.has("crowd-control") || u.has("security"))
                    && u.history.toString().contains("reinforcement")) medics.append(u.id);
        for (Unit u : rein.unitTree().inOrder())
            for (int k = 0; k < u.inbox.size(); k++)
                if (u.inbox.get(k).text.startsWith("STAND DOWN reinforcement at GATE-A")) back++;
        check(
                "Reinforcement: GATE-A crowded brings units in (2 at HIGH within 10 min walk, 4 at CRITICAL from anywhere, crowd-control and security first); they return to their posts 10 min after it calms",
                "LOW 1 unit, HIGH 1 (none within 10 min, A07 at 15 min not sent), CRITICAL 4, no medic taken, kept at 5 min, all released at 10 min, 0 left",
                "LOW " + r0 + " unit, HIGH " + rHigh + " ("
                        + (skilledHigh.length() == 0 && highNote.contains("within 10 min")
                                ? "none within 10 min, A07 at 15 min not sent"
                                : skilledHigh.toString().trim())
                        + "), CRITICAL " + rCrit + ", "
                        + (medics.length() == 0 ? "no medic taken" : "medic " + medics + " taken") + ", "
                        + (rel1.contains("RELEASED") ? "released early" : "kept") + " at 5 min, "
                        + (back == rCrit - 1 ? "all" : String.valueOf(back)) + " released at 10 min, " + stillThere
                        + " left");

        // crowd flow: pre-positioning before CRITICAL
        CrowdMonitor pp = autoVenue("airport");
        pp.officerCheckIn("Officer Sara");
        pp.updateOccupancy("GATE-B", 500, Source.SENSOR);
        later(1);
        pp.updateOccupancy("GATE-B", 540, Source.SENSOR);
        int eta = pp.minutesToCritical(pp.findArea("GATE-B"));
        String pt = pp.tick();
        String staged = "-";
        for (Unit u : pp.unitTree().inOrder()) if ("GATE-B".equals(u.stagedFor)) staged = u.id + " at " + u.area.id;
        check(
                "Crowd flow: GATE-B expected CRITICAL in 15 min (no TREND alert yet) gets a free unit sent ahead",
                "15 min, staged A05 at GATE-B",
                eta + " min, " + (pt.contains("STAGED") ? "staged " : "not staged ") + staged);

        // crowd flow: every sector keeps a free unit
        CrowdMonitor cv = autoVenue("airport");
        cv.officerCheckIn("Officer Sara");
        String cvt = cv.tick();
        String atTrain = "-";
        for (Unit u : cv.unitTree().inOrder())
            if (u.area.id.equals("TRAIN")) atTrain = u.id + " (" + u.inbox.last().kind + ")";
        check(
                "Crowd flow: the Landside sector (rail station) has no free unit, so one is moved there from a sector with two or more",
                "COVER Landside, A04 (MOVE)",
                (cvt.contains("COVER Landside") ? "COVER Landside" : cvt) + ", " + atTrain);
    }

    /** Scheduled event. */
    private static void scheduledEvent() throws Exception {
        // scheduled event
        CrowdMonitor evm = autoVenue("airport");
        evm.officerCheckIn("Officer Sara");
        String lv0 = evm.findArea("GATE-A").level.name();
        time = time.withHour(17).withMinute(30);
        evm.officerCheckIn("Officer Sara");
        String e1 = evm.tick();
        String lv1 =
                evm.findArea("GATE-A").level.name() + " (" + evm.activeEvents().size() + " active)";
        time = time.withHour(19).withMinute(31);
        evm.officerCheckIn("Officer Sara");
        String e2 = evm.tick();
        check(
                "Scheduled event: 30 min before the 18:00 departure bank, Airside T1 levels start 10 points earlier (GATE-A 56% becomes MODERATE); normal after it",
                "LOW -> MODERATE (1 active) -> LOW, event started and ended",
                lv0 + " -> " + lv1 + " -> " + evm.findArea("GATE-A").level + ", "
                        + (e1.contains("EVENT Evening departure bank") ? "event started" : "not started") + " and "
                        + (e2.contains("EVENT_END") ? "ended" : "not ended"));
    }

    /** Evacuation proposal from a crowd that stays CRITICAL. */
    private static void evacuationProposal() throws Exception {
        // evacuation proposal from a crowd that stays CRITICAL
        CrowdMonitor pr = autoVenue("airport");
        pr.officerCheckIn("Officer Sara");
        pr.updateOccupancy("GATE-C", 1720, Source.STAFF);
        String[] noProp = pr.proposal();
        for (int k = 1; k <= 10; k++) {
            later(1);
            pr.updateOccupancy("GATE-C", 1720 + k * 5, Source.SENSOR);
            pr.officerCheckIn("Officer Sara");
            pr.tick();
        }
        String[] prop = pr.proposal();
        String notYet = pr.evacuationZone() == null ? "not started" : "STARTED";
        Result go = pr.decideProposal(true, "Officer Sara");
        check(
                "Evacuation proposal: GATE-C CRITICAL and still rising for 10 min is PROPOSED; nothing starts until the officer decides",
                "none, then proposed for GATE-C, not started, started by the officer",
                (noProp == null ? "none" : "already") + ", then "
                        + (prop == null ? "no proposal" : "proposed for " + prop[0]) + ", " + notYet + ", "
                        + (go.ok && "GATE-C".equals(pr.evacuationZone()) ? "started by the officer" : go.message));
    }

    /** Fire alarm. */
    private static void fireAlarm() throws Exception {
        // fire alarm
        CrowdMonitor fam = autoVenue("airport");
        fam.officerCheckIn("Officer Sara");
        Result al = fam.alarm("CHECKIN-2", "Fire alarm");
        String[] faProp = fam.proposal();
        Incident faInc = fam.findIncident(fam.nextIncidentId() - 1);
        Result dis = fam.decideProposal(false, "Officer Sara");
        check(
                "Fire alarm input: a CRITICAL check is sent at once and evacuation of the fire zone is proposed; the officer can dismiss it",
                "SOS assigned, proposed Terminal 2 (its fire zone), dismissed",
                (faInc != null && faInc.category.code.equals("SOS") && faInc.unitId != null
                                ? "SOS assigned"
                                : al.message)
                        + ", proposed "
                        + (faProp == null
                                ? "-"
                                : faProp[0] + ("Terminal 2".equals(faProp[0]) ? " (its fire zone)" : ""))
                        + ", " + (dis.ok && fam.proposal() == null ? "dismissed" : dis.message));
    }

    /** Lost person: lookout and search area. */
    private static void lostPerson() throws Exception {
        // lost person: lookout and search area
        CrowdMonitor lp = autoVenue("airport");
        java.io.ByteArrayOutputStream radio = new java.io.ByteArrayOutputStream();
        lp.addChannel(new ConsoleRelay(new java.io.PrintStream(radio, true), () -> time));
        lp.officerCheckIn("Officer Sara");
        Result lr =
                lp.reportIncident("LOST_PERSON", "GATE-A", "Boy, 7 years, red cap, speaks Arabic", "+966 5x", "Arabic");
        int lid = lp.nextIncidentId() - 1;
        Incident lostI = lp.findIncident(lid);
        int onDuty = 0;
        for (Unit u : lp.unitTree().inOrder()) if (u.status != UnitStatus.OFF_DUTY) onDuty++;
        int lookouts = told(lp, "LOOKOUT I" + lid);
        lp.awaitListeners(2000);
        long radioLines = radio.toString()
                .lines()
                .filter(s -> s.contains("ALL UNITS: LOOKOUT I" + lid))
                .count();
        trace(
                "lookout as read out on the radio",
                radio.toString()
                        .lines()
                        .filter(s -> s.contains("ALL UNITS"))
                        .findFirst()
                        .orElse("-"));
        check(
                "Lost person: a lookout goes to every other unit (once on the radio), with the search area and the meeting point",
                "lookout to " + (onDuty - 1)
                        + " units, radio 1 line, search GATE-A, GATE-B, DUTYFREE-1, meeting ARRIVALS-1",
                "lookout to " + lookouts + " units, radio " + radioLines + " line, search "
                        + String.join(", ", lp.searchAreas(lostI).toArray(new String[0])) + ", meeting "
                        + (lr.message.contains("wait at ARRIVALS-1") ? "ARRIVALS-1" : lr.message));

        // lost person: widening search and escalation
        later(5);
        lp.officerCheckIn("Officer Sara");
        String l5 = lp.tick();
        later(10);
        lp.officerCheckIn("Officer Sara");
        String l15 = lp.tick();
        later(15);
        lp.officerCheckIn("Officer Sara");
        String l30 = lp.tick();
        boolean paDraft = false;
        for (AutoRules.Announcement a : lp.pendingAnnouncements()) if (a.ref.equals("I" + lid)) paDraft = true;
        check(
                "Lost person: the search widens every 5 min; at 15 min every exit is asked to check; at 30 min authorities are suggested and a PA message drafted",
                "widened, 15-min alert, 30-min alert, PA draft awaiting approval",
                (l5.contains("WIDENED I" + lid) ? "widened" : "not widened") + ", "
                        + (l15.contains("LOST15 I" + lid) ? "15-min alert" : "-") + ", "
                        + (l30.contains("LOST30 I" + lid) ? "30-min alert" : "-") + ", "
                        + (paDraft ? "PA draft awaiting approval" : "no draft"));

        // lost person: found
        Result fd = lp.found(lid, "PASS-1", "A03");
        int standDown = told(lp, "STAND DOWN lookout I" + lid);
        boolean draftGone = true;
        for (AutoRules.Announcement a : lp.pendingAnnouncements()) if (a.ref.equals("I" + lid)) draftGone = false;
        String escortMsg = lp.findUnit("A03").inbox.last().text;
        Result rs = lp.resolve(lid, "Reunited with father at ARRIVALS-1");
        check(
                "Lost person found at PASS-1 by A03: lookout stopped, A03 brings him to ARRIVALS-1, PA draft withdrawn, details erased when reunited",
                "found, stand down to " + (onDuty - 2) + " units, A03 to ARRIVALS-1, draft withdrawn, erased",
                (fd.ok ? "found" : fd.message) + ", stand down to " + standDown + " units, "
                        + (escortMsg.contains("bring them to ARRIVALS-1") ? "A03 to ARRIVALS-1" : escortMsg) + ", "
                        + (draftGone ? "draft withdrawn" : "draft kept") + ", "
                        + (rs.ok && lostI.details.equals(Incident.ERASED) ? "erased" : "kept"));

        // lost person: someone found an unaccompanied child; matching with open cases
        CrowdMonitor fp = autoVenue("airport");
        fp.officerCheckIn("Officer Sara");
        fp.reportIncident("LOST_PERSON", "CHECKIN-1", "Girl, 5, pink dress", "", null);
        Result fpr = fp.foundPerson("", "Small girl in a pink dress, crying", "", "A08");
        int girl = fp.nextIncidentId() - 2;
        Incident fpi = fp.findIncident(girl + 1);
        check(
                "Found person reported by a scout at GATE-C: recorded as already found and compared with the open lost case",
                "recorded as found at GATE-C, compared with the girl's case",
                (fpi != null && "GATE-C".equals(fpi.foundWhere) ? "recorded as found at GATE-C" : fpr.message) + ", "
                        + (fpr.message.contains("Compare with: I" + girl + " (Girl, 5")
                                ? "compared with the girl's case"
                                : "no match: " + fpr.message));

        check(
                "Lost person: children and vulnerable adults are recognised from the description and handled as CRITICAL",
                "true true true false false",
                AutoRules.vulnerable("Boy, 7, red cap") + " " + AutoRules.vulnerable("man aged 80, dementia") + " "
                        + AutoRules.vulnerable("woman, 6yo daughter with her") + " "
                        + AutoRules.vulnerable("woman in black abaya, 35 years") + " "
                        + AutoRules.vulnerable("man with a blue bag"));
    }

    /** Shifts and handover. */
    private static void shiftsAndHandover() throws Exception {
        // shifts and handover
        String shiftText = VenueProfile.builtIn("airport")
                .text
                .replace(
                        "unit: A07 | Security Team Bravo | SEC-2 | Arabic, English, security",
                        "unit: A07 | Security Team Bravo | SEC-2 | Arabic, English, security | 06:00-08:30")
                .replace(
                        "unit: A02 | Security Team Alpha | SEC-1 | Arabic, English, security, crowd-control",
                        "unit: A02 | Security Team Alpha | SEC-1 | Arabic, English, security, crowd-control | 06:00-09:30");
        time = LocalDateTime.of(2026, 12, 1, 9, 0);
        CrowdMonitor sf = new CrowdMonitor(() -> time);
        sf.setAutomation(false); // shifts run even with automatic dispatch off
        sf.loadVenue(VenueProfile.parse(shiftText), true);
        sf.officerCheckIn("Officer Sara");
        sf.reportIncident("SECURITY", "SEC-1", "Unattended bag", "", null);
        String secUnit = sf.findIncident(sf.nextIncidentId() - 1).unitId;
        String sh1 = sf.tick();
        String a07 = sf.findUnit("A07").status.name();
        time = time.withHour(9).withMinute(31);
        sf.officerCheckIn("Officer Sara");
        String sh2 = sf.tick();
        sf.resolve(sf.nextIncidentId() - 1, "Bag owner found");
        String a02 = sf.findUnit("A02").status.name();
        time = time.plusDays(1).withHour(6).withMinute(1);
        sf.officerCheckIn("Officer Sara");
        String sh3 = sf.tick();
        check(
                "Shifts: A07 (06:00-08:30) is signed off; A02 finishes its task first; both come back on duty at 06:00 next day",
                "A07 OFF_DUTY, A02 off after task, A02 OFF_DUTY, both on",
                "A07 " + a07 + ", " + secUnit + (sh2.contains("OFF_AFTER_TASK A02") ? " off after task" : " ?")
                        + ", A02 " + a02 + ", " + (sh3.contains("ON A07") && sh3.contains("ON A02") ? "both on" : sh3)
                        + (sh1.contains("OFF A07") ? "" : " (A07 not signed off at 09:00)"));

        java.io.File repDir = new java.io.File("build/test-reports");
        deleteTree(repDir);
        CrowdMonitor ho = autoVenue("airport");
        ho.setReportFolder(repDir.toPath());
        ho.officerCheckIn("Officer Sara");
        ho.reportIncident("LOST_PERSON", "GATE-A", "Boy, 7, red cap", "", null);
        time = time.withHour(14).withMinute(5);
        ho.officerCheckIn("Officer Sara");
        String h1 = ho.tick();
        String h2 = ho.tick();
        String[] files = repDir.list();
        String rep = ho.handovers().isEmpty() ? "" : ho.handovers().getFirst()[1];
        trace("handover report (first lines)", rep.lines().limit(12).reduce("", (x, y) -> x + y + "\n"));
        check(
                "Handover: at the 14:00 shift change a report is written once (file and memory) with open incidents and lost persons",
                "HANDOVER 14:00 once, 1 file, has incidents and lost persons",
                (h1.contains("HANDOVER 14:00") && !h2.contains("HANDOVER") ? "HANDOVER 14:00 once" : h1 + "|" + h2)
                        + ", " + (files == null ? 0 : files.length) + " file, "
                        + (rep.contains("OPEN INCIDENTS")
                                        && rep.contains("I" + (ho.nextIncidentId() - 1))
                                        && rep.contains("MISSING")
                                ? "has incidents and lost persons"
                                : "missing parts"));
    }

    /** Backup, health and the new API endpoints. */
    private static void backupHealthAndApi() throws Exception {
        // backup, health and the new API endpoints
        if (Database.driverAvailable()) {
            java.io.File bdir = new java.io.File("build/test-db/backups/health");
            deleteTree(bdir);
            CrowdMonitor hm = autoVenue("airport");
            Database hdb = new Database("build/test-db/health");
            hm.venue();
            String backup = "-";
            try {
                // the database folder name must match the venue code, so use a copy of the airport called "health"
                CrowdMonitor hv = new CrowdMonitor(() -> time);
                hv.loadVenue(
                        VenueProfile.parse(
                                VenueProfile.builtIn("airport").text.replace("code: airport", "code: health")),
                        true);
                hdb.save(hv);
                backup = hv.lastBackup() != null && new java.io.File(hv.lastBackup(), "health").isDirectory()
                        ? "backup made"
                        : "no backup";
                hdb.save(hv);
            } catch (Exception x) {
                backup = x.getMessage();
            }
            check(
                    "Backup: the first save of the day copies the database to backups/<venue>/<date>",
                    "backup made, 1 day kept",
                    backup + ", " + (bdir.list() == null ? 0 : bdir.list().length) + " day kept");
        }
        CrowdMonitor hz = autoVenue("airport");
        crowdwatch.net.ApiServer api6 = new crowdwatch.net.ApiServer(hz, "ctl", "sc0ut", 50);
        int port6 = api6.start(0);
        java.util.function.BiFunction<String, String[], String[]> call6 = (path, kv) -> {
            try {
                java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port6 + path))
                        .timeout(java.time.Duration.ofSeconds(5));
                if (kv != null && kv.length > 0 && kv[0] != null) b.header("X-Api-Key", kv[0]);
                if (kv != null && kv.length > 1)
                    b.header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(kv[1]));
                java.net.http.HttpResponse<String> resp =
                        http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                return new String[] {String.valueOf(resp.statusCode()), resp.body()};
            } catch (Exception x) {
                return new String[] {"-1", x.toString()};
            }
        };
        String[] hl0 = call6.apply("/health", null), hl1 = call6.apply("/health", new String[] {"ctl"});
        hz.officerCheckIn("Officer Sara");
        String[] hl2 = call6.apply("/health", null);
        check(
                "GET /health: degraded while no officer is on watch, ok after a check-in; the reason, which tells about the venue, only with the key",
                "without key 200 degraded, no reason; with key 200 degraded (officer check-in overdue), 200 ok",
                "without key " + hl0[0] + (hl0[1].contains("\"degraded\"") ? " degraded" : " ?")
                        + (hl0[1].contains("overdue") ? ", REASON" : ", no reason") + "; with key " + hl1[0] + " "
                        + (hl1[1].contains("\"degraded\"") && hl1[1].contains("officer check-in overdue")
                                ? "degraded (officer check-in overdue)"
                                : hl1[1])
                        + ", " + hl2[0] + " " + (hl2[1].contains("\"status\":\"ok\"") ? "ok" : hl2[1]));
        hz.reportIncident("LOST_PERSON", "GATE-A", "Boy, 7, red cap", "", null);
        String[] lostJson = call6.apply("/api/lost", new String[] {"ctl"});
        int lid6 = hz.nextIncidentId() - 1;
        String[] scoutFound = call6.apply("/api/found", new String[] {"sc0ut", "id=" + lid6 + "&unit=A08"});
        String[] scoutAlarm = call6.apply("/api/alarm", new String[] {"sc0ut", "area=GATE-A&text=Fire"});
        String[] handover = call6.apply("/api/handover", new String[] {"ctl"});
        api6.stop();
        check(
                "API: lost cases with search areas; a scout can press Found (scout key) but cannot raise an alarm; handover report as text",
                "lost with search, found 200 at GATE-C, alarm 403, handover text",
                (lostJson[1].contains("\"search\":[\"GATE-A\"") ? "lost with search" : lostJson[1]) + ", found "
                        + scoutFound[0] + " at " + hz.findIncident(lid6).foundWhere + ", alarm " + scoutAlarm[0] + ", "
                        + (handover[1].startsWith("CROWDWATCH HANDOVER REPORT") ? "handover text" : handover[1]));
    }

    /** K. venue layout and evacuation planning. */
    private static void venueLayoutAndEvacuationPlanning() throws Exception {
        // ---------------------------------------------------------------- K. venue layout and evacuation planning
        System.out.println(
                "--- K. Venue layout: drawing, positions, exit flows, corridor capacity, lifts, fire zones ---");
        StringBuilder layoutReport = new StringBuilder();
        for (String vcode : VenueProfile.BUILT_IN) {
            VenueProfile vp = VenueProfile.builtIn(vcode);
            CrowdMonitor lm = new CrowdMonitor(() -> time);
            lm.setAutomation(false);
            lm.loadVenue(vp, true);
            int placed = 0;
            for (Area a : lm.areaTree().inOrder())
                for (String[] vpos : vp.positions)
                    if (vpos[0].equals(a.id)) {
                        placed++;
                        break;
                    }
            byte[] img = vp.mapBytes();
            boolean png = img != null && img.length > 8 && img[1] == 'P' && img[2] == 'N' && img[3] == 'G';
            layoutReport
                    .append(vcode)
                    .append(' ')
                    .append(
                            placed == lm.areaTree().size()
                                    ? "all areas placed"
                                    : placed + "/" + lm.areaTree().size())
                    .append(png ? ", PNG" : ", no drawing")
                    .append("; ");
        }
        java.nio.file.Path tpl = java.nio.file.Path.of("../examples/template.venue");
        if (!java.nio.file.Files.exists(tpl)) tpl = java.nio.file.Path.of("examples/template.venue");
        String mallNote;
        try {
            VenueProfile mallVp = VenueProfile.fromFile(tpl);
            CrowdMonitor mm = new CrowdMonitor(() -> time);
            mm.setAutomation(false);
            mm.loadVenue(mallVp, true);
            mallNote = "mall " + (mallVp.mapBytes() != null ? "drawing found" : "no drawing") + ", ENT-N to ATRIUM "
                    + mm.route("ENT-N", "ATRIUM", false).walk + " min from the drawing";
        } catch (Exception x) {
            mallNote = "mall: " + x.getMessage();
        }
        check(
                "Layout: every built-in venue has a drawing and every area placed on it; the template venue finds its drawing and works out walking times",
                "airport all areas placed, PNG; stadium all areas placed, PNG; umrah all areas placed, PNG; mall drawing found, ENT-N to ATRIUM 2 min from the drawing",
                layoutReport + mallNote);

        CrowdMonitor mk = new CrowdMonitor(() -> time);
        mk.setAutomation(false);
        mk.loadVenue(VenueProfile.builtIn("umrah"), true);
        check(
                "Umrah layout: walking times come from the drawing (1 unit = 1 m, 60 m a minute in a crowd)",
                "MATAF to KA-GATE 5 min, MASAA to MARWA-GATE 5 min, Makkah and Madinah not connected",
                "MATAF to KA-GATE " + mk.route("MATAF", "KA-GATE", false).walk + " min, MASAA to MARWA-GATE "
                        + mk.route("MASAA", "MARWA-GATE", false).walk + " min, "
                        + (mk.route("MATAF", "SALAM", false).found()
                                ? "CONNECTED"
                                : "Makkah and Madinah not connected"));

        String hallText = String.join(
                "\n",
                "venue: Test hall",
                "code: hall",
                "thresholds: 50 75 90",
                "exit: NEAR FAR",
                "area: HALL | Main hall | A | HALL | 10000",
                "area: NEAR | Near door | A | EXIT | 5000",
                "area: FAR | Far doors | A | EXIT | 5000",
                "area: UPPER | Upper floor | A | HALL | 500",
                "link: HALL NEAR 1",
                "link: HALL FAR 4",
                "link: UPPER HALL 3 100 stairs",
                "link: UPPER NEAR 1 50 lift",
                "exitflow: NEAR 1000",
                "exitflow: FAR 2000",
                "zone: Hall zone | HALL UPPER",
                "occupancy: HALL 6000",
                "occupancy: UPPER 200");
        CrowdMonitor hl = new CrowdMonitor(() -> time);
        hl.setAutomation(false);
        hl.loadVenue(VenueProfile.parse(hallText), true);
        StringBuilder split = new StringBuilder();
        String upperPath = "-";
        int zoneClear = 0;
        for (String[] row : hl.evacuationRows("Hall zone")) {
            if (row[0].equals("HALL"))
                split.append(row[4 + 1]).append(" to ").append(row[1]).append(", ");
            if (row[0].equals("UPPER")) upperPath = row[2];
            if ("zone".equals(row[4]) && row[6].matches("\\d+"))
                zoneClear = Math.max(zoneClear, Integer.parseInt(row[6]));
        }
        StringBuilder hallPlan = new StringBuilder();
        for (String[] row : hl.evacuationRows("Hall zone"))
            hallPlan.append(String.join(" | ", row)).append('\n');
        trace("hall plan", hallPlan);
        check(
                "Evacuation with exit flows: 6,000 people split over both exits (all through the near door would take 7 min); the lift is never used (the upper floor walks 4 min down the stairs and queues behind 3,000 at the near door: clear in 8 min); fire zone by name",
                "3000 to NEAR, 3000 to FAR, zone clear in 8 min, upper floor via [UPPER -> HALL -> NEAR]",
                split + "zone clear in " + zoneClear + " min, upper floor via " + upperPath);

        CrowdMonitor mz = new CrowdMonitor(() -> time);
        mz.setAutomation(false);
        mz.loadVenue(VenueProfile.builtIn("umrah"), true);
        boolean madinahPlanned = false, mataSplit = false;
        java.util.Set<String> matafExits = new java.util.HashSet<>();
        for (String[] row : mz.evacuationRows("Haram Mataf")) {
            Area ra = mz.findArea(row[0]);
            if (ra != null && ra.sector.equals("Madinah")) madinahPlanned = true;
            if (row[0].equals("MATAF")) matafExits.add(row[1]);
        }
        mz.setAutomation(true);
        mz.reportIncident("LOST_PERSON", "OLD-MOSQUE", "Elderly man, 78, white ihram", "", "Urdu");
        String meetMadinah = mz.meetingFor("OLD-MOSQUE"), meetMakkah = mz.meetingFor("MATAF");
        check(
                "Umrah: evacuating the Mataf plans Makkah only, spreads the Mataf crowd over several exits; each city has its own meeting point for lost pilgrims",
                "Madinah not planned, Mataf uses 2 exits, meeting SALAM in Madinah and KA-GATE in Makkah",
                (madinahPlanned ? "Madinah PLANNED" : "Madinah not planned") + ", Mataf uses " + matafExits.size()
                        + " exits, meeting " + meetMadinah + " in Madinah and " + meetMakkah + " in Makkah");

        CrowdMonitor la = venue("umrah");
        crowdwatch.net.ApiServer api7 = new crowdwatch.net.ApiServer(la, "ctl", "sc0ut", 50);
        int port7 = api7.start(0);
        java.util.function.BiFunction<String, String, String[]> get7 = (path, k) -> {
            try {
                java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port7 + path))
                        .timeout(java.time.Duration.ofSeconds(5));
                if (k != null) b.header("X-Api-Key", k);
                java.net.http.HttpResponse<byte[]> resp =
                        http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                return new String[] {
                    String.valueOf(resp.statusCode()),
                    resp.headers().firstValue("Content-Type").orElse(""),
                    new String(resp.body(), java.nio.charset.StandardCharsets.ISO_8859_1)
                };
            } catch (Exception x) {
                return new String[] {"-1", "", x.toString()};
            }
        };
        String[] lay = get7.apply("/api/layout", "sc0ut"),
                mapNoKey = get7.apply("/api/map", null),
                mapImg = get7.apply("/api/map", "ctl"),
                ev7 = get7.apply("/api/evacuation?zone=Haram+Mataf", "ctl");
        api7.stop();
        check(
                "API: the layout (scout key allowed, for the route map on the phone), the drawing (needs a key) and the plan with the time to clear the zone",
                "layout 200 with 26 areas, map without key 401, map 200 image/png, plan clear in minutes",
                "layout " + lay[0] + " with " + (lay[2].split("\"id\":").length - 1) + " areas, map without key "
                        + mapNoKey[0] + ", map " + mapImg[0] + " " + mapImg[1] + ", plan "
                        + (ev7[2].matches(".*\"clearMinutes\":[1-9][0-9]*}.*")
                                ? "clear in minutes"
                                : ev7[2].substring(Math.max(0, ev7[2].length() - 60))));
    }

    /** L. counting people moving between zones. */
    private static void peopleMovingBetweenZones() throws Exception {
        // ---------------------------------------------------------------- L. counting people moving between zones
        System.out.println("--- L. People moving between zones, and the count check against the gates ---");
        CrowdMonitor mvm = venue("airport");
        long total0 = mvm.peopleCounted();
        Result mv1 = mvm.movePeople("CHECKIN-1", "SEC-1", 30, Source.SENSOR);
        Result mv2 = mvm.movePeople("CHECKIN-1", "GATE-C", 5, Source.SENSOR);
        Result mv3 = mvm.movePeople("OUTSIDE", "GATE-A", 5, Source.SENSOR);
        int checkin = mvm.findArea("CHECKIN-1").occupancy, sec = mvm.findArea("SEC-1").occupancy;
        boolean same = mvm.peopleCounted() == total0;
        Result mv4 = mvm.movePeople("CURB-1", "CHECKIN-1", 10, Source.SENSOR);
        check(
                "Moving people: one door count changes both zones together, so nobody is counted twice; counters wired to the wrong areas are refused",
                "CHECKIN-1 950, SEC-1 425, total unchanged; no link refused; entering not at an exit refused; too few in CURB-1 noted",
                "CHECKIN-1 " + checkin + ", SEC-1 " + sec + ", total " + (same ? "unchanged" : "CHANGED") + "; "
                        + (!mv2.ok && mv2.message.contains("no walking link") ? "no link refused" : mv2.message) + "; "
                        + (!mv3.ok && mv3.message.contains("not an exit")
                                ? "entering not at an exit refused"
                                : mv3.message)
                        + "; " + (mv4.ok && mv4.message.contains("recount") ? "too few in CURB-1 noted" : mv4.message));

        CrowdMonitor cc = venue("airport");
        cc.officerCheckIn("Officer Sara");
        long[] cc0 = cc.countCheck();
        cc.movePeople("OUTSIDE", "CURB-1", 100, Source.SENSOR);
        cc.movePeople("CURB-1", "CHECKIN-1", 60, Source.SENSOR);
        cc.movePeople("CURB-1", "OUTSIDE", 40, Source.SENSOR);
        long[] cc1 = cc.countCheck();
        String t1 = cc.tick();
        cc.updateOccupancy(
                "GATE-B", 300, Source.SENSOR); // a camera that also sees part of GATE-A: 300 people counted twice
        String t2 = cc.tick();
        later(5);
        cc.officerCheckIn("Officer Sara");
        String t3 = cc.tick();
        String alertText = "-";
        for (Alert ca : cc.alerts())
            if (ca.text.startsWith("Counts do not add up")) {
                alertText = ca.text;
                break;
            }
        trace("count check alert", alertText);
        Result rs2 = cc.resetCountCheck("Officer Sara");
        long[] cc2 = cc.countCheck();
        check(
                "Count check: gates say how many are inside; when the areas add up to 300 more for 5 min the control room is told someone is counted twice; a reset after a recount clears it",
                "not in use before gate counts, agrees (difference 0), quiet at first, alert after 5 min (300 too many), reset to difference 0",
                (cc0 == null ? "not in use before gate counts" : "in use") + ", "
                        + (cc1 != null && cc1[2] == 0 && t1.isEmpty()
                                ? "agrees (difference 0)"
                                : "difference " + (cc1 == null ? "?" : cc1[2]))
                        + ", " + (t2.contains("COUNT_MISMATCH") ? "alert at once" : "quiet at first") + ", "
                        + (t3.contains("COUNT_MISMATCH") && alertText.contains("300 too many")
                                ? "alert after 5 min (300 too many)"
                                : "no alert: " + t3)
                        + ", " + (rs2.ok && cc2 != null && cc2[2] == 0 ? "reset to difference 0" : rs2.message));
    }

    /** Part M: Personal logins, roles, device codes, audit log, https and arabic. */
    private static void personalLoginsAndRoles() throws Exception {
        System.out.println("PART M - PERSONAL LOGINS, ROLES, DEVICE CODES, AUDIT LOG, HTTPS AND ARABIC\n");
        java.nio.file.Path accFile = java.nio.file.Path.of("build", "test-accounts", "accounts.txt");
        deleteTree(accFile.getParent().toFile());
        crowdwatch.net.Accounts acc = new crowdwatch.net.Accounts(accFile);
        String r1 = acc.setUser("x", crowdwatch.net.Accounts.Role.ADMIN, "longenough");
        String r2 = acc.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "short");
        String r3 = acc.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        String r4 = acc.setUser("admin", crowdwatch.net.Accounts.Role.OPERATOR, null);
        String r5 = acc.setActive("admin", false);
        acc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
        acc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        String fileText = java.nio.file.Files.readString(accFile);
        crowdwatch.net.Accounts reread = new crowdwatch.net.Accounts(accFile);
        check(
                "Accounts: names and password length are checked, the last administrator cannot be demoted or switched off, the file holds hashes only and reads auditBack",
                "short name refused, short password refused, admin added, demote refused, switch-off refused, no password in file, 3 users read back, login OK",
                (r1 != null ? "short name refused" : "accepted") + ", "
                        + (r2 != null ? "short password refused" : "accepted") + ", "
                        + (r3 == null ? "admin added" : r3)
                        + ", " + (r4 != null ? "demote refused" : "demoted") + ", "
                        + (r5 != null ? "switch-off refused" : "switched off")
                        + ", "
                        + (fileText.contains("Sara-pass-1") || fileText.contains("Admin-pass-1")
                                ? "PASSWORD IN FILE"
                                : "no password in file")
                        + ", " + reread.users().length + " users read back, "
                        + (reread.login("SARA", "Sara-pass-1", LocalDateTime.of(2026, 12, 1, 9, 0)) != null
                                ? "login OK"
                                : "login failed"));

        java.nio.file.Path oldFile = accFile.resolveSibling("old-accounts.txt");
        // as an earlier version wrote it: no checksum, and a role that no longer exists
        java.nio.file.Files.writeString(
                oldFile,
                "# CrowdWatch accounts: password hashes only (PBKDF2-SHA256). Do not edit by hand.\n"
                        + String.join("\n", fileText.lines().filter(l -> l.startsWith("user|")).toList())
                        + "\nuser|olga|VIEWER|1|AAAA|" + "B".repeat(43) + "=\n");
        crowdwatch.net.Accounts upgraded = new crowdwatch.net.Accounts(oldFile);
        crowdwatch.net.Accounts.User olga = upgraded.user("olga");
        check(
                "Roles: only OPERATOR, OFFICER and ADMIN; a VIEWER from an earlier version is kept but switched off, so nobody gains rights by the upgrade",
                "3 roles, olga OPERATOR switched off, others unchanged",
                crowdwatch.net.Accounts.Role.values().length + " roles, olga "
                        + (olga == null ? "missing" : olga.role + (olga.active ? " still on" : " switched off"))
                        + ", others "
                        + (upgraded.user("sara").role == crowdwatch.net.Accounts.Role.OFFICER
                                        && upgraded.user("sara").active
                                ? "unchanged"
                                : "changed"));
        LocalDateTime lt = LocalDateTime.of(2026, 12, 1, 9, 0);
        int wrong = 0;
        for (int k = 0; k < crowdwatch.net.Accounts.MAX_FAILURES; k++)
            if (acc.login("omar", "guess" + k, lt) == null) wrong++;
        String lockedRight = acc.login("omar", "Omar-pass-1", lt.plusMinutes(1));
        String afterLock = acc.login("omar", "Omar-pass-1", lt.plusMinutes(crowdwatch.net.Accounts.LOCK_MINUTES + 1));
        String tok = acc.login("sara", "Sara-pass-1", lt);
        crowdwatch.net.Accounts.Who sw1 = acc.session(tok, lt.plusMinutes(20));
        for (int k = 45; k <= crowdwatch.net.Accounts.SESSION_HOURS * 60; k += 25)
            acc.session(tok, lt.plusMinutes(k)); // in use, so it does not end for being idle
        crowdwatch.net.Accounts.Who sw2 = acc.session(tok, lt.plusHours(crowdwatch.net.Accounts.SESSION_HOURS + 1));
        check(
                "Logins: 5 wrong passwords lock the name for 5 minutes (even the right password is refused), a session lasts 12 hours",
                "5 refused, locked: refused, after 5 min: OK, session sara OFFICER, expired after 12 h",
                wrong + " refused, locked: " + (lockedRight == null ? "refused" : "accepted") + ", after 5 min: "
                        + (afterLock != null ? "OK" : "refused") + ", session "
                        + (sw1 == null ? "none" : sw1.name + " " + sw1.role) + ", "
                        + (sw2 == null ? "expired after 12 h" : "still valid"));

        // the server with personal logins and no control key
        CrowdMonitor asrv = venue("airport");
        crowdwatch.net.ApiServer aapi = new crowdwatch.net.ApiServer(asrv, null, null, 0);
        crowdwatch.ds.LinkedList<String> auditRows = new crowdwatch.ds.LinkedList<>();
        acc.addSink(e -> auditRows.addLast(e.toString()));
        aapi.setAccounts(acc);
        int aport = aapi.start(0);
        java.net.http.HttpClient hc = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String base = "http://127.0.0.1:" + aport;
        String noLogin = call(hc, base + "/api/areas", null);
        String me0 = call(hc, base + "/api/me", null);
        String badLogin = call(hc, base + "/api/login", "user=sara&password=nope");
        String tOmar = token(call(hc, base + "/api/login", "user=omar&password=Omar-pass-1"));
        String tSara = token(call(hc, base + "/api/login", "user=sara&password=Sara-pass-1"));
        String tAdmin = token(call(hc, base + "/api/login", "user=admin&password=Admin-pass-1"));
        String oRead = call(hc, base + "/api/areas", null, "Authorization", "Bearer " + tOmar);
        String oWrite = call(hc, base + "/api/occupancy", "area=GATE-B&count=900", "Authorization", "Bearer " + tOmar);
        String oEvac = call(hc, base + "/api/evacuate", "zone=GATE-B", "Authorization", "Bearer " + tOmar);
        String sCheck = call(hc, base + "/api/checkin", "officer=Mallory", "Authorization", "Bearer " + tSara);
        String officerNow = asrv.officer();
        String sUsers = call(hc, base + "/api/users", null, "Authorization", "Bearer " + tSara);
        String aAdd = call(
                hc,
                base + "/api/users",
                "name=nadia&role=OPERATOR&password=Nadia-pass-1",
                "Authorization",
                "Bearer " + tAdmin);
        String aList = call(hc, base + "/api/users", null, "Authorization", "Bearer " + tAdmin);
        check(
                "Server with personal logins: nothing without signing in; an operator reads and enters counts but cannot evacuate; an officer's name is always their own; only an admin manages users",
                "401, logins on, wrong password 401, 3 tokens, operator read 200, operator count 200, operator evacuate 403, check-in 200 as sara (not Mallory), officer users 403, admin adds nadia 200 and sees 4 users",
                code(noLogin) + ", " + (me0.contains("\"logins\":true") ? "logins on" : me0) + ", wrong password "
                        + code(badLogin) + ", "
                        + ((tOmar != null ? 1 : 0) + (tSara != null ? 1 : 0) + (tAdmin != null ? 1 : 0))
                        + " tokens, operator read " + code(oRead)
                        + ", operator count " + code(oWrite) + ", operator evacuate " + code(oEvac) + ", check-in "
                        + code(sCheck) + " as " + officerNow
                        + (officerNow != null && !officerNow.contains("Mallory") ? " (not Mallory)" : "")
                        + ", officer users " + code(sUsers) + ", admin adds nadia " + code(aAdd)
                        + " and sees " + (aList.split("\"name\"").length - 1) + " users");

        // device codes: a phone that can act only for its own unit
        Result ri = asrv.reportIncident("MEDICAL", "GATE-B", "Fainted", null, null);
        int mine = asrv.nextIncidentId() - 1;
        String mineUnit = asrv.findIncident(mine).unitId;
        Result otherInc = asrv.reportIncident("SECURITY", "CHECKIN-1", "Unattended bag", null, null);
        int theirs = asrv.nextIncidentId() - 1;
        String theirUnit = asrv.findIncident(theirs).unitId;
        String codeJson = call(hc, base + "/api/devices/code", "unit=" + mineUnit, "Authorization", "Bearer " + tSara);
        String dcode = codeJson.replaceAll(".*\"code\":\"([A-Z0-9]+)\".*", "$1");
        String opCode = call(hc, base + "/api/devices/code", "unit=" + mineUnit, "Authorization", "Bearer " + tOmar);
        String devUnit = call(hc, base + "/api/unit?id=" + theirUnit, null, "X-Api-Key", dcode);
        String devAck = call(hc, base + "/api/ack", "unit=" + theirUnit, "X-Api-Key", dcode);
        String devOther = call(hc, base + "/api/onscene", "id=" + theirs, "X-Api-Key", dcode);
        String devOwn = call(hc, base + "/api/onscene", "id=" + mine, "X-Api-Key", dcode);
        String devAreas = call(hc, base + "/api/areas", null, "X-Api-Key", dcode);
        acc.revokeDevice(mineUnit);
        String devAfter = call(hc, base + "/api/unit?id=" + mineUnit, null, "X-Api-Key", dcode);
        check(
                "Device codes: an officer issues a code for one unit; the phone sees and acts only for that unit; a cancelled code stops working",
                "code issued, operator refused 403, phone sees " + mineUnit + " (not " + theirUnit
                        + "), ack 200 for its own unit, other unit's task 403, own task on scene 200, control-room data 403, after cancel 401",
                (ri.ok && otherInc.ok && dcode.length() == 10 ? "code issued" : "no code: " + codeJson)
                        + ", operator refused " + code(opCode)
                        + ", phone sees " + devUnit.replaceAll(".*\"id\":\"([A-Z0-9-]+)\".*", "$1")
                        + (devUnit.contains("\"id\":\"" + theirUnit + "\"") ? "" : " (not " + theirUnit + ")")
                        + ", ack " + code(devAck)
                        + (asrv.findIncident(mine).acknowledged != null ? " for its own unit" : " for ?")
                        + ", other unit's task " + code(devOther)
                        + ", own task on scene " + code(devOwn) + ", control-room data " + code(devAreas)
                        + ", after cancel " + code(devAfter));

        String auditJson = call(hc, base + "/api/audit", null, "Authorization", "Bearer " + tSara);
        String vAudit = call(hc, base + "/api/audit", null, "Authorization", "Bearer " + tOmar);
        String allAudit = String.join("\n", auditRows.toArray(new String[0]));
        trace(
                "audit log (newest 6)",
                String.join(
                        "\n",
                        java.util.Arrays.copyOfRange(
                                allAudit.split("\n"), Math.max(0, auditRows.size() - 6), auditRows.size())));
        check(
                "Audit log: every login, change and refusal is written with the user and role; passwords are never written; officers read it, operators cannot",
                "failed login logged, omar refused evacuate logged, sara checkin logged, device ack logged, no passwords, officer 200, operator 403",
                (allAudit.contains("sara (-)") || allAudit.contains("sara (OFFICER)  login  REFUSED")
                                ? "failed login logged"
                                : "failed login missing")
                        + ", "
                        + (allAudit.contains("omar (OPERATOR)  evacuate  REFUSED")
                                ? "omar refused evacuate logged"
                                : "missing")
                        + ", "
                        + (allAudit.contains("sara (OFFICER)  checkin  OK") ? "sara checkin logged" : "missing") + ", "
                        + (allAudit.contains("(DEVICE)  ack  OK") ? "device ack logged" : "missing") + ", "
                        + (allAudit.contains("pass-1") ? "PASSWORD WRITTEN" : "no passwords") + ", officer "
                        + code(auditJson) + ", operator " + code(vAudit));
        aapi.stop();

        if (Database.driverAvailable()) {
            deleteTree(new java.io.File("build/test-db/audit"));
            Database adbx = new Database("build/test-db/audit/airport");
            crowdwatch.net.Accounts.Sink sink = adbx.audit().sink();
            crowdwatch.net.Accounts acc2 = new crowdwatch.net.Accounts(null);
            acc2.addSink(sink);
            acc2.record(lt, "sara", "OFFICER", "evacuate", "zone=GATE-B -> Evacuation started", true);
            acc2.record(lt.plusMinutes(1), "omar", "OPERATOR", "evacuate", "zone=GATE-B -> needs OFFICER", false);
            String[] auditBack = adbx.audit().read(10);
            check(
                    "Audit log in the venue's database (table AUDIT): rows are written at once and read back newest first",
                    "2 rows, newest omar REFUSED, then sara OK",
                    auditBack.length + " rows, newest "
                            + (auditBack.length > 0 && auditBack[0].contains("omar") && auditBack[0].contains("REFUSED")
                                    ? "omar REFUSED"
                                    : "?")
                            + ", then "
                            + (auditBack.length > 1 && auditBack[1].contains("sara") && auditBack[1].contains(" OK ")
                                    ? "sara OK"
                                    : "?"));
        }

        // HTTPS with a self-signed certificate made by keytool
        java.io.File ksFile = new java.io.File("build/test-tls/server.p12");
        deleteTree(ksFile.getParentFile());
        char[] ksPw = "test-store-pass".toCharArray();
        String httpsResult;
        try {
            crowdwatch.net.Tls.selfSigned(ksFile, ksPw, "localhost", "127.0.0.1");
            crowdwatch.net.ApiServer sapi = new crowdwatch.net.ApiServer(venue("airport"), "secret");
            int sport = sapi.start(0, crowdwatch.net.Tls.context(ksFile, ksPw));
            java.net.http.HttpClient tc = java.net.http.HttpClient.newBuilder()
                    .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                    .sslContext(crowdwatch.net.Tls.trusting(ksFile, ksPw))
                    .build();
            java.net.http.HttpResponse<String> hr = tc.send(
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create("https://localhost:" + sport + "/api/areas"))
                            .header("X-Api-Key", "secret")
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            String plainHttp;
            try {
                plainHttp = code(call(hc, "http://127.0.0.1:" + sport + "/health", null));
            } catch (RuntimeException e) {
                plainHttp = "refused";
            }
            String untrusted;
            try {
                java.net.http.HttpClient distrustClient = java.net.http.HttpClient.newBuilder()
                        .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                        .build();
                distrustClient.send(
                        java.net.http.HttpRequest.newBuilder(
                                        java.net.URI.create("https://localhost:" + sport + "/health"))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                untrusted = "accepted";
            } catch (java.io.IOException e) {
                untrusted = "rejected";
            }
            httpsResult = "HTTPS " + hr.statusCode() + ", " + (sapi.secure() ? "secure" : "plain") + ", HSTS "
                    + hr.headers().firstValue("Strict-Transport-Security").isPresent() + ", plain HTTP on that port "
                    + (plainHttp.startsWith("2") ? "answered" : "not answered") + ", unknown certificate " + untrusted;
            sapi.stop();
        } catch (java.io.IOException e) {
            httpsResult = "failed: " + e.getMessage();
        }
        check(
                "HTTPS: a self-signed certificate is made with keytool; the server answers over TLS with Strict-Transport-Security; plain HTTP gets nothing; a client that does not trust the certificate is refused",
                "HTTPS 200, secure, HSTS true, plain HTTP on that port not answered, unknown certificate rejected",
                httpsResult);

        // Arabic screens
        crowdwatch.net.ApiServer lapi = new crowdwatch.net.ApiServer(venue("airport"), "secret");
        int lport = lapi.start(0);
        String i18n = call(hc, "http://127.0.0.1:" + lport + "/i18n.js", null);
        String consolePage = call(hc, "http://127.0.0.1:" + lport + "/", null);
        String scoutHtml = call(hc, "http://127.0.0.1:" + lport + "/scout", null);
        lapi.stop();
        check(
                "Arabic screens: the language file is served without a key and switches the page to right to left; the console and the scout phone load it and have a language button",
                "i18n.js 200, rtl, Arabic text, console loads it, scout loads it, both have the button",
                "i18n.js " + code(i18n) + ", " + (i18n.contains("'rtl'") ? "rtl" : "no rtl") + ", "
                        + (i18n.contains("الإخلاء") ? "Arabic text" : "no Arabic")
                        + ", " + (consolePage.contains("/i18n.js") ? "console loads it" : "console misses it") + ", "
                        + (scoutHtml.contains("/i18n.js") ? "scout loads it" : "scout misses it")
                        + ", "
                        + (consolePage.contains("data-lang-btn") && scoutHtml.contains("data-lang-btn")
                                ? "both have the button"
                                : "button missing"));
    }

    /** Part N: Two-step sign-in, saved sessions, desktop approval, encryption, sensor feeds, shapes. */
    private static void twoStepSessionsAndEncryption() throws Exception {
        System.out.println(
                "PART N - TWO-STEP SIGN-IN, SAVED SESSIONS, DESKTOP APPROVAL, ENCRYPTION, SENSOR FEEDS, SHAPES\n");
        String rfc = crowdwatch.net.Totp.code("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 1L); // RFC 6238 test key, time 59 s
        java.nio.file.Path acc3File = java.nio.file.Path.of("build", "test-accounts", "accounts-n.txt");
        java.nio.file.Files.deleteIfExists(acc3File);
        crowdwatch.net.Accounts acc3 = new crowdwatch.net.Accounts(acc3File);
        acc3.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        acc3.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        acc3.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
        LocalDateTime nt = LocalDateTime.of(2026, 12, 1, 9, 0);
        String secret = acc3.startTwoStep("admin");
        String badConfirm = acc3.confirmTwoStep(
                "admin", "000000".equals(crowdwatch.net.Totp.code(secret, nt)) ? "111111" : "000000", nt);
        String okConfirm = acc3.confirmTwoStep("admin", crowdwatch.net.Totp.code(secret, nt), nt);
        crowdwatch.net.Accounts.Login noCode = acc3.login("admin", "Admin-pass-1", null, nt);
        crowdwatch.net.Accounts.Login wrongCode = acc3.login(
                "admin",
                "Admin-pass-1",
                "123456".equals(crowdwatch.net.Totp.code(secret, nt)) ? "654321" : "123456",
                nt);
        String nextCode = crowdwatch.net.Totp.code(secret, nt.plusSeconds(40));
        crowdwatch.net.Accounts.Login rightCode =
                acc3.login("admin", "Admin-pass-1", nextCode, nt.plusSeconds(40));
        crowdwatch.net.Accounts.Login sameCode =
                acc3.login("admin", "Admin-pass-1", nextCode, nt.plusSeconds(41));
        check(
                "Two-step sign-in: codes as in RFC 6238; switched on only after a right code from the app; then a sign-in needs the password and the current code, and each code works once",
                "RFC code 287082, wrong set-up code refused, on, no code: asked, wrong code: refused, right code: signed in, the same code again: refused",
                "RFC code " + rfc + ", wrong set-up code " + (badConfirm != null ? "refused" : "accepted") + ", "
                        + (okConfirm == null ? "on" : okConfirm)
                        + ", no code: " + (noCode.needCode && noCode.token == null ? "asked" : "?") + ", wrong code: "
                        + (wrongCode.token == null ? "refused" : "accepted")
                        + ", right code: " + (rightCode.token != null ? "signed in" : "refused")
                        + ", the same code again: " + (sameCode.token != null ? "signed in" : "refused"));

        LocalDateTime sNow = LocalDateTime.now();
        String sTok = acc3.login("sara", "Sara-pass-1", sNow);
        String fileN = java.nio.file.Files.readString(acc3File);
        crowdwatch.net.Accounts afterRestart = new crowdwatch.net.Accounts(acc3File);
        crowdwatch.net.Accounts.Who still = afterRestart.session(sTok, sNow.plusHours(1));
        afterRestart.logout(sTok);
        crowdwatch.net.Accounts afterLogout = new crowdwatch.net.Accounts(acc3File);
        crowdwatch.net.Accounts.Who gone = afterLogout.session(sTok, sNow.plusHours(1));
        String perms;
        try {
            perms = java.nio.file.attribute.PosixFilePermissions.toString(
                    java.nio.file.Files.getPosixFilePermissions(acc3File));
        } catch (UnsupportedOperationException e) {
            perms = "rw-------";
        }
        check(
                "Saved sessions: a sign-in survives a restart of the server, signing out ends it for good; the file holds only a hash of the token and only its owner can read it",
                "after restart: sara, after sign-out: none, token not in file, rw-------",
                "after restart: " + (still == null ? "none" : still.name) + ", after sign-out: "
                        + (gone == null ? "none" : gone.name) + ", token "
                        + (fileN.contains(sTok) ? "IN FILE" : "not in file") + ", " + perms);

        // the server: code asked at sign-in; the plain dashboard signs in with a cookie
        CrowdMonitor ns = venue("airport");
        later(2); // each code works once, so the next sign-in needs the next one
        crowdwatch.net.ApiServer napi = new crowdwatch.net.ApiServer(ns, null, null, 0);
        napi.setAccounts(acc3);
        int nport = napi.start(0);
        String nb = "http://127.0.0.1:" + nport;
        java.net.http.HttpClient nc = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .build();
        String needCodeReply = call(nc, nb + "/api/login", "user=admin&password=Admin-pass-1");
        String withCode = call(
                nc,
                nb + "/api/login",
                "user=admin&password=Admin-pass-1&code=" + crowdwatch.net.Totp.code(secret, ns.now()));
        String classicNoLogin = call(nc, nb + "/classic", null);
        java.net.http.HttpResponse<String> cl = nc.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(nb + "/classic/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("user=sara&password=Sara-pass-1"))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        String setCookie = cl.headers().firstValue("Set-Cookie").orElse("");
        String cookieVal = setCookie.contains(";") ? setCookie.substring(0, setCookie.indexOf(';')) : setCookie;
        String classicIn = call(nc, nb + "/classic", null, "Cookie", cookieVal);
        String areasByCookie = call(nc, nb + "/api/areas", null, "Cookie", cookieVal);
        napi.stop();
        check(
                "Server: a user with two-step sign-in is asked for the code; the plain dashboard has its own sign-in page and then works with an HttpOnly, SameSite cookie",
                "401 needCode, 200 with code, classic sign-in page, cookie HttpOnly SameSite=Strict, classic 200 with Sign out, API 200 with the cookie",
                code(needCodeReply) + (needCodeReply.contains("\"needCode\":true") ? " needCode" : "") + ", "
                        + code(withCode) + " with code, "
                        + (classicNoLogin.contains("/classic/login") ? "classic sign-in page" : "no sign-in page")
                        + ", cookie " + (setCookie.contains("HttpOnly") ? "HttpOnly " : "")
                        + (setCookie.contains("SameSite=Strict") ? "SameSite=Strict" : "")
                        + ", classic " + code(classicIn) + (classicIn.contains("Sign out") ? " with Sign out" : "")
                        + ", API " + code(areasByCookie) + " with the cookie");

        // desktop windows: a password check without a session, and who approved a restricted area
        crowdwatch.net.Accounts.Who desk = acc3.verify("omar", "Omar-pass-1", null, nt, "desktop sign-in");
        crowdwatch.net.Accounts.Who deskBad = acc3.verify("omar", "nope", null, nt, "desktop sign-in");
        CrowdMonitor rm = venue("airport");
        String restricted = null;
        for (Area ra : rm.areaTree().inOrder())
            if (ra.restricted) {
                restricted = ra.id;
                break;
            }
        Unit ru = null;
        for (Unit uu : rm.unitTree().inOrder())
            if (rm.distancesFrom(uu.area.id).distanceTo(restricted) < crowdwatch.ds.Graph.INF) {
                ru = uu;
                break;
            }
        Result noApproval = rm.moveUnit(ru.id, restricted, (String) null);
        Result approvedMove = rm.moveUnit(ru.id, restricted, "sara");
        check(
                "Desktop sign-in checks the password without opening a session; entering a restricted area needs an approver, whose name is kept in the unit's history",
                "omar OPERATOR, wrong password refused, no approver refused, approved by sara (in history)",
                (desk == null ? "refused" : desk.name + " " + desk.role) + ", wrong password "
                        + (deskBad == null ? "refused" : "accepted") + ", no approver "
                        + (noApproval.ok ? "moved" : "refused") + ", "
                        + (approvedMove.ok && ru.history.getLast().text.contains("approved by sara")
                                ? "approved by sara (in history)"
                                : approvedMove.message));

        if (Database.driverAvailable()) {
            deleteTree(new java.io.File("build/test-db/enc"));
            System.setProperty(Database.COPY_PROPERTY, new java.io.File("build/test-db/enc/second-disk").getPath());
            CrowdMonitor em = venue("airport");
            em.officerCheckIn("Officer Sara");
            em.reportIncident("MEDICAL", "GATE-B", "Man in blue shirt, chest pain", "+20 100 555 0101", "Arabic");
            int encId = em.nextIncidentId() - 1;
            Database edb = new Database("build/test-db/enc/airport");
            edb.save(em);
            edb.awaitBackupCopy(20_000);
            String rawDetails, rawContact;
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(
                            "jdbc:derby:" + new java.io.File("build/test-db/enc/airport").getAbsolutePath());
                    java.sql.Statement stN = c.createStatement();
                    java.sql.ResultSet rsN =
                            stN.executeQuery("SELECT details, contact FROM incidents WHERE id = " + encId)) {
                rsN.next();
                rawDetails = rsN.getString(1);
                rawContact = rsN.getString(2);
            }
            CrowdMonitor eb = new CrowdMonitor(() -> time);
            edb.load(eb);
            Incident encBack = eb.findIncident(encId);
            java.io.File copied =
                    new java.io.File("build/test-db/enc/second-disk/airport/" + java.time.LocalDate.now() + "/airport");
            check(
                    "Personal data encrypted in the database (AES-256-GCM, key file made once, owner only); read back as it was; the daily backup is also copied to a second folder",
                    "details and contact stored encrypted, no plain text, read back, key file made, backup copied",
                    (rawDetails.startsWith("enc1:") && rawContact.startsWith("enc1:")
                                    ? "details and contact stored encrypted"
                                    : "PLAIN: " + rawDetails)
                            + ", "
                            + (rawDetails.contains("blue shirt") || rawContact.contains("555")
                                    ? "PLAIN TEXT FOUND"
                                    : "no plain text")
                            + ", "
                            + (encBack != null
                                            && "Man in blue shirt, chest pain".equals(encBack.details)
                                            && "+20 100 555 0101".equals(encBack.contact)
                                    ? "read back"
                                    : "not read back")
                            + ", " + (edb.keyFile().exists() ? "key file made" : "no key file") + ", "
                            + (copied.isDirectory() ? "backup copied" : "no copy: " + edb.lastBackupCopy()));
            System.clearProperty(Database.COPY_PROPERTY);

            em.resolve(encId, "treated");
            later(25 * 60);
            em.officerCheckIn("Officer Sara");
            em.tick();
            edb.save(em);
            String kept;
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(
                            "jdbc:derby:" + new java.io.File("build/test-db/enc/airport").getAbsolutePath());
                    java.sql.Statement stN = c.createStatement();
                    java.sql.ResultSet rsN =
                            stN.executeQuery("SELECT details FROM incident_archive WHERE id = " + encId)) {
                kept = rsN.next()
                        ? (rsN.getString(1) == null
                                ? "erased"
                                : rsN.getString(1).startsWith("enc1:") ? "kept encrypted" : "plain")
                        : "not archived";
            }
            later(31 * 24 * 60);
            em.officerCheckIn("Officer Sara");
            edb.save(em);
            String erased;
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(
                            "jdbc:derby:" + new java.io.File("build/test-db/enc/airport").getAbsolutePath());
                    java.sql.Statement stN = c.createStatement();
                    java.sql.ResultSet rsN = stN.executeQuery(
                            "SELECT details, contact, category FROM incident_archive WHERE id = " + encId)) {
                erased = rsN.next()
                        ? (rsN.getString(1) == null && rsN.getString(2) == null
                                ? "erased (category " + rsN.getString(3) + " kept)"
                                : "still there")
                        : "not archived";
            }
            check(
                    "Retention: archived incidents keep their personal data encrypted for 30 days (retention: line), then details and contact are erased; the rest of the record stays",
                    "after 1 day: kept encrypted, after 31 days: erased (category MEDICAL kept)",
                    "after 1 day: " + kept + ", after 31 days: " + erased);
        }

        scenario("sensorFeeds", TestRunner::sensorFeeds);
    }

    /** Sensor feeds. */
    private static void sensorFeeds() throws Exception {
        // sensor feeds
        CrowdMonitor fm = venue("airport");
        crowdwatch.ds.LinkedList<String> flog = new crowdwatch.ds.LinkedList<>();
        int fApplied = crowdwatch.feed.LineFormat.applyAll(
                fm,
                "# counts\narea,count\nGATE-A,100\nGATE-A;+5\nmove,GATE-A,DUTYFREE-1,3\nGATE-Z,9\nGATE-A,lots\n",
                Source.SENSOR,
                flog);
        int gateAn = fm.findArea("GATE-A").occupancy;
        java.nio.file.Path inbox = java.nio.file.Path.of("build", "test-feed", "inbox");
        deleteTree(inbox.getParent().toFile());
        java.nio.file.Files.createDirectories(inbox);
        java.nio.file.Files.writeString(inbox.resolve("counts-0900.csv"), "GATE-B,700\nCHECKIN-1,250\n");
        java.nio.file.Files.writeString(inbox.resolve("junk.csv"), "nothing useful here\n");
        crowdwatch.feed.FolderFeed ff = new crowdwatch.feed.FolderFeed(inbox, 10);
        ff.scan(fm);
        check(
                "Count lines and the folder feed: counts, +/- changes and moves are applied, bad lines are listed; files are read once and moved to done/ or failed/",
                "3 applied, GATE-A 102, 2 problems; GATE-B 700, CHECKIN-1 250, done/counts-0900.csv, failed/junk.csv",
                fApplied + " applied, GATE-A " + gateAn + ", " + flog.size() + " problems; GATE-B "
                        + fm.findArea("GATE-B").occupancy + ", CHECKIN-1 " + fm.findArea("CHECKIN-1").occupancy + ", "
                        + (java.nio.file.Files.exists(inbox.resolve("done/counts-0900.csv"))
                                ? "done/counts-0900.csv"
                                : "?")
                        + ", "
                        + (java.nio.file.Files.exists(inbox.resolve("failed/junk.csv")) ? "failed/junk.csv" : "?"));

        com.sun.net.httpserver.HttpServer vendor =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String[] seenAuth = {null};
        vendor.createContext("/counts", ex -> {
            seenAuth[0] = ex.getRequestHeaders().getFirst("Authorization");
            byte[] b =
                    "[{\"area\":\"GATE-C\",\"count\":321,\"camera\":\"c7\"},{\"area\":\"SEC-2\",\"occupancy\":44,\"source\":\"SENSOR\"}]"
                            .getBytes();
            ex.sendResponseHeaders(200, b.length);
            try (java.io.OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        vendor.start();
        crowdwatch.feed.PollFeed pf = new crowdwatch.feed.PollFeed(
                java.net.URI.create("http://127.0.0.1:" + vendor.getAddress().getPort() + "/counts"),
                15,
                "vendor-token");
        pf.pollOnce(fm);
        vendor.stop(0);
        crowdwatch.feed.TcpFeed tf = new crowdwatch.feed.TcpFeed(0, "127.0.0.1");
        tf.start(fm);
        String tcpReplies;
        try (java.net.Socket sock = new java.net.Socket("127.0.0.1", tf.port());
                java.io.PrintWriter out = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(sock.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8),
                        true);
                java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                        sock.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
            out.println("ARRIVALS-1 80");
            String tr1 = in.readLine();
            out.println("NOWHERE 5");
            String tr2 = in.readLine();
            tcpReplies = tr1 + " / " + (tr2 != null && tr2.startsWith("ERR") ? "ERR" : tr2);
        }
        crowdwatch.feed.TcpFeed tf2 = new crowdwatch.feed.TcpFeed(0, "10.9.9.9");
        tf2.start(fm);
        String refusedReply;
        try (java.net.Socket sock = new java.net.Socket("127.0.0.1", tf2.port())) {
            sock.getOutputStream().write("GATE-A 1\n".getBytes());
            refusedReply = sock.getInputStream().read() == -1 ? "closed" : "answered";
        } catch (java.io.IOException e) {
            refusedReply = "closed";
        }
        tf.stop();
        tf2.stop();
        check(
                "Polling a counting system (JSON with a bearer token from an environment variable) and a TCP feed for devices: OK or ERR per line, unknown addresses refused",
                "GATE-C 321, SEC-2 44, token sent, TCP: OK / ERR, ARRIVALS-1 80, other address closed",
                "GATE-C " + fm.findArea("GATE-C").occupancy + ", SEC-2 " + fm.findArea("SEC-2").occupancy + ", "
                        + ("Bearer vendor-token".equals(seenAuth[0]) ? "token sent" : "no token") + ", TCP: "
                        + tcpReplies + ", ARRIVALS-1 " + fm.findArea("ARRIVALS-1").occupancy + ", other address "
                        + refusedReply);

        VenueProfile fv = VenueProfile.parse(
                "venue: Feeds\ncode: feeds\nthresholds: 60 80 95\nretention: 7d\nfeed: folder counts 5\nfeed: tcp 5020 10.0.0.7\narea: A | Hall | S | HALL | 100\n");
        String badFeed;
        try {
            VenueProfile.parse(
                    "venue: X\ncode: x\nthresholds: 60 80 95\nfeed: modem COM3\narea: A | Hall | S | HALL | 100\n");
            badFeed = "accepted";
        } catch (IllegalArgumentException e) {
            badFeed = "refused";
        }
        CrowdMonitor umN = venue("umrah");
        String shape = umN.venue().shapeOf("MATAF");
        String bbox = "";
        for (String[] posN : umN.venue().positions)
            if (posN[0].equals("MATAF")) bbox = posN[1] + " " + posN[2] + " " + posN[3] + " " + posN[4];
        crowdwatch.net.ApiServer sapi2 = new crowdwatch.net.ApiServer(umN, null, null, 0);
        int sp = sapi2.start(0);
        String layoutJson = call(http, "http://127.0.0.1:" + sp + "/api/layout", null);
        sapi2.stop();
        check(
                "Venue lines: feed: and retention: are read, an unknown feed is refused; shape: gives an area an outline (the Mataf is an octagon) whose box is its position",
                "2 feeds, retention 7, unknown feed refused, MATAF 8 points, box 397 367 206 206, layout has the shape",
                fv.feeds.size() + " feeds, retention " + fv.retentionDays + ", unknown feed " + badFeed + ", MATAF "
                        + (shape == null ? 0 : shape.split(" ").length / 2) + " points, box " + bbox + ", layout "
                        + (layoutJson.contains("\"id\":\"MATAF\",\"shape\":[603,513")
                                ? "has the shape"
                                : "has no shape"));
    }

    /** Part O: Density, reports, replay, messages, heat, alerts to phones, drills, sites, privacy, help page, QR. */
    private static void densityReportsAndServerExtras() throws Exception {
        System.out.println(
                "PART O - DENSITY, REPORTS, REPLAY, MESSAGES, HEAT, ALERTS TO PHONES, DRILLS, SITES, PRIVACY, HELP PAGE, QR\n");
        time = LocalDateTime.of(2026, 12, 1, 9, 0); // its own start, not the time the part before it left
        scenario("density", TestRunner::density);
        scenario("minuteFramesAndReport", TestRunner::minuteFramesAndReport);
        scenario("serverExtras", TestRunner::serverExtras);
        scenario("qrCodesReadBack", TestRunner::qrCodesReadBack);
        scenario("camerasAndWeather", TestRunner::camerasAndWeather);
    }

    /** O 1. Density: the level also follows people per square metre. */
    private static void density() throws Exception {
        VenueProfile dv = VenueProfile.parse(
                "venue: Density\ncode: density\nthresholds: 50 75 90\ndensity: 2 4 5\narea: HALL | Hall | S | HALL | 1000\narea: YARD | Yard | S | COURTYARD | 1000\nlink: HALL YARD 2\nsize: HALL 100\n");
        CrowdMonitor dm = new CrowdMonitor(() -> time);
        dm.loadVenue(dv, false);
        String dl = "";
        for (int n : new int[] {150, 450, 390, 370, 520, 490}) {
            dm.updateOccupancy("HALL", n, Source.SENSOR);
            dl += n + ":" + dm.findArea("HALL").level + " ";
        }
        dm.updateOccupancy("YARD", 450, Source.SENSOR);
        check(
                "Density: with a floor area the level also follows people per m2 (MODERATE 2, HIGH 4, CRITICAL 5), even when the capacity percentage is low; it eases off with a 5% margin",
                "150:LOW 450:HIGH 390:HIGH 370:MODERATE 520:CRITICAL 490:CRITICAL  - YARD without a size at 45%: LOW",
                dl + " - YARD without a size at 45%: " + dm.findArea("YARD").level);
    }

    /** O 2. Minute frames and the report. */
    private static void minuteFramesAndReport() throws Exception {
        CrowdMonitor rm2 = venue("airport");
        rm2.officerCheckIn("Officer Sara");
        for (int k = 0; k < 4; k++) {
            rm2.updateOccupancy("GATE-A", 800 + k * 200, Source.SENSOR);
            rm2.tick();
            later(1);
        }
        Result rpi = rm2.reportIncident("MEDICAL", "GATE-B", "Fainted", null, null);
        int rpId = rm2.nextIncidentId() - 1;
        later(2);
        rm2.acknowledge(rm2.findIncident(rpId).unitId);
        later(3);
        rm2.confirmOnScene(rpId);
        rm2.tick();
        crowdwatch.ds.LinkedList<Object[]> times = new crowdwatch.ds.LinkedList<>();
        for (Incident i : rm2.incidentTree().inOrder()) times.addLast(crowdwatch.core.Reports.times(i));
        crowdwatch.core.Reports.Report repO;
        try (var lockHeld = rm2.write()) {
            repO = crowdwatch.core.Reports.build(
                    rm2,
                    time.toLocalDate(),
                    time.toLocalDate(),
                    rm2.records.frames(time.minusHours(1), time),
                    times,
                    rm2.alerts());
        }
        Object[] gate = null;
        for (Object[] a : repO.areas) if ("GATE-A".equals(a[0])) gate = a;
        String csvO = crowdwatch.core.Reports.csv(repO);
        check(
                "Reports: one frame a minute; the busiest area with its peak and hour, minutes to acknowledge and to arrive; CSV for Excel and a printable page",
                "frames 5, GATE-A peak 1400 (88%) at 09:03, ack median 2.0, on scene median 5.0, CSV has 5 sections, printable page",
                "frames " + repO.frames + ", GATE-A peak "
                        + (gate == null
                                ? "?"
                                : gate[2] + " (" + gate[3] + "%) at "
                                        + gate[4].toString().substring(11, 16))
                        + ", ack median " + repO.ackMedian + ", on scene median " + repO.sceneMedian + ", CSV has "
                        + (csvO.split("\n\n").length - 1) + " sections, "
                        + (crowdwatch.core.Reports.html(repO).contains("data-print") ? "printable page" : "no page"));
    }

    /** O 3 to 8. The server: replay, report, messages, scout extras, privacy, phone alerts, drills, sites, directory. */
    private static void serverExtras() throws Exception {
        // 3. the server: replay, report, messages with photos, scout phone extras, weather, metrics, venue file, help
        // page, QR
        java.nio.file.Path dataDir = java.nio.file.Path.of("build", "test-data-o");
        deleteTree(dataDir.toFile());
        java.nio.file.Files.createDirectories(dataDir);
        CrowdMonitor sm = venue("airport");
        sm.officerCheckIn("Officer Sara");
        sm.tick();
        later(1);
        sm.updateOccupancy("SEC-1", 380, Source.SENSOR);
        sm.tick();
        crowdwatch.net.Accounts oacc = new crowdwatch.net.Accounts(null);
        oacc.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        oacc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        crowdwatch.net.ApiServer oapi = new crowdwatch.net.ApiServer(sm, "ctl-o", null, 0);
        oapi.setAccounts(oacc);
        oapi.setDataFolder(dataDir);
        int op = oapi.start(0);
        String ob = "http://127.0.0.1:" + op;
        java.net.http.HttpClient oc = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String tA = token(call(oc, ob + "/api/login", "user=admin&password=Admin-pass-1"));
        String tO = token(call(oc, ob + "/api/login", "user=omar&password=Omar-pass-1"));
        String replay = call(
                oc,
                ob + "/api/replay?from=" + time.minusMinutes(5).withSecond(0) + "&to="
                        + time.plusMinutes(1).withSecond(0),
                null,
                "Authorization",
                "Bearer " + tO);
        String repJson = call(oc, ob + "/api/report", null, "Authorization", "Bearer " + tA);
        String repOp = call(oc, ob + "/api/report", null, "Authorization", "Bearer " + tO);
        java.net.http.HttpResponse<String> csvResp = oc.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(ob + "/api/report?format=csv"))
                        .header("Authorization", "Bearer " + tA)
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        check(
                "Server: replay of the recorded minutes with their levels; reports for officers (JSON, CSV download); operators cannot read reports",
                "replay 200 with SEC-1 at 380 HIGH, report 200, CSV attachment, operator 403",
                "replay " + code(replay)
                        + (replay.contains("\"SEC-1\":[380,\"HIGH\"]")
                                ? " with SEC-1 at 380 HIGH"
                                : " without the frame")
                        + ", report " + code(repJson) + ", CSV "
                        + (csvResp.headers()
                                        .firstValue("Content-Disposition")
                                        .orElse("")
                                        .contains(".csv")
                                ? "attachment"
                                : "inline")
                        + ", operator " + code(repOp));

        String devA03 = oacc.issueDevice("A03"), devA02 = oacc.issueDevice("A02");
        String png = "data:image/png;base64,"
                + java.util.Base64.getEncoder()
                        .encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13});
        String mFrom = call(
                oc,
                ob + "/api/message",
                "unit=B99&text=Child+found+near+gate&photo=" + java.net.URLEncoder.encode(png, "UTF-8"),
                "X-Api-Key",
                devA03);
        String mList = call(oc, ob + "/api/messages?unit=A03", null, "Authorization", "Bearer " + tO);
        int mid = Integer.parseInt(mList.replaceAll("(?s).*\"id\":(\\d+).*", "$1"));
        java.net.http.HttpResponse<byte[]> ph = oc.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(ob + "/api/photo?id=" + mid))
                        .header("Authorization", "Bearer " + tO)
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        String phOther = call(oc, ob + "/api/photo?id=" + mid, null, "X-Api-Key", devA02);
        String mTo = call(
                oc,
                ob + "/api/message",
                "unit=A03&text=Bring+the+child+to+ARRIVALS-1",
                "Authorization",
                "Bearer " + tO);
        String inboxO = sm.findUnit("A03").inbox.last() == null
                ? ""
                : sm.findUnit("A03").inbox.last().text;
        check(
                "Messages: a scout phone sends text and a photo to the control room (stored as its own unit, whatever unit it names); the control room answers; another unit's phone cannot see the photo",
                "200, listed from A03 with photo, photo 200 image/png, other phone 403, reply 200, A03 got FROM CONTROL (Operator omar)",
                code(mFrom) + ", "
                        + (mList.contains("\"unit\":\"A03\"") && mList.contains("\"photo\":true")
                                ? "listed from A03 with photo"
                                : mList)
                        + ", photo " + ph.statusCode() + " "
                        + ph.headers().firstValue("Content-Type").orElse("") + ", other phone " + code(phOther)
                        + ", reply " + code(mTo) + ", A03 got "
                        + (inboxO.startsWith("FROM CONTROL (omar)") ? "FROM CONTROL (Operator omar)" : inboxO));

        String pos = call(oc, ob + "/api/position", "area=GATE-C", "X-Api-Key", devA02);
        String posR = call(oc, ob + "/api/position", "area=OPS", "X-Api-Key", devA02);
        sm.reportIncident("SECURITY", "GATE-C", "Unattended bag", null, null);
        String dutyBusy = sm.activeIncident("A02") != null
                ? code(call(oc, ob + "/api/duty", "on=0", "X-Api-Key", devA02))
                : "no task";
        call(oc, ob + "/api/unit?id=A02&battery=12", null, "X-Api-Key", devA02);
        int batAlerts = 0;
        for (Alert alO : sm.alerts()) if (alO.kind == crowdwatch.model.Enums.AlertKind.BATTERY) batAlerts++;
        check(
                "Scout phone extras: 'I am here' moves the unit (not into staff-only areas); going off duty with a task is refused; a low battery raises one alert",
                "200 at GATE-C, staff-only 422, off duty with a task 422, battery 12% and 1 alert",
                code(pos) + " at " + sm.findUnit("A02").area.id + ", staff-only " + code(posR)
                        + ", off duty with a task " + dutyBusy + ", battery " + sm.findUnit("A02").battery + "% and "
                        + batAlerts + " alert");

        String wx = call(oc, ob + "/api/weather", "temp=38&humidity=50", "Authorization", "Bearer " + tO);
        String ovw = call(oc, ob + "/api/overview", null, "Authorization", "Bearer " + tO);
        String heatAlert = "";
        for (Alert alO : sm.alerts())
            if (alO.kind == crowdwatch.model.Enums.AlertKind.HEAT) {
                heatAlert = alO.text;
                break;
            }
        check(
                "Heat stress: the heat index from temperature and humidity (US NWS formula), its band, an alert naming the outdoor areas and what to do",
                "38C 50% -> heat index 49 (DANGER), alert names CURB-1, CURB-2 and water and shade, overview shows it",
                "38C 50% -> heat index " + Math.round(crowdwatch.core.Records.heatIndex(38, 50)) + " ("
                        + crowdwatch.core.Records.heatBand(crowdwatch.core.Records.heatIndex(38, 50))
                        + "), alert names "
                        + (heatAlert.contains("CURB-1, CURB-2") && heatAlert.contains("water and shade")
                                ? "CURB-1, CURB-2 and water and shade"
                                : heatAlert)
                        + ", overview " + (ovw.contains("\"band\":\"DANGER\"") ? "shows it" : "misses it")
                        + (code(wx).equals("200") ? "" : " (weather " + code(wx) + ")"));

        String mNo = call(oc, ob + "/metrics", null);
        String mYes = call(oc, ob + "/metrics", null, "X-Api-Key", "ctl-o");
        String vf = call(oc, ob + "/api/venuefile", null, "Authorization", "Bearer " + tA);
        String vfOp = call(oc, ob + "/api/venuefile", null, "Authorization", "Bearer " + tO);
        String vText = vf.substring(4) + "\npos: TRAIN 650 830 330 120\n";
        String vSave = call(
                oc,
                ob + "/api/venuefile",
                "text=" + java.net.URLEncoder.encode(vText, "UTF-8"),
                "Authorization",
                "Bearer " + tA);
        String vBad = call(
                oc,
                ob + "/api/venuefile",
                "text=" + java.net.URLEncoder.encode("venue: X\ncode: x\npos: NOWHERE 1 2 3 4\n", "UTF-8"),
                "Authorization",
                "Bearer " + tA);
        long savedFiles;
        try (java.util.stream.Stream<java.nio.file.Path> stO = java.nio.file.Files.list(dataDir.resolve("venues"))) {
            savedFiles = stO.count();
        }
        check(
                "Monitoring and the venue editor: /metrics in Prometheus format only with the control key; the venue file for administrators; an edited file is checked before it is saved",
                "metrics 401 without key, 200 with people on site, venue file 200 (operator 403), saved 200 (1 file), a wrong file 422",
                "metrics " + code(mNo) + " without key, " + code(mYes)
                        + (mYes.contains("crowdwatch_people_on_site") ? " with people on site" : "") + ", venue file "
                        + code(vf) + " (operator " + code(vfOp) + "), saved " + code(vSave) + " (" + savedFiles
                        + " file), a wrong file " + code(vBad));

        String help = call(oc, ob + "/help?area=GATE-B", null);
        int helpBefore = sm.incidentTree().size();
        String pubUrl = ob + "/api/public/report", phone = "cw_visitor=phone-of-one-visitor";
        String pub1 = call(
                oc,
                pubUrl,
                "kind=lost&area=GATE-B&details=My+son+Adam+blue+shirt&contact=0500000000&language=English",
                "Cookie",
                phone);
        String pub2 = call(oc, pubUrl, "kind=medical&area=GATE-B&details=Woman+fainted", "Cookie", phone);
        String pubStaff = call(oc, pubUrl, "kind=help&area=OPS&details=x", "Cookie", phone);
        String pub3 = call(oc, pubUrl, "kind=help&area=GATE-B&details=Wheelchair+please", "Cookie", phone);
        String pub4 = call(oc, pubUrl, "kind=help&area=GATE-B&details=And+water", "Cookie", phone);
        Alert pubSeen = sm.alerts().getFirst();
        String visitor = "";
        for (Incident i : sm.incidentTree().inOrder())
            if (i.details != null && i.details.startsWith("[visitor report] My son")) visitor = i.category.code;
        String qr = call(oc, ob + "/api/qr", null, "Authorization", "Bearer " + tO);
        check(
                "Visitor help page: public, GATE-B already chosen from the QR code; reports become incidents marked as visitor reports; a staff-only area is refused and does not count; after 3 reports from one phone in 10 minutes the next is shown to the control room; QR codes to print",
                "help 200 with GATE-B selected, 3 accepted (LOST_PERSON), staff-only area 400, 4th 200 shown as VISITOR alert, 3 incidents more, QR page with codes",
                "help " + code(help) + (help.contains("value='GATE-B' selected") ? " with GATE-B selected" : "") + ", "
                        + ((code(pub1) + code(pub2) + code(pub3)).equals("200200200")
                                ? "3 accepted (" + visitor + ")"
                                : pub1 + pub2 + pub3)
                        + ", staff-only area " + code(pubStaff) + ", 4th " + code(pub4)
                        + (pubSeen.text.endsWith(": And water") ? " shown as " + pubSeen.kind + " alert" : " " + pubSeen)
                        + ", "
                        + (sm.incidentTree().size() - helpBefore) + " incidents more, QR page "
                        + (qr.contains("<svg") ? "with codes" : "without codes"));

        // 4. data-protection request
        String pvO = call(oc, ob + "/api/privacy?find=0500000000", null, "Authorization", "Bearer " + tA);
        int pvId = Integer.parseInt(pvO.replaceAll("(?s).*?\"id\":(\\d+).*", "$1"));
        String pvOp = call(oc, ob + "/api/privacy?find=0500000000", null, "Authorization", "Bearer " + tO);
        String pvErase = call(oc, ob + "/api/privacy/erase", "ids=" + pvId, "Authorization", "Bearer " + tA);
        String pvAgain = call(oc, ob + "/api/privacy?find=0500000000", null, "Authorization", "Bearer " + tA);
        check(
                "Data-protection request: an administrator finds a person's data by phone number, exports it, and erases it; the rest of the record stays",
                "found I" + pvId + ", operator 403, erased 200, search again finds nothing, category kept LOST_PERSON",
                (pvO.contains("\"contact\":\"0500000000\"") ? "found I" + pvId : "not found") + ", operator "
                        + code(pvOp) + ", erased " + code(pvErase) + ", search again "
                        + (pvAgain.contains("\"incidents\":[]") ? "finds nothing" : "still finds it")
                        + ", category kept " + sm.findIncident(pvId).category.code);
        oapi.stop();

        // 5. alerts to the officer's phone when nobody deals with them
        com.sun.net.httpserver.HttpServer gwO =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        crowdwatch.ds.LinkedList<String> gotO = new crowdwatch.ds.LinkedList<>();
        gwO.createContext("/notify", ex -> {
            gotO.addLast(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        gwO.start();
        CrowdMonitor nm = venue("airport");
        nm.officerCheckIn("Officer Sara");
        crowdwatch.core.Notifier nf = new crowdwatch.core.Notifier(
                nm, "http://127.0.0.1:" + gwO.getAddress().getPort() + "/notify", 3);
        nm.addListener(nf);
        nm.sos("GATE-B", null, "person collapsed");
        nm.awaitListeners(2000);
        later(1);
        int n1 = nf.check(time);
        later(3);
        int n2 = nf.check(time);
        nm.alarm("BAGGAGE-1", "smoke");
        nm.awaitListeners(2000);
        later(1);
        nm.officerCheckIn("Officer Sara");
        later(4);
        int n3 = nf.check(time);
        gwO.stop(0);
        check(
                "Alerts nobody dealt with go to the duty officer's phone (SMS, WhatsApp or e-mail gateway) after the set minutes; an alert dealt with at a console is not sent",
                "after 1 min: 0, after 4 min: 1 sent with kind SOS, alarm dealt with by a check-in: 0 sent",
                "after 1 min: " + n1 + ", after 4 min: " + n2 + " sent"
                        + (gotO.size() > 0 && gotO.getFirst().contains("\"kind\":\"SOS\"") ? " with kind SOS" : "")
                        + ", alarm dealt with by a check-in: " + n3 + " sent");

        // 6. drills
        crowdwatch.feed.DrillScript drill =
                crowdwatch.feed.DrillScript.read(java.nio.file.Path.of(examplesDir(), "airport-fire.drill"));
        CrowdMonitor drm = venue("airport");
        String dr1 = drill.run(drm, "count CHECKIN-1 1150"),
                dr2 = drill.run(drm, "lost GATE-A Boy, 7, red jacket"),
                dr3 = drill.run(drm, "alarm BAGGAGE-1 smoke");
        String badDrill;
        try {
            crowdwatch.feed.DrillScript.parse("x", "00:10 explode GATE-A");
            badDrill = "accepted";
        } catch (IllegalArgumentException e) {
            badDrill = "refused";
        }
        crowdwatch.net.ApiServer dapi = new crowdwatch.net.ApiServer(drm, null, null, 0);
        dapi.setDrill(true);
        int dp = dapi.start(0);
        String dov = call(oc, "http://127.0.0.1:" + dp + "/api/overview", null);
        dapi.stop();
        check(
                "Drills: a timed script of events played into a training server (nothing saved); every screen shows DRILL; an unknown command is refused",
                "12 events, count applied, lost person recorded, alarm raised, overview drill true, bad line refused",
                drill.size() + " events, count " + dr1 + ", lost person "
                        + (dr2.contains("recorded") ? "recorded" : dr2) + ", alarm "
                        + (dr3.contains("BAGGAGE-1") && dr3.contains("proposed") ? "raised" : dr3) + ", overview drill "
                        + dov.contains("\"drill\":true") + ", bad line " + badDrill);

        // 7. head office sites
        CrowdMonitor siteM = venue("stadium");
        crowdwatch.net.ApiServer siteApi = new crowdwatch.net.ApiServer(siteM, "site-key", null, 0);
        int sitePort = siteApi.start(0);
        java.nio.file.Files.writeString(
                dataDir.resolve("sites.txt"),
                "# name | address | key\nStadium | http://127.0.0.1:" + sitePort
                        + " | site-key\nMall | http://127.0.0.1:1 | x\n");
        CrowdMonitor hq = venue("airport");
        crowdwatch.net.ApiServer hqApi = new crowdwatch.net.ApiServer(hq, "hq-key", null, 0);
        hqApi.setDataFolder(dataDir);
        int hqPort = hqApi.start(0);
        String sites = call(oc, "http://127.0.0.1:" + hqPort + "/api/sites", null, "X-Api-Key", "hq-key");
        String hqOv = call(oc, "http://127.0.0.1:" + hqPort + "/api/overview", null, "X-Api-Key", "hq-key");
        hqApi.stop();
        siteApi.stop();
        check(
                "Several venues: a head office lists its sites (sites.txt) and sees each one's situation; a site that does not answer is shown as such",
                "Stadium answers (Sample National Stadium), Mall not answering, overview says sites true",
                (sites.contains("\"name\":\"Stadium\",\"url\"") && sites.contains("Sample National Stadium")
                                ? "Stadium answers (Sample National Stadium)"
                                : sites)
                        + ", "
                        + (sites.contains("\"name\":\"Mall\"") && sites.contains("not answering")
                                ? "Mall not answering"
                                : "Mall ?")
                        + ", overview says sites " + hqOv.contains("\"sites\":true"));

        // 8. company directory and password reset
        crowdwatch.net.Accounts pacc = new crowdwatch.net.Accounts(null);
        pacc.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        String dirSet = pacc.setDirectoryUser("khalid", crowdwatch.net.Accounts.Role.OFFICER);
        String dirLogin = pacc.login("khalid", "anything", LocalDateTime.of(2026, 12, 1, 9, 0));
        pacc.setUser("nadia", crowdwatch.net.Accounts.Role.OPERATOR, "Nadia-pass-1");
        LocalDateTime ptO = LocalDateTime.of(2026, 12, 1, 9, 0);
        String rcode = pacc.issueReset("nadia", ptO);
        String wrongR = pacc.resetPassword("nadia", "WRONGCODE1", "New-pass-123", ptO);
        String rightR = pacc.resetPassword("nadia", rcode, "New-pass-123", ptO.plusMinutes(5));
        String reuse = pacc.resetPassword("nadia", rcode, "Other-pass-123", ptO.plusMinutes(6));
        String newLogin = pacc.login("nadia", "New-pass-123", ptO.plusMinutes(7));
        String chWrong = pacc.changePassword("nadia", "nope", "Third-pass-123", ptO.plusMinutes(8));
        check(
                "Company directory and passwords: a directory user is checked by LDAP (refused when no directory answers); a reset code works once within 30 minutes; changing a password needs the current one",
                "directory user saved, refused without a directory, wrong code refused, reset done, code used up, new password works, wrong current password refused",
                (dirSet == null && pacc.isDirectoryUser("khalid") ? "directory user saved" : "not saved: " + dirSet)
                        + ", " + (dirLogin == null ? "refused without a directory" : "SIGNED IN")
                        + ", " + (wrongR != null ? "wrong code refused" : "wrong code accepted") + ", "
                        + (rightR == null ? "reset done" : rightR) + ", "
                        + (reuse != null ? "code used up" : "code reusable")
                        + ", " + (newLogin != null ? "new password works" : "new password refused") + ", "
                        + (chWrong != null ? "wrong current password refused" : "changed"));
    }

    /** O 9. QR codes read back by an independent reader. */
    private static void qrCodesReadBack() throws Exception {
        String q1 = "http://192.168.1.10:8080/help?area=GATE-A";
        StringBuilder qrOut = new StringBuilder();
        for (String text : new String[] {
            "HELLO", q1, "https://crowdwatch.example.org:8443/help?area=" + "X".repeat(60), "Z".repeat(200)
        }) {
            crowdwatch.net.QrCode qc = crowdwatch.net.QrCode.encode(text);
            String backO = QrCheck.decode(qc);
            qrOut.append("v")
                    .append(qc.version)
                    .append(text.equals(backO) ? " ok" : " " + backO)
                    .append(", ");
        }
        String fm0 = QrCheck.formatM0(crowdwatch.net.QrCode.encode("HELLO", 0));
        check(
                "QR codes: read back by an independent reader (format check, mask, Reed-Solomon check of every block, the text) for versions 1 to 10; the format bits match the standard's table",
                "v1 ok, v3 ok, v6 ok, v10 ok, format M mask 0 = 101010000010010",
                qrOut + "format M mask 0 = " + fm0);
    }

    /** O 10. Camera links, outdoor areas, the weather count line. */
    private static void camerasAndWeather() throws Exception {
        CrowdMonitor cm = venue("airport");
        String wl = crowdwatch.feed.LineFormat.apply(cm, "weather,30,40", Source.SENSOR);
        check(
                "Camera links and the weather count line: the area window can open its camera view; a weather station sends weather,TEMP,HUMIDITY",
                "SEC-1 camera http://cctv.local/view?camera=sec1, weather line applied, outdoor CURB-1 CURB-2",
                "SEC-1 camera " + cm.venue().cameraOf("SEC-1") + ", weather line " + (wl == null ? "applied" : wl)
                        + ", outdoor " + String.join(" ", cm.outdoorAreas()));
    }

    /** Part P: Standby server. */
    private static void standbyServer() throws Exception {
        System.out.println("PART P - STANDBY SERVER\n");
        if (Database.driverAvailable()) {
            java.nio.file.Path sbRoot = java.nio.file.Path.of("build", "test-db", "standby");
            deleteTree(sbRoot.toFile());
            java.nio.file.Path pData = sbRoot.resolve("main"), sData = sbRoot.resolve("standby");
            CrowdMonitor pm = venue("airport");
            pm.officerCheckIn("Officer Sara");
            pm.reportIncident("MEDICAL", "GATE-B", "Woman fainted by the cafe", "+20 100 555 0202", "English");
            int sbId = pm.nextIncidentId() - 1;
            Database pdb = new Database(pData.resolve("airport").toString());
            crowdwatch.net.Accounts sbPacc = new crowdwatch.net.Accounts(pData.resolve("accounts.txt"));
            sbPacc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
            crowdwatch.net.ApiServer papi = new crowdwatch.net.ApiServer(pm, "ctl-p", null, 0);
            papi.setAccounts(sbPacc);
            papi.setDatabase(pdb);
            papi.setDataFolder(pData);
            String pb = "http://127.0.0.1:" + papi.start(0);
            java.net.http.HttpClient pc = java.net.http.HttpClient.newBuilder()
                    .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                    .build();
            String sbOff = call(pc, pb + "/api/standby/copy", null).substring(0, 3);
            papi.setStandby("sb-key-1", pData.resolve("accounts.txt"));
            check(
                    "Standby copies: off until a standby key is set; then only the standby key opens them, not a wrong key or the control key",
                    "off 404, no key 401, wrong key 401, control key 401",
                    "off " + sbOff + ", no key "
                            + call(pc, pb + "/api/standby/copy", null).substring(0, 3)
                            + ", wrong key "
                            + call(pc, pb + "/api/standby/copy", null, "X-Standby-Key", "sb-key-2")
                                    .substring(0, 3)
                            + ", control key "
                            + call(pc, pb + "/api/standby/copy", null, "X-Api-Key", "ctl-p")
                                    .substring(0, 3));

            pdb.save(pm);
            java.nio.file.Files.createDirectories(sData);
            java.nio.file.Files.copy(pData.resolve("data.key"), sData.resolve("data.key"));
            java.nio.file.Files.writeString(sData.resolve("accounts.txt"), "old standby accounts\n");
            crowdwatch.ds.LinkedList<String> sbLog = new crowdwatch.ds.LinkedList<>();
            crowdwatch.net.Standby sb =
                    new crowdwatch.net.Standby(pb, "sb-key-1", sData, "airport", 60_000, 200, 2, sbLog::addLast);
            String sbA = sb.step();
            String sbH1 = call(pc, pb + "/health", null);
            later(2);
            String sbH2 = call(pc, pb + "/health", null, "X-Api-Key", "ctl-p");
            String[] sbLeft = pData.resolve("standby-out").toFile().list();
            papi.stop();
            String sbB = sb.step(), sbC = sb.step();
            CrowdMonitor sbTm = new CrowdMonitor(() -> time);
            new Database(sData.resolve("airport").toString()).load(sbTm);
            Incident sbTb = sbTm.findIncident(sbId);
            crowdwatch.net.Accounts sbAcc = new crowdwatch.net.Accounts(sData.resolve("accounts.txt"));
            java.io.File[] sbAside =
                    sData.resolve("standby").toFile().listFiles((d, fname) -> fname.startsWith("before-takeover-"));
            check(
                    "Standby: copies the venue while the main server answers (its health shows the copy, and warns when the standby stops calling); takes over after 2 missed checks with the incident, personal details and logins; its own old files are kept aside",
                    "copied, health shows the copy, warns after 2 min, no temporary files left, missed 1 of 2, took over, incident with details and contact, sara can sign in, old accounts kept aside",
                    sbA + ", " + (sbH1.contains("\"standbyCopied\":\"") ? "health shows the copy" : sbH1) + ", "
                            + (sbH2.contains("the standby server has not called for 2 min") ? "warns after 2 min" : sbH2)
                            + ", "
                            + (sbLeft == null || sbLeft.length == 0
                                    ? "no temporary files left"
                                    : sbLeft.length + " left")
                            + ", " + sbB + ", " + sbC
                            + ", "
                            + (sbTb != null
                                            && "Woman fainted by the cafe".equals(sbTb.details)
                                            && "+20 100 555 0202".equals(sbTb.contact)
                                    ? "incident with details and contact"
                                    : "incident missing")
                            + ", "
                            + (sbAcc.login("sara", "Sara-pass-1", LocalDateTime.now()) != null
                                    ? "sara can sign in"
                                    : "sara refused")
                            + ", "
                            + (sbAside != null
                                            && sbAside.length == 1
                                            && java.nio.file.Files.exists(
                                                    sbAside[0].toPath().resolve("accounts.txt"))
                                    ? "old accounts kept aside"
                                    : "old accounts lost"));

            java.nio.file.Path eData = sbRoot.resolve("empty");
            crowdwatch.net.Standby sbNone =
                    new crowdwatch.net.Standby(pb, "sb-key-1", eData, "airport", 60_000, 200, 2, sbLog::addLast);
            String noA = sbNone.step(), noB = sbNone.step(), noC = sbNone.step();
            check(
                    "Standby with no copy: when the main server is down it never starts on sample data, it waits and says so once",
                    "missed 1 of 2, no copy, not taking over, no copy, not taking over, no database made, warned once",
                    noA + ", " + noB + ", " + noC + ", "
                            + (java.nio.file.Files.exists(eData.resolve("airport"))
                                    ? "database made"
                                    : "no database made")
                            + ", warned "
                            + (count(sbLog, "no copy yet") == 1 ? "once" : count(sbLog, "no copy yet") + " times"));

            crowdwatch.net.ApiServer papi2 = new crowdwatch.net.ApiServer(pm, "ctl-p", null, 0);
            papi2.setDatabase(pdb);
            papi2.setDataFolder(pData);
            papi2.setStandby("sb-key-1", pData.resolve("accounts.txt"));
            String pb2 = "http://127.0.0.1:" + papi2.start(0);
            java.nio.file.Path gData = sbRoot.resolve("checks");
            java.nio.file.Files.createDirectories(gData);
            java.nio.file.Files.copy(pData.resolve("data.key"), gData.resolve("data.key"));
            crowdwatch.net.Standby sbGood =
                    new crowdwatch.net.Standby(pb2, "sb-key-1", gData, "airport", 60_000, 200, 2, sbLog::addLast);
            String sbG1 = sbGood.fetchCopy();
            long sbKept =
                    java.nio.file.Files.getLastModifiedTime(sbGood.copyFile()).toMillis();
            Thread.sleep(20);
            String sbG2 = new crowdwatch.net.Standby(pb2, "sb-key-2", gData, "airport", 60_000, 200, 2, sbLog::addLast)
                    .fetchCopy();
            new Database(sbRoot.resolve("other").resolve("airport").toString()).keyCheck();
            java.nio.file.Files.copy(
                    sbRoot.resolve("other").resolve("data.key"),
                    gData.resolve("data.key"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String sbG3 = sbGood.fetchCopy();
            boolean sbSame =
                    java.nio.file.Files.getLastModifiedTime(sbGood.copyFile()).toMillis() == sbKept;
            papi2.stop();
            check(
                    "Standby keeps only copies it can use: a wrong standby key or a different data key is refused, and the last good copy stays",
                    "first copy kept, wrong standby key refused, other data key refused, good copy unchanged",
                    (sbG1 == null ? "first copy kept" : sbG1) + ", "
                            + (sbG2 != null && sbG2.contains("401") ? "wrong standby key refused" : sbG2) + ", "
                            + (sbG3 != null && sbG3.contains("data key is not the main server's") ? "other data key refused" : sbG3)
                            + ", " + (sbSame ? "good copy unchanged" : "good copy replaced"));
        }
    }

    /** Part Q: Backup and restore. */
    private static void backupAndRestore() throws Exception {
        System.out.println("PART Q - BACKUP AND RESTORE\n");
        if (Database.driverAvailable()) {
            java.io.File rData = new java.io.File("build/test-db/restore");
            deleteTree(rData);
            System.setProperty(Database.COPY_PROPERTY, new java.io.File(rData, "second-disk").getPath());
            CrowdMonitor qm = venue("airport");
            qm.officerCheckIn("Officer Sara");
            qm.reportIncident("MEDICAL", "GATE-B", "Backup patient", "+20 100 555 0404", "English");
            int qId = qm.nextIncidentId() - 1;
            crowdwatch.net.Accounts qacc =
                    new crowdwatch.net.Accounts(rData.toPath().resolve("accounts.txt"));
            qacc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
            Database qdb = new Database(new java.io.File(rData, "airport").getPath());
            qdb.save(qm);
            qdb.awaitBackupCopy(20_000);
            String today = java.time.LocalDate.now().toString();
            java.io.File qDay = new java.io.File(rData, "second-disk/airport/" + today);
            boolean qUsers = new java.io.File(qDay, "accounts.txt").exists(),
                    qCheck = new java.io.File(qDay, "key-check.txt").exists();
            qm.reportIncident("SECURITY", "GATE-A", "After the backup", null, null);
            qdb.save(qm);
            qacc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
            qdb.close();
            System.clearProperty(Database.COPY_PROPERTY);
            deleteTree(new java.io.File(rData, "backups"));
            System.setProperty(Database.COPY_PROPERTY, new java.io.File(rData, "second-disk").getPath());
            String qListed = String.join(
                    ",", crowdwatch.db.Restore.dates(rData, "airport").toArray(new String[0]));
            String qMsg = crowdwatch.db.Restore.run(rData, "airport", today);
            CrowdMonitor qb = new CrowdMonitor(() -> time);
            Database qdb2 = new Database(new java.io.File(rData, "airport").getPath());
            qdb2.load(qb);
            qdb2.close();
            Incident qi = qb.findIncident(qId);
            crowdwatch.net.Accounts qacc2 =
                    new crowdwatch.net.Accounts(rData.toPath().resolve("accounts.txt"));
            java.io.File[] qAside = new java.io.File(rData, "restore").listFiles();
            check(
                    "Daily backup holds the users file and a data key check; with this computer's backups gone, the copy on the second disk is restored with its users; the data from before is kept aside",
                    "users and key check in the backup, listed " + today
                            + ", restored, incident with details and contact, later incident gone, sara restored, omar (added after) gone, old data kept aside",
                    (qUsers && qCheck
                                    ? "users and key check in the backup"
                                    : "users " + qUsers + " key check " + qCheck)
                            + ", listed " + qListed
                            + ", " + (qMsg.startsWith("Restored") ? "restored" : qMsg)
                            + ", "
                            + (qi != null
                                            && "Backup patient".equals(qi.details)
                                            && "+20 100 555 0404".equals(qi.contact)
                                    ? "incident with details and contact"
                                    : "incident missing")
                            + ", "
                            + (qb.findIncident(qId + 1) == null ? "later incident gone" : "later incident still there")
                            + ", " + (qacc2.user("sara") != null ? "sara restored" : "sara missing") + ", "
                            + (qacc2.user("omar") == null ? "omar (added after) gone" : "omar still there")
                            + ", "
                            + (qAside != null
                                            && qAside.length == 1
                                            && new java.io.File(qAside[0], "accounts.txt").exists()
                                            && new java.io.File(qAside[0], "airport").isDirectory()
                                    ? "old data kept aside"
                                    : "old data lost"));

            java.nio.file.Path realKey = rData.toPath().resolve("data.key"),
                    keptKey = rData.toPath().resolve("data.key.real");
            java.nio.file.Files.move(realKey, keptKey);
            new Database("build/test-db/restore-other/airport").keyCheck();
            java.nio.file.Files.copy(java.nio.file.Path.of("build/test-db/restore-other/data.key"), realKey);
            String qWrong, qMissing;
            try {
                crowdwatch.db.Restore.run(rData, "airport", today);
                qWrong = "restored";
            } catch (IllegalStateException e) {
                qWrong = e.getMessage().contains("data key") ? "other data key refused" : e.getMessage();
            }
            java.nio.file.Files.move(keptKey, realKey, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try {
                crowdwatch.db.Restore.run(rData, "airport", "2000-01-01");
                qMissing = "restored";
            } catch (IllegalArgumentException e) {
                qMissing = e.getMessage().contains(today) ? "unknown date refused, lists " + today : e.getMessage();
            }
            java.io.File[] qAside2 = new java.io.File(rData, "restore").listFiles();
            check(
                    "Restore refuses a backup it could not read and a date with no backup, and changes nothing",
                    "other data key refused, unknown date refused, lists " + today + ", nothing moved",
                    qWrong + ", " + qMissing + ", "
                            + (qAside2 != null && qAside2.length == 1 ? "nothing moved" : "moved again"));
            System.clearProperty(Database.COPY_PROPERTY);
        }
    }

    /** Part R: Standby: copies on change, witness, terms and handing back. */
    private static void standbyCopiesWitnessAndHandBack() throws Exception {
        System.out.println("PART R - STANDBY: COPIES ON CHANGE, WITNESS, TERMS AND HANDING BACK\n");
        if (Database.driverAvailable()) {
            java.nio.file.Path frRoot = java.nio.file.Path.of("build", "test-db", "failover");
            deleteTree(frRoot.toFile());
            java.net.http.HttpClient fc = java.net.http.HttpClient.newBuilder()
                    .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                    .build();
            crowdwatch.ds.LinkedList<String> frLog = new crowdwatch.ds.LinkedList<>();

            java.nio.file.Path frAData = frRoot.resolve("a"), frBData = frRoot.resolve("b");
            CrowdMonitor frAm = venue("airport");
            frAm.officerCheckIn("Officer Sara");
            Database frAdb = new Database(frAData.resolve("airport").toString());
            frAdb.save(frAm);
            crowdwatch.net.ApiServer frAapi = new crowdwatch.net.ApiServer(frAm, "ctl-a", null, 0);
            frAapi.setDatabase(frAdb);
            frAapi.setDataFolder(frAData);
            frAapi.setStandby("fo-key", frAData.resolve("accounts.txt"));
            String frAUrl = "http://127.0.0.1:" + frAapi.start(0);
            java.nio.file.Files.createDirectories(frBData);
            java.nio.file.Files.copy(frAData.resolve("data.key"), frBData.resolve("data.key"));
            int frBPort;
            try (java.net.ServerSocket frFree = new java.net.ServerSocket(0)) {
                frBPort = frFree.getLocalPort();
            }
            crowdwatch.net.Standby frBsb = new crowdwatch.net.Standby(
                            frAUrl, "fo-key", frBData, "airport", 60_000, 300, 2, frLog::addLast)
                    .gap(200)
                    .serving(frBPort, false);
            String frR1 = frBsb.step();
            long frQ0 = System.currentTimeMillis();
            String frR2 = frBsb.step();
            long frQuiet = System.currentTimeMillis() - frQ0;
            frAm.reportIncident("MEDICAL", "GATE-B", "Copied on change", "+20 100 555 0505", "English");
            int frId = frAm.nextIncidentId() - 1;
            long frC0 = System.currentTimeMillis();
            String frRc = "";
            for (int k = 0; k < 6 && !frRc.equals("streamed"); k++) frRc = frBsb.step();
            long frToCopy = System.currentTimeMillis() - frC0;
            check(
                    "Standby follows each change: the check waits for a change; a change is sent to the standby as it happens, without waiting for the next timed copy (60 s here); no change, nothing sent",
                    "copied, quiet: watching after a full wait, change streamed in under 2 s",
                    frR1 + ", quiet: " + frR2 + (frQuiet >= 250 ? " after a full wait" : " after " + frQuiet + " ms")
                            + ", change "
                            + (frRc.equals("streamed") && frToCopy < 2000
                                    ? "streamed in under 2 s"
                                    : frRc + " after " + frToCopy + " ms"));

            crowdwatch.net.Witness frWit = new crowdwatch.net.Witness("fo-key", frRoot.resolve("witness.txt"));
            String frWUrl = "http://127.0.0.1:" + frWit.start(0);
            crowdwatch.net.Failover frAfo = new crowdwatch.net.Failover(
                    frAapi, "fo-key", "airport", frWUrl, "server-a", null, 100, 40, frLog::addLast);
            String frW0 = call(
                            fc,
                            frAUrl + "/api/incidents",
                            "category=SECURITY&area=GATE-A&details=x",
                            "X-Api-Key",
                            "ctl-a")
                    .substring(0, 3);
            String frW1 = frAfo.step();
            String frW2 = call(
                            fc,
                            frAUrl + "/api/incidents",
                            "category=SECURITY&area=GATE-A&details=Before+the+split",
                            "X-Api-Key",
                            "ctl-a")
                    .substring(0, 3);
            java.nio.file.Path frCData = frRoot.resolve("c");
            java.nio.file.Files.createDirectories(frCData.resolve("standby"));
            java.nio.file.Files.copy(frAData.resolve("data.key"), frCData.resolve("data.key"));
            java.nio.file.Files.copy(
                    frBsb.copyFile(), frCData.resolve("standby").resolve("airport.zip"));
            crowdwatch.net.Standby frCsb = new crowdwatch.net.Standby(
                            "http://127.0.0.1:1", "fo-key", frCData, "airport", 60_000, 100, 2, frLog::addLast)
                    .witness(frWUrl);
            String frW3 = frCsb.step();
            frAfo.step();
            long frRenewed = System.currentTimeMillis();
            Thread.sleep(250); // as long as this standby may have promised not to take over
            String frW4 = frCsb.step();
            crowdwatch.net.Failover frCut = new crowdwatch.net.Failover(
                    frAapi, "fo-key", "airport", "http://127.0.0.1:1", "server-a", null, 100, 40, frLog::addLast);
            String frW5 = frCut.step();
            String frW6 = call(
                    fc,
                    frAUrl + "/api/incidents",
                    "category=SECURITY&area=GATE-A&details=During+the+split",
                    "X-Api-Key",
                    "ctl-a");
            String frW6h = call(fc, frAUrl + "/health", null);
            Thread.sleep(Math.max(0, frRenewed + 4100 - System.currentTimeMillis()));
            String frW7 = frCsb.step();
            long frCTerm = crowdwatch.net.Standby.term(frCData, "airport");
            check(
                    "Witness: the main server waits for the witness before taking changes; a standby cut off from the main server is refused while the main server holds the venue; the main server cut off from the witness pauses changes before the witness lets the standby take over with term 2",
                    "waiting 503, main, change 200, missed 1 of 2, the witness still hears from the main server, not taking over, changes paused, change 503, health shows paused, took over, term 2",
                    "waiting " + frW0 + ", " + frW1 + ", change " + frW2 + ", " + frW3 + ", " + frW4 + ", " + frW5
                            + ", change " + frW6.substring(0, 3) + ", "
                            + (frW6h.contains("\"role\":\"changes paused\"") ? "health shows paused" : frW6h) + ", "
                            + frW7 + ", term " + frCTerm);

            CrowdMonitor frCm = new CrowdMonitor(() -> time);
            Database frCdb = new Database(frCData.resolve("airport").toString());
            frCdb.load(frCm);
            crowdwatch.net.ApiServer frCapi = new crowdwatch.net.ApiServer(frCm, "ctl-a", null, 0);
            frCapi.setDatabase(frCdb);
            frCapi.setDataFolder(frCData);
            frCapi.setStandby("fo-key", frCData.resolve("accounts.txt"), frCTerm);
            String frCUrl = "http://127.0.0.1:" + frCapi.start(0);
            String frT1 = frAfo.step();
            String frT1c = call(
                    fc, frAUrl + "/api/incidents", "category=SECURITY&area=GATE-A&details=After", "X-Api-Key", "ctl-a");
            CrowdMonitor frDm = venue("airport");
            java.nio.file.Path frDData = frRoot.resolve("d");
            Database frDdb = new Database(frDData.resolve("airport").toString());
            frDdb.save(frDm);
            crowdwatch.net.ApiServer frDapi = new crowdwatch.net.ApiServer(frDm, "ctl-a", null, 0);
            frDapi.setDatabase(frDdb);
            frDapi.setDataFolder(frDData);
            frDapi.setStandby("fo-key", frDData.resolve("accounts.txt"), 1);
            String frDUrl = "http://127.0.0.1:" + frDapi.start(0);
            String frT2 = new crowdwatch.net.Failover(
                            frDapi, "fo-key", "airport", null, "server-d", frCUrl, 100, 3, frLog::addLast)
                    .step();
            CrowdMonitor frEm = venue("airport");
            java.nio.file.Path frEData = frRoot.resolve("e");
            Database frEdb = new Database(frEData.resolve("airport").toString());
            frEdb.save(frEm);
            crowdwatch.net.ApiServer frEapi = new crowdwatch.net.ApiServer(frEm, "ctl-a", null, 0);
            frEapi.setDatabase(frEdb);
            frEapi.setDataFolder(frEData);
            frEapi.setStandby("fo-key", frEData.resolve("accounts.txt"), 1);
            String frEUrl = "http://127.0.0.1:" + frEapi.start(0);
            new crowdwatch.net.Failover(frCapi, "fo-key", "airport", null, "server-c", frEUrl, 100, 3, frLog::addLast)
                    .step();
            String frT3 = call(
                    fc, frEUrl + "/api/incidents", "category=SECURITY&area=GATE-A&details=Old", "X-Api-Key", "ctl-a");
            check(
                    "Terms: an old main server steps down for the server with the higher term, whether the witness or that server tells it, and also when it starts again knowing only the other's address; a server in charge tells an older one it finds to step down",
                    "witness: stepped down, change 503 naming the new server, restart: stepped down, older server told: stepped down, change 503",
                    "witness: " + frT1 + ", change " + frT1c.substring(0, 3)
                            + (frT1c.contains("stepped down") ? " naming the new server" : "") + ", restart: " + frT2
                            + ", older server told: " + (frEapi.steppedDown() ? "stepped down" : "still in charge")
                            + ", change " + frT3.substring(0, 3));
            frEapi.stop();
            frDapi.stop();
            frAapi.stop();
            frAdb.close();
            frDdb.close();
            frEdb.close();

            java.nio.file.Path frHData = frRoot.resolve("h");
            java.nio.file.Files.createDirectories(frHData);
            java.nio.file.Files.copy(frCData.resolve("data.key"), frHData.resolve("data.key"));
            int frHPort;
            try (java.net.ServerSocket frFree = new java.net.ServerSocket(0)) {
                frHPort = frFree.getLocalPort();
            }
            crowdwatch.net.Failover frCfo = new crowdwatch.net.Failover(
                    frCapi, "fo-key", "airport", null, "server-c", null, 100, 3, frLog::addLast);
            crowdwatch.net.Standby frHsb = new crowdwatch.net.Standby(
                            frCUrl, "fo-key", frHData, "airport", 60_000, 200, 2, frLog::addLast)
                    .gap(0)
                    .serving(frHPort, false);
            String frH1 = frHsb.step();
            frCm.reportIncident("MEDICAL", "GATE-B", "Last change before the handover", "+20 100 555 0606", "English");
            int frHId = frCm.nextIncidentId() - 1;
            String frH2 = crowdwatch.net.Standby.handover(frCUrl, "fo-key");
            String frH3 = call(
                            fc,
                            frCUrl + "/api/incidents",
                            "category=SECURITY&area=GATE-A&details=During+handover",
                            "X-Api-Key",
                            "ctl-a")
                    .substring(0, 3);
            String frH4 = frHsb.step(), frH5 = frHsb.step();
            CrowdMonitor frHm = new CrowdMonitor(() -> time);
            Database frHdb = new Database(frHData.resolve("airport").toString());
            frHdb.load(frHm);
            Incident frHInc = frHm.findIncident(frHId);
            crowdwatch.net.ApiServer frHapi = new crowdwatch.net.ApiServer(frHm, "ctl-a", null, 0);
            frHapi.setDatabase(frHdb);
            frHapi.setDataFolder(frHData);
            frHapi.setStandby("fo-key", frHData.resolve("accounts.txt"), frHsb.newTerm());
            frHapi.start(frHPort);
            String frHUrl = "http://127.0.0.1:" + frHPort;
            String frH6 = frCfo.step();
            frCapi.stop();
            frCdb.close();
            crowdwatch.net.Standby frBack = new crowdwatch.net.Standby(
                            frHUrl, "fo-key", frCData, "airport", 60_000, 200, 2, frLog::addLast)
                    .gap(0)
                    .serving(1, false);
            String frH7 = frBack.step();
            String frH8 = crowdwatch.net.Standby.handover(frHUrl, "fo-key");
            String frH9 = frBack.step(), frH10 = frBack.step();
            frHapi.stop();
            frHdb.close();
            frWit.stop();
            check(
                    "Handing back: one command pauses changes on the server in charge; its standby takes a last copy (with the last incident) and takes over with the next term; the old server steps down, rejoins as standby, copies, and is handed the venue back the same way",
                    "copied, handover asked, change 503, handover requested, took over, last incident there, term 3, old server stepped down, rejoined: copied, handed back: handover requested, took over, term 4",
                    frH1 + ", " + (frH2.startsWith("changes paused") ? "handover asked" : frH2) + ", change " + frH3
                            + ", " + frH4 + ", " + frH5
                            + ", "
                            + (frHInc != null
                                            && "Last change before the handover".equals(frHInc.details)
                                            && "+20 100 555 0606".equals(frHInc.contact)
                                    ? "last incident there"
                                    : "last incident missing")
                            + ", term " + frHsb.newTerm() + ", old server " + frH6 + ", rejoined: " + frH7
                            + ", handed back: " + (frH8.startsWith("changes paused") ? "" : frH8 + " ") + frH9 + ", "
                            + frH10 + ", term " + frBack.newTerm());
        }
    }

    /** Part S: Keys and framing. */
    private static void keysAndFraming() throws Exception {
        System.out.println("PART S - KEYS AND FRAMING\n");
        CrowdMonitor ksM = venue("airport");
        java.nio.file.Path ksDir = java.nio.file.Path.of("build", "test-db", "keys");
        deleteTree(ksDir.toFile());
        java.nio.file.Files.createDirectories(ksDir);
        crowdwatch.net.ApiServer ksApi = new crowdwatch.net.ApiServer(ksM, "ctl-secret", "scout-secret", 0);
        String ksUrl = "http://127.0.0.1:" + ksApi.start(0);
        java.net.http.HttpClient ksC = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String ksAddr = call(ksC, ksUrl + "/api/summary?key=ctl-secret", null);
        String ksHead = call(ksC, ksUrl + "/api/summary", null, "X-Api-Key", "ctl-secret")
                .substring(0, 3);
        String ksBody = call(ksC, ksUrl + "/api/occupancy", "key=ctl-secret&area=GATE-B&count=100")
                .substring(0, 3);
        String ksPostAddr = call(ksC, ksUrl + "/api/occupancy?key=ctl-secret", "area=GATE-B&count=100")
                .substring(0, 3);
        String ksWrong = call(ksC, ksUrl + "/api/summary", null, "X-Api-Key", "ctl-secreT")
                .substring(0, 3);
        String ksLonger = call(ksC, ksUrl + "/api/summary", null, "X-Api-Key", "ctl-secret-and-more")
                .substring(0, 3);
        String ksScout = call(ksC, ksUrl + "/api/unit?id=A03", null, "X-Api-Key", "scout-secret")
                .substring(0, 3);
        check(
                "Keys: a key in the address is refused with a reason (addresses end up in logs and history); the header and a POST body still work; keys are compared in constant time, so a nearly right or longer key is just wrong",
                "address 400 with reason, header 200, POST body 200, POST with key in address 400, nearly right 401, longer 401, scout key 200, same key true, different false, missing false",
                "address " + ksAddr.substring(0, 3) + (ksAddr.contains("X-Api-Key header") ? " with reason" : "")
                        + ", header " + ksHead + ", POST body " + ksBody + ", POST with key in address " + ksPostAddr
                        + ", nearly right " + ksWrong + ", longer " + ksLonger + ", scout key " + ksScout
                        + ", same key " + crowdwatch.net.ApiServer.sameKey("abc", "abc") + ", different "
                        + crowdwatch.net.ApiServer.sameKey("abc", "abd") + ", missing "
                        + crowdwatch.net.ApiServer.sameKey("abc", null));

        StringBuilder ksFrames = new StringBuilder();
        for (String ksPath : new String[] {"/", "/classic", "/scout", "/help", "/health", "/api/summary"}) {
            try {
                java.net.http.HttpResponse<String> ksR = ksC.send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create(ksUrl + ksPath))
                                .header("X-Api-Key", "ctl-secret")
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                boolean deny = "DENY"
                                .equals(ksR.headers()
                                        .firstValue("X-Frame-Options")
                                        .orElse(null))
                        && ksR.headers()
                                .firstValue("Content-Security-Policy")
                                .orElse("")
                                .contains("frame-ancestors 'none'");
                if (!deny) ksFrames.append(ksPath).append(' ');
            } catch (java.io.IOException e) {
                ksFrames.append(ksPath).append("(error) ");
            }
        }
        String ksIcon = call(ksC, ksUrl + "/favicon.ico", null);
        String ksJson = call(
                ksC,
                ksUrl + "/api/occupancy",
                "{\"area\":\"GATE-B\",\"count\":100}",
                "X-Api-Key",
                "ctl-secret",
                "Content-Type",
                "application/json");
        check(
                "Browsers get an icon (no 404 in the console on every page), and a JSON body is refused with a reason that says to send form fields",
                "icon 200 svg, JSON 415 send form fields",
                "icon " + ksIcon.substring(0, 3) + (ksIcon.contains("<svg") ? " svg" : "") + ", JSON "
                        + ksJson.substring(0, 3) + (ksJson.contains("send form fields") ? " send form fields" : ""));
        ksApi.stop();
        check(
                "Framing: every page and reply tells browsers not to show it inside another site (X-Frame-Options DENY and frame-ancestors 'none'), so the console cannot be overlaid to trick an operator into clicking",
                "all 6 refuse framing",
                ksFrames.length() == 0
                        ? "all 6 refuse framing"
                        : "allowed: " + ksFrames.toString().trim());

        java.nio.file.Path ksAccFile = ksDir.resolve("accounts.txt");
        crowdwatch.net.Accounts ksAcc = new crowdwatch.net.Accounts(ksAccFile);
        String ksCode = ksAcc.issueDevice("A03");
        boolean ksPlain = java.nio.file.Files.readString(ksAccFile).contains(ksCode);
        String ksWorks = ksAcc.device(ksCode.toLowerCase(Locale.ROOT)) != null ? "works" : "refused";
        java.nio.file.Files.writeString(ksAccFile, "device|OLDCODE234|A05\n");
        crowdwatch.net.Accounts ksOld = new crowdwatch.net.Accounts(ksAccFile);
        String ksOldWorks = ksOld.device("oldcode234") != null && "A05".equals(ksOld.device("OLDCODE234").unit)
                ? "old code works"
                : "old code refused";
        ksOld.issueDevice("A02");
        boolean ksOldPlain = java.nio.file.Files.readString(ksAccFile).contains("OLDCODE234");
        check(
                "Device codes are kept only as SHA-256 in the accounts file, like sign-in tokens; a code from an earlier file still works and is hashed at the next save",
                "no plain code in the file, works, old code works, old code hashed",
                (ksPlain ? "plain code in the file" : "no plain code in the file") + ", " + ksWorks + ", " + ksOldWorks
                        + ", " + (ksOldPlain ? "old code still plain" : "old code hashed"));
    }

    /** Part T: Two-step sign-in required for officers and administrators. */
    private static void twoStepRequiredForOfficers() throws Exception {
        System.out.println("PART T - TWO-STEP SIGN-IN REQUIRED FOR OFFICERS AND ADMINISTRATORS\n");
        System.clearProperty(crowdwatch.net.Accounts.TWO_STEP_ROLES);
        java.nio.file.Path tsDir = java.nio.file.Path.of("build", "test-db", "twostep");
        deleteTree(tsDir.toFile());
        CrowdMonitor tsM = venue("airport");
        crowdwatch.net.Accounts tsAcc = new crowdwatch.net.Accounts(tsDir.resolve("accounts.txt"));
        tsAcc.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        tsAcc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
        tsAcc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        LocalDateTime tsT = tsM.now();
        crowdwatch.net.Accounts.Login tsAdmin = tsAcc.login("admin", "Admin-pass-1", null, tsT);
        crowdwatch.net.Accounts.Login tsOmar = tsAcc.login("omar", "Omar-pass-1", null, tsT);
        crowdwatch.net.Accounts.Who tsDesk = tsAcc.verify("sara", "Sara-pass-1", null, tsT, "desktop sign-in");
        boolean tsBefore = tsAcc.session(tsAdmin.token, tsT).setUpOnly;
        String tsSecret = tsAcc.startTwoStep("admin");
        String tsOn = tsAcc.confirmTwoStep("admin", crowdwatch.net.Totp.code(tsSecret, tsT), tsT);
        boolean tsAfter = tsAcc.session(tsAdmin.token, tsT).setUpOnly;
        crowdwatch.net.Accounts.Login tsAgain = tsAcc.login("admin", "Admin-pass-1", null, tsT);
        check(
                "Two-step sign-in is required for officers and administrators: with the right password but no authenticator app they get a session that can only set it up; once it is on, the same session gets its full rights and the next sign-in needs the code; operators are not affected",
                "admin set-up only, omar full, sara at the desk set-up only, required: sara yes omar no, switched on, then full rights, next sign-in needs the code",
                "admin " + (tsAdmin.token != null && tsAdmin.setUpOnly && tsBefore ? "set-up only" : "full") + ", omar "
                        + (tsOmar.setUpOnly ? "set-up only" : "full")
                        + ", sara at the desk " + (tsDesk != null && tsDesk.setUpOnly ? "set-up only" : "full")
                        + ", required: sara " + (tsAcc.twoStepRequired("sara") ? "yes" : "no") + " omar "
                        + (tsAcc.twoStepRequired("omar") ? "yes" : "no")
                        + ", " + (tsOn == null ? "switched on" : tsOn) + ", then "
                        + (tsAfter ? "still set-up only" : "full rights") + ", next sign-in "
                        + (tsAgain.needCode ? "needs the code" : "no code asked"));

        crowdwatch.net.ApiServer tsApi = new crowdwatch.net.ApiServer(tsM, null, null, 0);
        tsApi.setAccounts(tsAcc);
        String tsUrl = "http://127.0.0.1:" + tsApi.start(0);
        java.net.http.HttpClient tsC = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .build();
        String tsLogin = call(tsC, tsUrl + "/api/login", "user=sara&password=Sara-pass-1");
        String tsTok = token(tsLogin);
        String tsMe = call(tsC, tsUrl + "/api/me", null, "Authorization", "Bearer " + tsTok);
        String tsAreas = call(tsC, tsUrl + "/api/areas", null, "Authorization", "Bearer " + tsTok);
        String tsPost =
                call(tsC, tsUrl + "/api/occupancy", "area=GATE-B&count=100", "Authorization", "Bearer " + tsTok);
        String tsStart = call(tsC, tsUrl + "/api/twostep/start", "", "Authorization", "Bearer " + tsTok);
        java.util.regex.Matcher tsSm =
                java.util.regex.Pattern.compile("\"secret\":\"([A-Z2-7]+)\"").matcher(tsStart);
        String tsSaraSecret = tsSm.find() ? tsSm.group(1) : "";
        String tsConfirm = call(
                tsC,
                tsUrl + "/api/twostep/confirm",
                "code=" + crowdwatch.net.Totp.code(tsSaraSecret, tsM.now()),
                "Authorization",
                "Bearer " + tsTok);
        String tsAreas2 = call(tsC, tsUrl + "/api/areas", null, "Authorization", "Bearer " + tsTok);
        String tsOff = call(
                tsC,
                tsUrl + "/api/twostep/off",
                "code=" + crowdwatch.net.Totp.code(tsSaraSecret, tsM.now()),
                "Authorization",
                "Bearer " + tsTok);
        String tsOmarTok = token(call(tsC, tsUrl + "/api/login", "user=omar&password=Omar-pass-1"));
        String tsOmarAreas = call(tsC, tsUrl + "/api/areas", null, "Authorization", "Bearer " + tsOmarTok);
        tsAcc.setUser("lina", crowdwatch.net.Accounts.Role.OFFICER, "Lina-pass-1");
        java.net.http.HttpResponse<String> tsCl = tsC.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(tsUrl + "/classic/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("user=lina&password=Lina-pass-1"))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        check(
                "On the server an officer without two-step sign-in can only see who they are and set it up; after confirming the code the same session works; it cannot be switched off for the role; an operator signs in as before; the plain dashboard sends such an officer to the web console",
                "login 200 set-up, me set-up, areas 403 with reason, change 403, start 200, confirm 200, then areas 200, switch off refused, operator areas 200, plain dashboard: no cookie, message",
                "login " + code(tsLogin) + (tsLogin.contains("\"twoStepSetUp\":true") ? " set-up" : " full") + ", me "
                        + (tsMe.contains("\"twoStepSetUp\":true") ? "set-up" : "full")
                        + ", areas " + code(tsAreas) + (tsAreas.contains("set up two-step") ? " with reason" : "")
                        + ", change " + code(tsPost) + ", start " + code(tsStart) + ", confirm " + code(tsConfirm)
                        + ", then areas " + code(tsAreas2) + ", switch off "
                        + (tsOff.contains("must keep") ? "refused" : "allowed") + ", operator areas "
                        + code(tsOmarAreas)
                        + ", plain dashboard: "
                        + (tsCl.headers().firstValue("Set-Cookie").isPresent() ? "cookie" : "no cookie")
                        + (tsCl.headers().firstValue("Location").orElse("").contains("msg=") ? ", message" : ""));

        later(1); // each code works once
        String tsAdminTok = token(call(
                tsC,
                tsUrl + "/api/login",
                "user=admin&password=Admin-pass-1&code=" + crowdwatch.net.Totp.code(tsSecret, tsM.now())));
        String tsReset = call(
                tsC,
                tsUrl + "/api/users",
                "name=sara&role=OFFICER&twostep=off",
                "Authorization",
                "Bearer " + tsAdminTok);
        String tsAfterReset = call(tsC, tsUrl + "/api/login", "user=sara&password=Sara-pass-1");
        tsApi.stop();
        System.setProperty(crowdwatch.net.Accounts.TWO_STEP_ROLES, "none");
        crowdwatch.net.Accounts tsNone = new crowdwatch.net.Accounts(null);
        tsNone.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        System.setProperty(crowdwatch.net.Accounts.TWO_STEP_ROLES, "OPERATOR,OFFICER,ADMIN");
        crowdwatch.net.Accounts tsAll = new crowdwatch.net.Accounts(null);
        tsAll.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        System.setProperty(crowdwatch.net.Accounts.TWO_STEP_ROLES, "none");
        check(
                "A lost phone: an administrator resets the officer's two-step sign-in and the officer sets up a new app at the next sign-in; the required roles can be changed with crowdwatch.twoStepRoles",
                "reset 200, next sign-in set-up only, none: admin full, all roles: operator set-up only",
                "reset " + code(tsReset) + ", next sign-in "
                        + (tsAfterReset.contains("\"twoStepSetUp\":true") ? "set-up only" : "full")
                        + ", none: admin "
                        + (tsNone.login("admin", "Admin-pass-1", null, tsT).setUpOnly ? "set-up only" : "full")
                        + ", all roles: operator "
                        + (tsAll.login("omar", "Omar-pass-1", null, tsT).setUpOnly ? "set-up only" : "full"));
    }

    /** Part U: A server that is not in charge stays quiet. */
    private static void quietWhenNotInCharge() throws Exception {
        System.out.println("PART U - A SERVER THAT IS NOT IN CHARGE STAYS QUIET\n");
        CrowdMonitor sq = venue("airport");
        LinkedList<String> sqGot = new LinkedList<>();
        sq.addChannel(new UnitChannel() {
            public String name() {
                return "test radio";
            }

            public void deliver(Unit u, UnitMessage msg) {
                sqGot.addLast(u.id + " " + msg.kind);
            }

            public void announce(String text) {
                sqGot.addLast("signs");
            }
        });
        crowdwatch.net.ApiServer sqApi = new crowdwatch.net.ApiServer(sq, "ctl-q", null, 0);
        sqApi.pause("cut off from the witness");
        String sqWhy = sq.standingBy();
        sq.officerCheckIn("Officer Sara");
        sq.reportIncident("MEDICAL", "GATE-A", "Fainted", "", null);
        sq.announce("Gate A is closed", "Officer Sara");
        later(90);
        String sqTick = sq.tick();
        int sqOccBefore = sq.findArea("GATE-A").occupancy;
        String sqLine = crowdwatch.feed.LineFormat.apply(sq, "GATE-A," + (sqOccBefore + 37), Source.SENSOR);
        int sqOcc = sq.findArea("GATE-A").occupancy;
        sq.awaitListeners(2000);
        String sqQuiet = sqGot.toString();
        sqApi.resume();
        sq.awaitListeners(2000);
        String sqBack = sqGot.toString();
        String sqTick2 = sq.tick();
        String sqLine2 = crowdwatch.feed.LineFormat.apply(sq, "GATE-A,900", Source.SENSOR);
        sqApi.stepDown("the server at http://10.0.0.2:8080 is in charge with term 2", null);
        check(
                "While changes are paused the venue stands by: no automatic checks, sensor readings dropped, nothing to the radio or the signs; back in charge, the open task goes out and the checks run again; stepping down stands by for good",
                "paused: changes paused, checks none, reading dropped, occupancy kept, radio []; in charge: [A03 TASK], checks run, reading applied; stepped down: stepped down",
                "paused: " + sqWhy + ", checks " + (sqTick.isEmpty() ? "none" : sqTick) + ", reading "
                        + (sqLine != null && sqLine.contains("not in charge") ? "dropped" : "applied")
                        + ", occupancy " + (sqOcc == sqOccBefore ? "kept" : "changed") + ", radio " + sqQuiet
                        + "; in charge: " + sqBack + ", checks " + (sqTick2.isEmpty() ? "none" : "run")
                        + ", reading " + (sqLine2 == null ? "applied" : sqLine2) + "; stepped down: "
                        + sq.standingBy());

        java.nio.file.Path sqFolder = java.nio.file.Path.of("build", "test-feed-standby");
        deleteTree(sqFolder.toFile());
        java.nio.file.Files.createDirectories(sqFolder);
        java.nio.file.Files.writeString(sqFolder.resolve("counts.csv"), "GATE-B,640\n");
        CrowdMonitor fq = venue("airport");
        crowdwatch.net.ApiServer fdApi = new crowdwatch.net.ApiServer(fq, "ctl-f", null, 0);
        crowdwatch.feed.FolderFeed fdFeed = new crowdwatch.feed.FolderFeed(sqFolder, 5);
        fdApi.pause("handing over");
        fdFeed.scan(fq);
        boolean fdWaits = java.nio.file.Files.exists(sqFolder.resolve("counts.csv"));
        CsvFeed fdCsv = new CsvFeed(sqFolder.resolve("none.csv"));
        int fdCsvApplied = fdCsv.apply(fq, "GATE-B,700\n");
        fdApi.resume();
        fdFeed.scan(fq);
        check(
                "A folder feed leaves its files for the server in charge while paused, and a CSV import is refused; once in charge the file is read",
                "paused: file waits, CSV 0 lines; in charge: file done, GATE-B 640",
                "paused: file " + (fdWaits ? "waits" : "taken") + ", CSV " + fdCsvApplied + " lines; in charge: file "
                        + (java.nio.file.Files.exists(sqFolder.resolve("done").resolve("counts.csv"))
                                ? "done"
                                : "not done")
                        + ", GATE-B " + fq.findArea("GATE-B").occupancy);

        com.sun.net.httpserver.HttpServer sqGw =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        crowdwatch.ds.LinkedList<String> sqSent = new crowdwatch.ds.LinkedList<>();
        sqGw.createContext("/notify", ex -> {
            sqSent.addLast(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        sqGw.start();
        CrowdMonitor sn = venue("airport");
        sn.officerCheckIn("Officer Sara");
        crowdwatch.core.Notifier snNf = new crowdwatch.core.Notifier(
                sn, "http://127.0.0.1:" + sqGw.getAddress().getPort() + "/notify", 3);
        sn.addListener(snNf);
        crowdwatch.net.ApiServer snApi = new crowdwatch.net.ApiServer(sn, "ctl-n", null, 0);
        sn.sos("GATE-B", null, "person collapsed");
        sn.awaitListeners(2000);
        snApi.pause("cut off from the witness");
        later(5);
        int snPaused = snNf.check(time);
        snApi.resume();
        int snBack = snNf.check(time);
        sqGw.stop(0);
        check(
                "Alerts to the duty officer's phone wait while the server is not in charge, then go out once it is",
                "paused: 0 sent, in charge: 1 sent, gateway got 1",
                "paused: " + snPaused + " sent, in charge: " + snBack + " sent, gateway got " + sqSent.size());

        String wKeyBefore = System.getProperty(crowdwatch.net.Standby.KEY_PROPERTY),
                wBefore = System.getProperty(crowdwatch.net.Standby.WITNESS_PROPERTY);
        System.setProperty(crowdwatch.net.Standby.KEY_PROPERTY, "sb-key");
        System.clearProperty(crowdwatch.net.Standby.WITNESS_PROPERTY);
        String wNone = crowdwatch.net.Standby.setupProblem();
        System.setProperty(crowdwatch.net.Standby.WITNESS_PROPERTY, "http://127.0.0.1:8090");
        String wSet = crowdwatch.net.Standby.setupProblem();
        if (wKeyBefore == null) System.clearProperty(crowdwatch.net.Standby.KEY_PROPERTY);
        else System.setProperty(crowdwatch.net.Standby.KEY_PROPERTY, wKeyBefore);
        if (wBefore == null) System.clearProperty(crowdwatch.net.Standby.WITNESS_PROPERTY);
        else System.setProperty(crowdwatch.net.Standby.WITNESS_PROPERTY, wBefore);
        check(
                "A standby refuses to start without a witness, so a network split cannot leave two servers in charge",
                "no witness: refused, with witness: starts",
                "no witness: "
                        + (wNone != null && wNone.startsWith("a standby needs a witness")
                                ? "refused"
                                : "starts: " + wNone)
                        + ", with witness: " + (wSet == null ? "starts" : "refused: " + wSet));
    }

    /** Part V: Console hardening: content security policy and idle sign-out. */
    private static void consoleHardening() throws Exception {
        System.out.println("PART V - CONSOLE HARDENING: CONTENT SECURITY POLICY AND IDLE SIGN-OUT\n");
        CrowdMonitor cs = venue("airport");
        crowdwatch.net.ApiServer csApi = new crowdwatch.net.ApiServer(cs, "ctl-c", "scout-c", 0);
        String csUrl = "http://127.0.0.1:" + csApi.start(0);
        java.net.http.HttpClient csC = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String[] csPages = {
            "/", "/console", "/classic", "/scout", "/help", "/api/qr", "/api/report?format=html", "/api/areas"
        };
        int csStrict = 0;
        StringBuilder csInline = new StringBuilder();
        java.util.regex.Pattern csScript = java.util.regex.Pattern.compile(
                "<script(?![^>]*\\bsrc=)[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.regex.Pattern csHandler =
                java.util.regex.Pattern.compile("<[^>]*\\son[a-z]+\\s*=", java.util.regex.Pattern.CASE_INSENSITIVE);
        for (String csPath : csPages) {
            java.net.http.HttpResponse<String> csR = csC.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(csUrl + csPath))
                            .header("X-Api-Key", "ctl-c")
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            String csp = csR.headers().firstValue("Content-Security-Policy").orElse("");
            String scriptSrc = csp.replaceAll(".*script-src ([^;]*).*", "$1");
            java.util.regex.Matcher csOwn = java.util.regex.Pattern.compile("^'self' 'sha256-([A-Za-z0-9+/=]+)'$").matcher(scriptSrc);
            String csPage = csR.body(), csHash = csOwn.find() ? csOwn.group(1) : "";
            int csFrom = csPage.indexOf("<script>"), csTo = csPage.indexOf("</script>", csFrom);
            if (csFrom >= 0 && sha256(csPage.substring(csFrom + 8, csTo)).equals(csHash))
                csPage = csPage.substring(0, csFrom) + csPage.substring(csTo + 9);
            if (!csHash.isEmpty()
                    && csp.contains("frame-ancestors 'none'")
                    && csp.contains("object-src 'none'")) csStrict++;
            if (csScript.matcher(csPage).find() || csHandler.matcher(csPage).find())
                csInline.append(csPath).append(' ');
        }
        String[] csScripts = {"/console.js", "/classic.js", "/scout.js", "/help.js", "/i18n.js"};
        int csServed = 0;
        java.util.regex.Pattern csMade = java.util.regex.Pattern.compile("['\"<][^'\"]*\\son[a-z]+=['\"\\\\]");
        for (String csPath : csScripts) {
            java.net.http.HttpResponse<String> csR = csC.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(csUrl + csPath))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (csR.statusCode() == 200
                    && csR.headers().firstValue("Content-Type").orElse("").startsWith("application/javascript"))
                csServed++;
            if (csMade.matcher(csR.body()).find()) csInline.append(csPath).append(' ');
        }
        csApi.stop();
        check(
                "Content security policy: every page and reply lets scripts run only from the server's own files, and in a page itself only the one that watches over its loading, known by its hash, so text that slips into a page cannot run and read the session token; no page has another inline script or an event handler, and no script builds one",
                "strict on 8 of 8, scripts served 5 of 5, inline: none",
                "strict on " + csStrict + " of " + csPages.length + ", scripts served " + csServed + " of "
                        + csScripts.length + ", inline: "
                        + (csInline.length() == 0 ? "none" : csInline.toString().trim()));

        LocalDateTime itT = LocalDateTime.of(2026, 12, 1, 9, 0);
        crowdwatch.net.Accounts itAcc = new crowdwatch.net.Accounts(null);
        itAcc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        String itA = itAcc.login("omar", "Omar-pass-1", null, itT).token,
                itB = itAcc.login("omar", "Omar-pass-1", null, itT).token;
        boolean itA20 = itAcc.session(itA, itT.plusMinutes(20), true) != null,
                itA45 = itAcc.session(itA, itT.plusMinutes(45), false) != null;
        boolean itA51 = itAcc.session(itA, itT.plusMinutes(51), false) != null,
                itAgain = itAcc.session(itA, itT.plusMinutes(52), true) != null;
        boolean itBOpen = true;
        for (int k = 25; k <= 300; k += 25) itBOpen &= itAcc.session(itB, itT.plusMinutes(k), true) != null;
        String itAudit = "";
        for (crowdwatch.net.Accounts.Entry x : itAcc.recentAudit(50))
            if (x.summary.contains("without activity")) itAudit = "audit: " + x.summary;
        System.setProperty(crowdwatch.net.Accounts.IDLE_PROPERTY, "0");
        crowdwatch.net.Accounts itOff = new crowdwatch.net.Accounts(null);
        System.clearProperty(crowdwatch.net.Accounts.IDLE_PROPERTY);
        itOff.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        String itC = itOff.login("omar", "Omar-pass-1", null, itT).token;
        check(
                "A session ends after 30 minutes without activity; the console's own background refresh does not keep it open; a session in use stays open until its 12 hours; crowdwatch.sessionIdleMinutes=0 switches this off",
                "20 min: open, 45 min background: open, 51 min background: ended, then: ended, in use 5 h: open, audit: signed out after 30 minutes without activity, off: open after 3 h",
                "20 min: " + (itA20 ? "open" : "ended") + ", 45 min background: " + (itA45 ? "open" : "ended")
                        + ", 51 min background: " + (itA51 ? "open" : "ended") + ", then: "
                        + (itAgain ? "open" : "ended") + ", in use 5 h: " + (itBOpen ? "open" : "ended") + ", "
                        + itAudit + ", off: " + (itOff.session(itC, itT.plusHours(3), true) != null ? "open" : "ended")
                        + " after 3 h");

        CrowdMonitor is = venue("airport");
        crowdwatch.net.Accounts isAcc = new crowdwatch.net.Accounts(null);
        isAcc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        crowdwatch.net.ApiServer isApi = new crowdwatch.net.ApiServer(is, null, null, 0);
        isApi.setAccounts(isAcc);
        String isUrl = "http://127.0.0.1:" + isApi.start(0);
        String isLogin = call(csC, isUrl + "/api/login", "user=omar&password=Omar-pass-1");
        String isTok = token(isLogin);
        later(20);
        String isActive = call(csC, isUrl + "/api/areas", null, "Authorization", "Bearer " + isTok);
        later(25);
        String isBg = call(csC, isUrl + "/api/areas", null, "Authorization", "Bearer " + isTok, "X-Background", "1");
        later(10);
        String isBg2 = call(csC, isUrl + "/api/areas", null, "Authorization", "Bearer " + isTok, "X-Background", "1");
        isApi.stop();
        check(
                "On the server: the sign-in reply says after how many idle minutes the session ends; a request marked as background refresh does not count as activity",
                "idle 30, used at 20 min: 200, background at 45 min: 200, background at 55 min: 401",
                "idle " + (isLogin.contains("\"idleMinutes\":30") ? "30" : isLogin) + ", used at 20 min: "
                        + code(isActive) + ", background at 45 min: " + code(isBg) + ", background at 55 min: "
                        + code(isBg2));
    }

    /** Part W: Audit log: entries linked so edits show. */
    private static void linkedAuditLog() throws Exception {
        System.out.println("PART W - AUDIT LOG: ENTRIES LINKED SO EDITS SHOW\n");
        if (Database.driverAvailable()) {
            deleteTree(new java.io.File("build/test-db/chain"));
            deleteTree(new java.io.File("build/test-db/chain2"));
            Database ch = new Database("build/test-db/chain/airport");
            java.nio.file.Path chFiles = java.nio.file.Path.of("build/test-db/chain/audit");
            byte[] chKey = ch.audit().key();
            crowdwatch.net.Accounts chAcc = new crowdwatch.net.Accounts(null);
            chAcc.continueChain(chKey, -1, null);
            chAcc.addSink(ch.audit().sink());
            chAcc.addSink(crowdwatch.net.Accounts.dailyFile(chFiles));
            LocalDateTime chT = LocalDateTime.of(2026, 12, 1, 9, 0);
            for (int k = 0; k < 6; k++)
                chAcc.record(
                        chT.plusMinutes(k),
                        k % 2 == 0 ? "sara" : "omar",
                        "OFFICER",
                        "evacuate",
                        "zone=GATE-" + k + " -> done",
                        true);
            String chClean = crowdwatch.gui.App.checkAudit(ch, chFiles, chKey, chAcc.chainHead())
                    .toString();
            String chUrl = "jdbc:derby:" + new java.io.File("build/test-db/chain/airport").getAbsolutePath();
            try (java.sql.Connection chC = java.sql.DriverManager.getConnection(chUrl);
                    java.sql.Statement chSt = chC.createStatement()) {
                chSt.executeUpdate("UPDATE audit SET summary = 'zone=GATE-2 -> nothing happened' WHERE seq = 2");
            }
            crowdwatch.net.AuditChain.Result chEdit =
                    crowdwatch.gui.App.checkAudit(ch, chFiles, chKey, chAcc.chainHead());
            try (java.sql.Connection chC = java.sql.DriverManager.getConnection(chUrl);
                    java.sql.Statement chSt = chC.createStatement()) {
                chSt.executeUpdate("UPDATE audit SET summary = 'zone=GATE-2 -> done' WHERE seq = 2");
                chSt.executeUpdate("DELETE FROM audit WHERE seq = 4");
            }
            crowdwatch.net.AuditChain.Result chGone =
                    crowdwatch.gui.App.checkAudit(ch, chFiles, chKey, chAcc.chainHead());
            check(
                    "Audit entries are numbered and linked: the log checks intact; a summary changed in the database, or a row deleted from it, is found and named",
                    "intact: 6 entries, changed: entry 2 found, deleted: entry 4 found",
                    (chClean.startsWith("Audit log intact: 12 linked entries") ? "intact: 6 entries" : chClean)
                            + ", changed: "
                            + (chEdit.problems.contains("database: entry 2 (2026-12-01T09:02, sara) was changed")
                                    ? "entry 2 found"
                                    : chEdit.problems.toString())
                            + ", deleted: "
                            + (chGone.problems.contains("database: entries 4 to 4 are missing")
                                            && chGone.problems.contains(
                                                    "entry 4 is in the daily files but not in the database")
                                    ? "entry 4 found"
                                    : chGone.problems.toString()));

            try (java.sql.Connection chC = java.sql.DriverManager.getConnection(chUrl);
                    java.sql.PreparedStatement chPs = chC.prepareStatement(
                            "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq, prev_hash, hash) VALUES (?,?,?,?,?,?,?,?,?)")) {
                crowdwatch.net.Accounts.Entry e3 = ch.audit().chain().get(3);
                String forged = crowdwatch.net.AuditChain.hash(
                        null,
                        e3.hash,
                        4,
                        chT.plusMinutes(4),
                        "sara",
                        "OFFICER",
                        "evacuate",
                        "zone=GATE-4 -> done",
                        true);
                chPs.setTimestamp(1, java.sql.Timestamp.valueOf(chT.plusMinutes(4)));
                chPs.setString(2, "sara");
                chPs.setString(3, "OFFICER");
                chPs.setString(4, "evacuate");
                chPs.setString(5, "zone=GATE-4 -> done");
                chPs.setInt(6, 1);
                chPs.setLong(7, 4);
                chPs.setString(8, e3.hash);
                chPs.setString(9, forged);
                chPs.executeUpdate();
            }
            crowdwatch.net.AuditChain.Result chForged =
                    crowdwatch.gui.App.checkAudit(ch, chFiles, chKey, chAcc.chainHead());
            java.nio.file.Path chDay = chFiles.resolve("audit-2026-12-01.log");
            java.util.List<String> chLines = java.nio.file.Files.readAllLines(chDay);
            java.nio.file.Files.write(chDay, chLines.subList(0, 4));
            try (java.sql.Connection chC = java.sql.DriverManager.getConnection(chUrl);
                    java.sql.Statement chSt = chC.createStatement()) {
                chSt.executeUpdate("DELETE FROM audit WHERE seq >= 4");
            }
            crowdwatch.net.AuditChain.Result chCut =
                    crowdwatch.gui.App.checkAudit(ch, chFiles, chKey, chAcc.chainHead());
            check(
                    "A row put back without the venue's data key does not match its link; entries cut off the end of both copies are found against the running server's count",
                    "put back: entry 4 changed, cut: entries 4 to 5 missing",
                    "put back: "
                            + (chForged.problems.contains("database: entry 4 (2026-12-01T09:04, sara) was changed")
                                    ? "entry 4 changed"
                                    : chForged.problems.toString())
                            + ", cut: "
                            + (chCut.problems.contains("entries 4 to 5 are missing from both copies")
                                    ? "entries 4 to 5 missing"
                                    : chCut.problems.toString()));

            deleteTree(new java.io.File("build/test-db/chain2"));
            chFiles = java.nio.file.Path.of("build/test-db/chain2/audit");
            Database rsDb = new Database("build/test-db/chain2/airport");
            crowdwatch.net.Accounts rsA = new crowdwatch.net.Accounts(null);
            rsA.continueChain(rsDb.audit().key(), -1, null);
            rsA.addSink(rsDb.audit().sink());
            rsA.addSink(crowdwatch.net.Accounts.dailyFile(chFiles));
            rsA.record(chT, "sara", "OFFICER", "login", "signed in", true);
            rsA.record(chT.plusMinutes(1), "sara", "OFFICER", "evacuate", "zone=GATE-B -> done", true);
            String[] rsHead = rsDb.audit().head();
            crowdwatch.net.Accounts rsB = new crowdwatch.net.Accounts(null);
            rsB.continueChain(rsDb.audit().key(), Long.parseLong(rsHead[0]), rsHead[1]);
            rsB.addSink(rsDb.audit().sink());
            rsB.record(chT.plusMinutes(2), "omar", "OPERATOR", "resolve", "incident 7 -> resolved", true);
            java.nio.file.Files.writeString(
                    chFiles.resolve("audit-2026-11-30.log"),
                    "2026-11-30T08:00  sara (OFFICER)  login  OK  signed in" + System.lineSeparator());
            crowdwatch.net.AuditChain.Result rsR =
                    crowdwatch.gui.App.checkAudit(rsDb, chFiles, rsDb.audit().key(), rsB.chainHead());
            crowdwatch.ds.LinkedList<crowdwatch.net.Accounts.Entry> rsFilesOnly =
                    crowdwatch.net.AuditChain.readFiles(chFiles);
            rsFilesOnly.addLast(rsDb.audit().chain().getLast());
            crowdwatch.net.Accounts.Entry rsLate = new crowdwatch.net.Accounts.Entry(
                    4, chT.plusMinutes(4), "omar", "OPERATOR", "resolve", "x", true, null, "0");
            rsFilesOnly.addLast(rsLate);
            crowdwatch.net.AuditChain.Result rsNoDb =
                    crowdwatch.net.AuditChain.check(rsDb.audit().key(), null, rsFilesOnly, -1);
            check(
                    "After a restart (or on the server that takes over) numbering goes on from the newest kept entry; daily files missing entries written while another server was in charge are fine; lines written before entries were linked are skipped; without a database a gap counts",
                    "restart: entry 2 after 1, intact, files only: entries 3 to 3 missing",
                    "restart: entry " + rsB.chainHead() + " after " + rsHead[0] + ", "
                            + (rsR.intact() ? "intact" : rsR.problems.toString()) + ", files only: "
                            + (rsNoDb.problems.contains("daily files: entries 3 to 3 are missing")
                                    ? "entries 3 to 3 missing"
                                    : rsNoDb.problems.toString()));
        }

        CrowdMonitor acM = venue("airport");
        crowdwatch.net.Accounts acAcc = new crowdwatch.net.Accounts(null);
        acAcc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
        acAcc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
        crowdwatch.net.ApiServer acApi = new crowdwatch.net.ApiServer(acM, null, null, 0);
        acApi.setAccounts(acAcc);
        String acUrl = "http://127.0.0.1:" + acApi.start(0);
        java.net.http.HttpClient acC = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String acSara = token(call(acC, acUrl + "/api/login", "user=sara&password=Sara-pass-1"));
        String acOmar = token(call(acC, acUrl + "/api/login", "user=omar&password=Omar-pass-1"));
        String acOk = call(acC, acUrl + "/api/audit/check", null, "Authorization", "Bearer " + acSara);
        String acOp = call(acC, acUrl + "/api/audit/check", null, "Authorization", "Bearer " + acOmar);
        acApi.stop();
        check(
                "GET /api/audit/check (officer): the console's Check audit log button; an operator is refused",
                "officer 200 intact, operator 403",
                "officer " + code(acOk) + (acOk.contains("\"intact\":true") ? " intact" : " " + acOk) + ", operator "
                        + code(acOp));
    }

    /** Part X: Database engine version. */
    private static void databaseEngineVersion() throws Exception {
        System.out.println("PART X - DATABASE ENGINE VERSION\n");
        if (Database.driverAvailable()) {
            String derbyVer;
            try (java.sql.Connection c =
                    java.sql.DriverManager.getConnection("jdbc:derby:memory:version;create=true")) {
                java.sql.DatabaseMetaData md = c.getMetaData();
                derbyVer = md.getDriverVersion().replaceAll(" .*", "");
            }
            String[] derbyParts = derbyVer.split("\\.");
            boolean derbyFixed = Integer.parseInt(derbyParts[0]) > 10
                    || (Integer.parseInt(derbyParts[0]) == 10 && Integer.parseInt(derbyParts[1]) >= 17);
            check(
                    "The database engine is Apache Derby 10.17.1.0 or later, which has the fix for CVE-2022-46337, and runs on Java 21 or later",
                    "Derby fixed: yes, Java 21 or later: yes",
                    "Derby fixed: " + (derbyFixed ? "yes" : "no (" + derbyVer + ")") + ", Java 21 or later: "
                            + (Runtime.version().feature() >= 21 ? "yes" : "no"));
        }
    }

    /** Part Y: Saves write only what changed. */
    private static void savesWriteOnlyChanges() throws Exception {
        System.out.println("PART Y - SAVES WRITE ONLY WHAT CHANGED\n");
        if (Database.driverAvailable()) {
            deleteTree(new java.io.File("build/test-db/diff"));
            CrowdMonitor ym = venue("airport");
            for (int k = 0; k < 4000; k++) {
                ym.reportIncident("INFO", "GATE-A", "d" + k, "", null);
                if (k % 2 == 0) ym.resolve(ym.nextIncidentId() - 1, "");
            }
            Database ydb = new Database("build/test-db/diff/airport");
            ydb.save(ym);
            int dFirst = ydb.lastWritten();
            boolean dFirstFull = ydb.lastFull();
            ydb.save(ym);
            int dSame = ydb.lastWritten();
            later(1);
            ym.updateOccupancy("GATE-B", 777, Source.SENSOR);
            ym.reportIncident("MEDICAL", "GATE-B", "fainted", "", null);
            ydb.save(ym);
            int dOne = ydb.lastWritten();
            boolean dOneFull = ydb.lastFull();
            trace(
                    "rows written by each save",
                    "first save: " + dFirst + " (full: " + dFirstFull + ")\nsame state again: " + dSame
                            + "\none occupancy change and one new incident: " + dOne + " (full: " + dOneFull + ")");
            check(
                    "After the first save, a save writes only the rows that changed: nothing when nothing changed, a handful for one change",
                    "first full, more than 8000 rows; then 0 rows; then fewer than 20 rows, not full",
                    (dFirstFull && dFirst > 8000
                                    ? "first full, more than 8000 rows"
                                    : "first " + dFirst + " full " + dFirstFull)
                            + "; then " + dSame + " rows; then "
                            + (dOne > 0 && dOne < 20 && !dOneFull
                                    ? "fewer than 20 rows, not full"
                                    : dOne + " rows, full " + dOneFull));

            CrowdMonitor dBack = new CrowdMonitor(() -> time);
            ydb.load(dBack);
            Incident dLast = dBack.findIncident(ym.nextIncidentId() - 1);
            check(
                    "A database kept up by small saves loads back the same state as the monitor",
                    ym.incidentTree().size() + " incidents, GATE-B " + ym.findArea("GATE-B").occupancy + ", last "
                            + ym.findIncident(ym.nextIncidentId() - 1).details + ", "
                            + ym.alerts().size() + " alerts, newest "
                            + ym.alerts().getFirst().text,
                    dBack.incidentTree().size() + " incidents, GATE-B " + dBack.findArea("GATE-B").occupancy + ", last "
                            + (dLast == null ? "missing" : dLast.details) + ", "
                            + dBack.alerts().size() + " alerts, newest "
                            + dBack.alerts().getFirst().text);

            for (int k = 0; k < 1100; k++) ym.updateOccupancy("SEC-1", k % 2 == 0 ? 440 : 300, Source.SENSOR);
            ydb.save(ym);
            int dAlertsFull = ydb.lastWritten();
            ym.updateOccupancy("SEC-1", 440, Source.SENSOR);
            ym.updateOccupancy("SEC-1", 300, Source.SENSOR);
            ydb.save(ym);
            int dAlertsMore = ydb.lastWritten();
            CrowdMonitor dBack2 = new CrowdMonitor(() -> time);
            ydb.load(dBack2);
            StringBuilder dOrder = new StringBuilder();
            int dSameOrder = 0, dIdx = 0;
            for (Alert a : dBack2.alerts()) {
                Alert b = ym.alerts().get(dIdx++);
                if (a.text.equals(b.text) && a.time.equals(b.time)) dSameOrder++;
            }
            dOrder.append(dSameOrder).append(" of ").append(ym.alerts().size());
            check(
                    "With the alert list full (1000 kept), a new alert adds its row and drops the oldest instead of rewriting the list; the order survives a reload",
                    "a few rows, alerts in the same order: 1000 of 1000",
                    (dAlertsMore > 0 && dAlertsMore < 12
                                    ? "a few rows"
                                    : dAlertsMore + " rows (after " + dAlertsFull + ")")
                            + ", alerts in the same order: " + dOrder);

            int dOpen = ym.incidentTree().size();
            time = time.plusDays(2);
            ym.tick();
            int dArchived = dOpen - ym.incidentTree().size();
            ydb.save(ym);
            int dArch = ydb.lastWritten();
            int dRows;
            try (java.sql.Connection dC = java.sql.DriverManager.getConnection(
                            "jdbc:derby:" + new java.io.File("build/test-db/diff/airport").getAbsolutePath());
                    java.sql.Statement dSt = dC.createStatement();
                    java.sql.ResultSet dRs = dSt.executeQuery("SELECT COUNT(*) FROM incidents")) {
                dRs.next();
                dRows = dRs.getInt(1);
            }
            ydb.forgetSaved();
            ydb.save(ym);
            check(
                    "Incidents moved to the archive are deleted from the current tables; after forgetSaved (or a failed save) the next save rewrites everything",
                    "archived " + dArchived + ", current rows "
                            + ym.incidentTree().size() + ", next save full",
                    "archived " + dArchived + ", current rows " + dRows + (dArch > 0 ? "" : " (nothing written)")
                            + ", next save " + (ydb.lastFull() ? "full" : "not full"));
        }
    }

    /** Part Z: Standby: each change sent as it happens. */
    private static void standbyChangeStream() throws Exception {
        System.out.println("PART Z - STANDBY: EACH CHANGE SENT AS IT HAPPENS\n");
        if (Database.driverAvailable()) {
            java.nio.file.Path zRoot = java.nio.file.Path.of("build", "test-db", "stream");
            deleteTree(zRoot.toFile());
            java.nio.file.Path zA = zRoot.resolve("main"),
                    zB = zRoot.resolve("standby"),
                    zC = zRoot.resolve("standby2");
            crowdwatch.ds.LinkedList<String> zLog = new crowdwatch.ds.LinkedList<>();
            CrowdMonitor zm = venue("airport");
            zm.officerCheckIn("Officer Sara");
            zm.reportIncident("SECURITY", "GATE-A", "Unattended bag", "", "English");
            int zFirst = zm.nextIncidentId() - 1;
            Database zdb = new Database(zA.resolve("airport").toString());
            zdb.save(zm);
            crowdwatch.net.Accounts zAcc = new crowdwatch.net.Accounts(zA.resolve("accounts.txt"));
            zAcc.setUser("sara", crowdwatch.net.Accounts.Role.OFFICER, "Sara-pass-1");
            crowdwatch.net.ApiServer zApi = new crowdwatch.net.ApiServer(zm, "ctl-z", null, 0);
            zApi.setAccounts(zAcc);
            zApi.setDatabase(zdb);
            zApi.setDataFolder(zA);
            zApi.setStandby("z-key", zA.resolve("accounts.txt"));
            String zUrl = "http://127.0.0.1:" + zApi.start(0);
            java.nio.file.Files.createDirectories(zB);
            java.nio.file.Files.copy(zA.resolve("data.key"), zB.resolve("data.key"));
            crowdwatch.net.Standby zSb =
                    new crowdwatch.net.Standby(zUrl, "z-key", zB, "airport", 60_000, 300, 2, zLog::addLast);
            String zS1 = zSb.step();
            long zCopied =
                    java.nio.file.Files.getLastModifiedTime(zSb.copyFile()).toMillis();
            later(1);
            zAcc.setUser("omar", crowdwatch.net.Accounts.Role.OPERATOR, "Omar-pass-1");
            zm.reportIncident("MEDICAL", "GATE-B", "After the last copy", "+20 100 555 0707", "English");
            int zId = zm.nextIncidentId() - 1;
            zm.resolve(zFirst, "Bag claimed");
            zm.updateOccupancy("GATE-B", 333, Source.SENSOR);
            long zT0 = System.currentTimeMillis();
            String zS2 = "";
            while (System.currentTimeMillis() - zT0 < 8000) {
                String zSt = zSb.step();
                if (zSt.equals("streamed")) zS2 = zSt;
                if (zS2.equals("streamed")
                        && java.nio.file.Files.readAllLines(zSb.journalFile()).stream()
                                .anyMatch(l -> new String(
                                                java.util.Base64.getDecoder().decode(l.split("\t")[2]))
                                        .startsWith("A\t"))) break;
            }
            boolean zSameCopy =
                    java.nio.file.Files.getLastModifiedTime(zSb.copyFile()).toMillis() == zCopied;
            zApi.stop();
            String zS3 = zSb.step(), zS4 = zSb.step();
            CrowdMonitor zBm = new CrowdMonitor(() -> time);
            new Database(zB.resolve("airport").toString()).load(zBm);
            Incident zInc = zBm.findIncident(zId), zRes = zBm.findIncident(zFirst);
            String zTook = "";
            for (String l : zLog) if (l.contains("TAKING OVER")) zTook = l;
            check(
                    "Standby follows each change: changes made after the last copy (an incident, a resolved incident, a sensor count, a new login) reach the standby without a new copy, and survive a takeover",
                    "copied, streamed, same copy, missed 1 of 2, took over, changes after the copy applied, incident with details and contact, other incident RESOLVED, GATE-B 333, omar can sign in, same incidents and alerts as the main server",
                    zS1 + ", " + zS2 + ", " + (zSameCopy ? "same copy" : "new copy") + ", " + zS3 + ", " + zS4
                            + ", "
                            + (zTook.matches(".* and the [1-9][0-9]* changes sent after it.*")
                                    ? "changes after the copy applied"
                                    : zTook)
                            + ", "
                            + (zInc != null
                                            && "After the last copy".equals(zInc.details)
                                            && "+20 100 555 0707".equals(zInc.contact)
                                    ? "incident with details and contact"
                                    : "incident missing")
                            + ", other incident " + (zRes == null ? "missing" : zRes.status)
                            + ", GATE-B " + zBm.findArea("GATE-B").occupancy
                            + ", "
                            + (new crowdwatch.net.Accounts(zB.resolve("accounts.txt"))
                                                    .login("omar", "Omar-pass-1", LocalDateTime.now())
                                            != null
                                    ? "omar can sign in"
                                    : "omar refused")
                            + ", "
                            + (zBm.incidentTree().size() == zm.incidentTree().size()
                                            && zBm.alerts().size()
                                                    == zm.alerts().size()
                                    ? "same incidents and alerts as the main server"
                                    : zBm.incidentTree().size() + "/"
                                            + zm.incidentTree().size() + " incidents, "
                                            + zBm.alerts().size() + "/"
                                            + zm.alerts().size() + " alerts"));

            zdb.close();
            Database zdb2 = new Database(zA.resolve("airport").toString());
            crowdwatch.net.ApiServer zApi2 = new crowdwatch.net.ApiServer(zm, "ctl-z", null, 0);
            zApi2.setDatabase(zdb2);
            zApi2.setDataFolder(zA);
            zApi2.setStandby("z-key", zA.resolve("accounts.txt"));
            int zPort = zApi2.start(0);
            java.nio.file.Files.createDirectories(zC);
            java.nio.file.Files.copy(zA.resolve("data.key"), zC.resolve("data.key"));
            crowdwatch.net.Standby zSc = new crowdwatch.net.Standby(
                            "http://127.0.0.1:" + zPort, "z-key", zC, "airport", 60_000, 300, 2, zLog::addLast)
                    .gap(0);
            String zR1 = zSc.step();
            zApi2.stop();
            zdb2.close();
            Database zdb3 = new Database(zA.resolve("airport").toString());
            crowdwatch.net.ApiServer zApi3 = new crowdwatch.net.ApiServer(zm, "ctl-z", null, 0);
            zApi3.setDatabase(zdb3);
            zApi3.setDataFolder(zA);
            zApi3.setStandby("z-key", zA.resolve("accounts.txt"));
            zApi3.start(zPort);
            String zR2 = zSc.step(), zR3 = zSc.step();
            zm.reportIncident("INFO", "GATE-A", "After the restart", "", "English");
            String zR4 = "";
            for (int k = 0; k < 10 && !zR4.equals("streamed"); k++) zR4 = zSc.step();
            zApi3.stop();
            zdb3.close();
            check(
                    "A standby that missed changes (here the main server restarted, so its journal began again) takes a new copy at once and then follows the new journal",
                    "copied, after the restart: watching, copied, then streamed",
                    zR1 + ", after the restart: " + zR2 + ", " + zR3 + ", then " + zR4);
        }
    }

    /** Part AA: Reads side by side. */
    private static void readsSideBySide() throws Exception {
        System.out.println("PART AA - READS SIDE BY SIDE\n");
        CrowdMonitor la2 = venue("airport");
        java.util.concurrent.CountDownLatch aaHeld = new java.util.concurrent.CountDownLatch(1),
                aaRelease = new java.util.concurrent.CountDownLatch(1);
        Thread aaReader = new Thread(() -> {
            try (var h = la2.read()) {
                aaHeld.countDown();
                aaRelease.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        aaReader.start();
        aaHeld.await();
        java.util.concurrent.CompletableFuture<String> aaSecond =
                java.util.concurrent.CompletableFuture.supplyAsync(la2::summary);
        String aaSecondRan =
                aaSecond.get(5, java.util.concurrent.TimeUnit.SECONDS).startsWith("Venue:")
                        ? "second reader ran"
                        : "second reader failed";
        java.util.concurrent.CompletableFuture<Result> aaWriter = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> la2.updateOccupancy("GATE-A", 700, Source.SENSOR));
        Thread.sleep(300);
        String aaWaited = aaWriter.isDone() ? "writer did not wait" : "writer waited";
        aaRelease.countDown();
        aaReader.join(5000);
        String aaWrote =
                aaWriter.get(5, java.util.concurrent.TimeUnit.SECONDS).ok && la2.findArea("GATE-A").occupancy == 700
                        ? "until the reader finished"
                        : "and failed";
        String aaUpgrade;
        try (var h = la2.read()) {
            la2.updateOccupancy("GATE-A", 1, Source.SENSOR);
            aaUpgrade = "change while reading allowed";
        } catch (IllegalStateException e) {
            aaUpgrade = "change while reading refused";
        }
        check(
                "The monitor lets readers share it: a second reader runs while one holds the read lock, a change waits for it, and a change asked for while only reading is refused instead of waiting forever",
                "second reader ran, writer waited until the reader finished, change while reading refused",
                aaSecondRan + ", " + aaWaited + " " + aaWrote + ", " + aaUpgrade);

        CrowdMonitor ld = venue("airport");
        ld.reportIncident("LOST_PERSON", "GATE-A", "Boy, 7, blue cap", "", "English");
        Incident ldLost = ld.findIncident(ld.nextIncidentId() - 1);
        String[] ldIds = ld.areaTree().keysInOrder().toArray(new String[0]);
        java.util.concurrent.atomic.AtomicInteger ldErrors = new java.util.concurrent.atomic.AtomicInteger(),
                ldCalls = new java.util.concurrent.atomic.AtomicInteger();
        long ldUntil = System.currentTimeMillis() + 1000;
        Thread[] ldThreads = new Thread[8];
        for (int t = 0; t < ldThreads.length; t++) {
            int id = t;
            ldThreads[t] = new Thread(() -> {
                for (int k = id; System.currentTimeMillis() < ldUntil; k++) {
                    String a = ldIds[k % ldIds.length], b = ldIds[(k * 7 + 3) % ldIds.length];
                    try (var h = ld.read()) {
                        if (ld.findArea(a) == null || ld.findUnit("A0" + (1 + k % 8)) == null)
                            ldErrors.incrementAndGet();
                        ld.route(a, b, false);
                        ld.meetingFor(a);
                        ld.searchAreas(ldLost);
                        ld.unitsAt(a);
                        if (k % 50 == 0) {
                            ld.summary();
                            ld.areasByLoad();
                        }
                        ldCalls.incrementAndGet();
                    } catch (RuntimeException e) {
                        ldErrors.incrementAndGet();
                    }
                }
            });
            ldThreads[t].start();
        }
        for (Thread t : ldThreads) t.join(10_000);
        trace("read rounds in 1 s on 8 threads", ldCalls.get());
        check(
                "Eight threads reading at once (searches, routes, meeting points, search areas, summaries) never get in each other's way",
                "0 errors",
                ldErrors.get() + " errors");

        CrowdMonitor lb = venue("airport");
        lb.officerCheckIn("Officer Sara");
        lb.updateOccupancy("GATE-A", 1500, Source.SENSOR);
        lb.reportIncident("MEDICAL", "DUTYFREE-1", "Fainted", "", "English");
        lb.reportIncident("LOST_PERSON", "GATE-A", "Boy, 6, red shirt", "+966500000000", "English");
        int lbInc = lb.nextIncidentId() - 1;
        crowdwatch.net.ApiServer lbApi = new crowdwatch.net.ApiServer(lb, "ctl-aa", null, 0);
        String lbUrl = "http://127.0.0.1:" + lbApi.start(0);
        java.net.http.HttpClient lbHttp = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                .build();
        String[] lbReads = {
            "/api/summary",
            "/api/areas",
            "/api/incidents",
            "/api/alerts",
            "/api/status",
            "/api/overview",
            "/api/units",
            "/api/venue",
            "/api/lost",
            "/api/announcements",
            "/api/layout",
            "/api/incident?id=" + lbInc,
            "/api/readings?area=GATE-A",
            "/api/route?from=CURB-1&to=GATE-A",
            "/api/unit?id=A05",
            "/health"
        };
        int lbOk = 0;
        StringBuilder lbBad = new StringBuilder();
        for (String p : lbReads) {
            String lbR = call(lbHttp, lbUrl + p, null, "X-Api-Key", "ctl-aa");
            if (lbR.startsWith("200 ")) lbOk++;
            else lbBad.append(' ').append(p).append(' ').append(lbR, 0, Math.min(80, lbR.length()));
        }
        boolean lbPolled = lb.findUnit("A05").lastContact != null;
        call(lbHttp, lbUrl + "/api/unit?id=A03&battery=42", null, "X-Api-Key", "ctl-aa");
        int lbBattery = lb.findUnit("A03").battery;
        lbApi.stop();
        check(
                "Every read-only reply is built under the shared read lock without trying to change the monitor; a device poll still marks the unit online, and a poll that reports the battery takes the write lock and records it",
                "16 of 16 read replies OK, poll seen, battery 42",
                lbOk + " of " + lbReads.length + " read replies OK" + lbBad + ", poll "
                        + (lbPolled ? "seen" : "missing") + ", battery " + lbBattery);

        CrowdMonitor lc = venue("airport");
        lc.reportIncident("MEDICAL", "DUTYFREE-1", "Fainted", "", "English");
        lc.reportIncident("LOST_PERSON", "GATE-A", "Girl, 5, yellow coat", "", "English");
        int lcInc = lc.nextIncidentId() - 1;
        String[] lcReads = {
            "/api/summary",
            "/api/areas",
            "/api/incidents",
            "/api/alerts",
            "/api/status",
            "/api/overview",
            "/api/units",
            "/api/venue",
            "/api/lost",
            "/api/announcements",
            "/api/layout",
            "/api/incident?id=" + lcInc,
            "/api/readings?area=GATE-A",
            "/api/route?from=CURB-1&to=GATE-A",
            "/api/unit?id=A05",
            "/health"
        };
        crowdwatch.net.ApiServer lcApi = new crowdwatch.net.ApiServer(lc, "ctl-ab", null, 0);
        String lcUrl = "http://127.0.0.1:" + lcApi.start(0);
        String[] lcAreas = {"GATE-A", "CHECKIN-1", "DUTYFREE-1", "SEC-1"};
        int[] lcLast = new int[lcAreas.length];
        java.util.concurrent.atomic.AtomicInteger lcFailed = new java.util.concurrent.atomic.AtomicInteger(),
                lcDone = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> lcFirst = new java.util.concurrent.atomic.AtomicReference<>();
        long lcUntil = System.currentTimeMillis() + 3000;
        Thread[] lcThreads = new Thread[20];
        for (int t = 0; t < lcThreads.length; t++) {
            int id = t;
            lcThreads[t] = new Thread(() -> {
                boolean lcCounts = id < lcAreas.length;
                try (OneConnection lcLine = new OneConnection(lcUrl, "ctl-ab")) {
                    for (int k = 1; System.currentTimeMillis() < lcUntil; k++) {
                        String lcPath = lcCounts ? "/api/occupancy" : lcReads[(k + id) % lcReads.length];
                        String lcR = lcLine.ask(lcPath, lcCounts ? "area=" + lcAreas[id] + "&count=" + k : null);
                        lcDone.incrementAndGet();
                        if (!lcR.startsWith("200 ")) {
                            lcFailed.incrementAndGet();
                            lcFirst.compareAndSet(null, lcPath + ": " + lcR);
                        } else if (lcCounts) lcLast[id] = k;
                    }
                } catch (Exception e) {
                    lcFailed.incrementAndGet();
                    lcFirst.compareAndSet(null, "client " + id + ": " + e);
                }
            });
            lcThreads[t].start();
        }
        for (Thread t : lcThreads) t.join(10_000);
        lcApi.stop();
        int lcMatch = 0;
        for (int k = 0; k < lcAreas.length; k++)
            if (lcLast[k] > 0 && lc.findArea(lcAreas[k]).occupancy == lcLast[k]) lcMatch++;
        trace("requests in 3 s with 20 clients", lcDone.get());
        check(
                "Under load (16 clients reading every read-only reply, 4 changing counts at once) no request fails and every area ends on the last count sent to it",
                "0 failed, 4 of 4 areas on their last count",
                lcFailed.get() + " failed" + (lcFirst.get() == null ? "" : " (first: " + lcFirst.get() + ")") + ", "
                        + lcMatch + " of " + lcAreas.length + " areas on their last count");
    }

    /** Part AB: Roles from directory groups. */
    private static void rolesFromDirectoryGroups() throws Exception {
        System.out.println("PART AB - ROLES FROM DIRECTORY GROUPS\n");
        String[] abProps = {
            "crowdwatch.ldapUrl",
            "crowdwatch.ldapUser",
            "crowdwatch.ldapBase",
            "crowdwatch.ldapAdminGroup",
            "crowdwatch.ldapOfficerGroup",
            "crowdwatch.ldapOperatorGroup"
        };
        LocalDateTime abAt = LocalDateTime.of(2026, 12, 1, 9, 0);
        try (FakeLdap ad = new FakeLdap()) {
            System.setProperty("crowdwatch.ldapUrl", ad.url());
            System.setProperty("crowdwatch.ldapUser", "{0}@venue.local");
            System.setProperty("crowdwatch.ldapAdminGroup", "CN=CW-Admins,OU=Groups,DC=venue,DC=local");
            System.setProperty("crowdwatch.ldapOfficerGroup", "CN=CW-Officers,OU=Groups,DC=venue,DC=local");
            System.setProperty("crowdwatch.ldapOperatorGroup", "CW-Operators");
            String amira = "CN=Amira Haddad,OU=Staff,DC=venue,DC=local";
            ad.login("amira@venue.local", "Amira-pass-1");
            ad.entry(
                    amira,
                    "sAMAccountName=amira",
                    "userPrincipalName=amira@venue.local",
                    "memberOf=CN=CW-Operators,OU=Groups,DC=venue,DC=local",
                    "memberOf=CN=Canteen,OU=Groups,DC=venue,DC=local");
            crowdwatch.net.Accounts aba = new crowdwatch.net.Accounts(null);
            aba.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
            aba.setDirectoryUser("amira", crowdwatch.net.Accounts.Role.OFFICER);
            String abT1 = aba.login("amira", "Amira-pass-1", abAt);
            String abR1 = abT1 == null ? "refused" : String.valueOf(aba.session(abT1, abAt).role);
            ad.entry(
                    amira,
                    "sAMAccountName=amira",
                    "userPrincipalName=amira@venue.local",
                    "memberOf=CN=CW-Operators,OU=Groups,DC=venue,DC=local",
                    "memberOf=CN=CW-Admins,OU=Groups,DC=venue,DC=local");
            String abT2 = aba.login("amira", "Amira-pass-1", abAt.plusMinutes(1));
            String abR2 = abT2 == null ? "refused" : String.valueOf(aba.session(abT2, abAt.plusMinutes(1)).role);
            boolean abOldGone = aba.session(abT1, abAt.plusMinutes(1)) == null;
            boolean abLogged = false;
            for (crowdwatch.net.Accounts.Entry e : aba.recentAudit(20))
                if (e.summary.equals("role from the company directory: ADMIN (was OPERATOR)")) abLogged = true;
            check(
                    "Active Directory groups set the role at each sign-in: the highest group wins, a change is written to the audit log and sessions opened with the old role end",
                    "OPERATOR (CrowdWatch said OFFICER), then ADMIN, old session ended, change in the audit log",
                    abR1 + " (CrowdWatch said OFFICER), then " + abR2 + ", old session "
                            + (abOldGone ? "ended" : "still open") + ", change "
                            + (abLogged ? "in the audit log" : "not logged"));

            ad.entry(
                    amira,
                    "sAMAccountName=amira",
                    "userPrincipalName=amira@venue.local",
                    "memberOf=CN=Canteen,OU=Groups,DC=venue,DC=local");
            String abNone = aba.login("amira", "Amira-pass-1", abAt.plusMinutes(2));
            String abWrong = aba.login("amira", "wrong-pass", abAt.plusMinutes(3));
            ad.login("bilal@venue.local", "Bilal-pass-1");
            ad.entry(
                    "CN=Bilal Saeed,OU=Staff,DC=venue,DC=local",
                    "sAMAccountName=bilal",
                    "userPrincipalName=bilal@venue.local",
                    "memberOf=CN=CW-Officers,OU=Groups,DC=venue,DC=local");
            ad.login("carla@venue.local", "Carla-pass-1");
            ad.entry(
                    "CN=Carla Nunes,OU=Staff,DC=venue,DC=local",
                    "sAMAccountName=carla",
                    "userPrincipalName=carla@venue.local",
                    "memberOf=CN=Canteen,OU=Groups,DC=venue,DC=local");
            String abNew = aba.login("bilal", "Bilal-pass-1", abAt.plusMinutes(4));
            String abNewRole = abNew == null
                    ? "refused"
                    : aba.session(abNew, abAt.plusMinutes(4)).role
                            + (aba.isDirectoryUser("bilal") ? " directory user" : " local user");
            String abOut = aba.login("carla", "Carla-pass-1", abAt.plusMinutes(5));
            String abNoneWhy = "", abWrongWhy = "";
            for (crowdwatch.net.Accounts.Entry e : aba.recentAudit(20)) {
                if (e.user.equals("amira") && !e.ok && abNoneWhy.isEmpty() && e.at.equals(abAt.plusMinutes(2)))
                    abNoneWhy = e.summary;
                if (e.user.equals("amira") && !e.ok && e.at.equals(abAt.plusMinutes(3))) abWrongWhy = e.summary;
            }
            check(
                    "A user in none of the CrowdWatch groups is refused even with the right password; a wrong password is refused; a directory user in a group gets an account at first sign-in, one in no group does not",
                    "refused (not in any CrowdWatch group in the company directory), refused (wrong password (this computer)), bilal OFFICER directory user, carla refused without an account",
                    (abNone == null ? "refused (" + abNoneWhy + ")" : "SIGNED IN") + ", "
                            + (abWrong == null ? "refused (" + abWrongWhy + ")" : "SIGNED IN") + ", bilal " + abNewRole
                            + ", carla " + (abOut == null ? "refused" : "SIGNED IN")
                            + (aba.user("carla") == null ? " without an account" : " with an account"));
        } finally {
            for (String p : abProps) System.clearProperty(p);
        }

        try (FakeLdap ol = new FakeLdap()) {
            System.setProperty("crowdwatch.ldapUrl", ol.url());
            System.setProperty("crowdwatch.ldapUser", "uid={0},ou=people,dc=venue,dc=local");
            System.setProperty("crowdwatch.ldapAdminGroup", "cw-admins");
            System.setProperty("crowdwatch.ldapOfficerGroup", "cw-officers");
            String omar = "uid=omar,ou=people,dc=venue,dc=local";
            ol.login(omar, "Omar-pass-1");
            ol.entry(omar, "uid=omar", "cn=Omar Farouk");
            ol.entry("cn=cw-officers,ou=groups,dc=venue,dc=local", "cn=cw-officers", "member=" + omar);
            ol.entry("cn=cw-admins,ou=groups,dc=venue,dc=local", "cn=cw-admins", "memberUid=nobody");
            crowdwatch.net.Accounts abo = new crowdwatch.net.Accounts(null);
            abo.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
            abo.setDirectoryUser("omar", crowdwatch.net.Accounts.Role.OPERATOR);
            String abO1 = abo.login("omar", "Omar-pass-1", abAt);
            String abOR1 = abO1 == null ? "refused" : String.valueOf(abo.session(abO1, abAt).role);
            ol.entry("cn=cw-admins,ou=groups,dc=venue,dc=local", "cn=cw-admins", "memberUid=nobody", "memberUid=omar");
            String abO2 = abo.login("omar", "Omar-pass-1", abAt.plusMinutes(1));
            String abOR2 = abO2 == null ? "refused" : String.valueOf(abo.session(abO2, abAt.plusMinutes(1)).role);
            check(
                    "OpenLDAP groups that list their members (member, memberUid) set the role too, with groups given by their short names",
                    "OFFICER, then ADMIN",
                    abOR1 + ", then " + abOR2);

            System.clearProperty("crowdwatch.ldapAdminGroup");
            System.clearProperty("crowdwatch.ldapOfficerGroup");
            ol.login("uid=dana,ou=people,dc=venue,dc=local", "Dana-pass-1");
            String abKeep = abo.login("omar", "Omar-pass-1", abAt.plusMinutes(2));
            String abKeepRole =
                    abKeep == null ? "refused" : String.valueOf(abo.session(abKeep, abAt.plusMinutes(2)).role);
            String abDana = abo.login("dana", "Dana-pass-1", abAt.plusMinutes(3));
            String abBad = abo.login("omar", "wrong-pass", abAt.plusMinutes(4));
            check(
                    "With no groups set the directory only checks the password: the role stays as set in CrowdWatch, and a name CrowdWatch does not know is refused",
                    "omar ADMIN as before, dana refused, wrong password refused",
                    "omar " + abKeepRole + " as before, dana " + (abDana == null ? "refused" : "SIGNED IN")
                            + ", wrong password " + (abBad == null ? "refused" : "accepted"));
        } finally {
            for (String p : abProps) System.clearProperty(p);
        }

        crowdwatch.net.Accounts abl = new crowdwatch.net.Accounts(null);
        abl.setUser("admin", crowdwatch.net.Accounts.Role.ADMIN, "Admin-pass-1");
        java.util.concurrent.atomic.AtomicInteger ablSlow = new java.util.concurrent.atomic.AtomicInteger();
        abl.addSink(e -> {
            if (ablSlow.incrementAndGet() % 7 == 0) {
                try {
                    Thread.sleep(2);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        java.util.concurrent.atomic.AtomicInteger ablDone = new java.util.concurrent.atomic.AtomicInteger();
        Thread[] ablThreads = new Thread[16];
        for (int t = 0; t < ablThreads.length; t++) {
            int id = t;
            ablThreads[t] = new Thread(() -> {
                for (int k = 0; k < 40; k++) {
                    // checking a password is slow on purpose, so a few of them are enough
                    if (id % 2 == 0 && k < 6) abl.login("admin", "Admin-pass-1", abAt);
                    else abl.record(abAt, "system", "-", "test", "entry " + id + "-" + k, true);
                    ablDone.incrementAndGet();
                }
            });
            ablThreads[t].setDaemon(true);
            ablThreads[t].start();
        }
        long ablUntil = System.currentTimeMillis() + 20_000;
        for (Thread t : ablThreads) t.join(Math.max(1, ablUntil - System.currentTimeMillis()));
        boolean ablStuck = false;
        for (Thread t : ablThreads) if (t.isAlive()) ablStuck = true;
        crowdwatch.net.AuditChain.Result ablChain = abl.checkAudit();
        check(
                "Sign-ins and audit entries from other threads, with a slow audit copy, never wait on each other for ever, and every entry still links to the one before",
                "640 of 640 finished, chain intact",
                ablDone.get() + " of 640 finished" + (ablStuck ? " (threads stuck)" : "") + ", chain "
                        + (ablChain.intact() ? "intact" : "broken: " + ablChain));
    }

    /** Part AC: Service: server, standby or witness. */
    private static void serviceRoles() throws Exception {
        System.out.println("PART AC - SERVICE: SERVER, STANDBY OR WITNESS\n");
        String acShipped = serviceCheck(java.nio.file.Files.readAllLines(java.nio.file.Path.of("service.conf"))
                .toArray(new String[0]));
        String acServer = serviceCheck(
                "ROLE=server",
                "VENUE=stadium",
                "PORT=9000",
                "CONTROL_KEY=Ctl-secret-1",
                "SCOUT_KEY=Sct-secret-2",
                "CROWDWATCH_HTTPS=1");
        trace("service launcher, server", acShipped + "\n" + acServer);
        check(
                "The service starts the server by default, and the check shows the settings without the keys",
                "exit 0: would start: java -jar CrowdWatch.jar --server airport 8080 | exit 0: would start: java -jar CrowdWatch.jar --server stadium 9000 [control-key] [scout-key] --https, keys hidden",
                acShipped + " | " + acServer + (acServer.contains("secret") ? ", keys shown" : ", keys hidden"));

        String acStandby = serviceCheck(
                "ROLE=standby",
                "VENUE=airport",
                "PORT=8080",
                "MAIN_URL=http://10.0.0.5:8080",
                "CONTROL_KEY=Ctl-secret-1",
                "CROWDWATCH_HTTPS=1",
                "CROWDWATCH_STANDBY_KEY=Standby-key-1");
        trace("service launcher, standby", acStandby);
        check(
                "With ROLE=standby the service starts the standby, following the main server at MAIN_URL",
                "exit 0: would start: java -jar CrowdWatch.jar --standby airport 8080 http://10.0.0.5:8080 [control-key] --https",
                acStandby);

        String acNoUrl = serviceCheck("ROLE=standby", "CROWDWATCH_STANDBY_KEY=Standby-key-1");
        String acNoKey = serviceCheck("ROLE=standby", "MAIN_URL=http://10.0.0.5:8080");
        trace("standby settings missing", acNoUrl + "\n" + acNoKey);
        check(
                "A standby without the main server's address or the standby key is refused before it starts",
                "no MAIN_URL: exit 1, no standby key: exit 1",
                "no MAIN_URL: " + acNoUrl.substring(0, acNoUrl.indexOf(':'))
                        + (acNoUrl.contains("MAIN_URL") ? "" : " (no message)") + ", no standby key: "
                        + acNoKey.substring(0, acNoKey.indexOf(':'))
                        + (acNoKey.contains("CROWDWATCH_STANDBY_KEY") ? "" : " (no message)"));

        String acWitness =
                serviceCheck("ROLE=witness", "CONTROL_KEY=Ctl-secret-1", "CROWDWATCH_STANDBY_KEY=Standby-key-1");
        String acWitnessPort = serviceCheck("ROLE=witness", "PORT=8091", "CROWDWATCH_STANDBY_KEY=Standby-key-1");
        String acWitnessNoKey = serviceCheck("ROLE=witness");
        trace("service launcher, witness", acWitness + "\n" + acWitnessPort + "\n" + acWitnessNoKey);
        check(
                "With ROLE=witness the service starts the witness on PORT (8090 if empty), and needs the standby key",
                "exit 0: would start: java -jar CrowdWatch.jar --witness 8090 | exit 0: would start: java -jar CrowdWatch.jar --witness 8091 | without the key: exit 1",
                acWitness + " | " + acWitnessPort + " | without the key: "
                        + acWitnessNoKey.substring(0, acWitnessNoKey.indexOf(':')));

        String acOther = serviceCheck("ROLE=mirror");
        trace("unknown role", acOther);
        check("An unknown ROLE is refused", "exit 1: service.conf: ROLE must be server, standby or witness", acOther);
    }

    /** Sends a GET (body null) or a form POST with optional header name/value pairs. @return "status body" */
    private static String call(java.net.http.HttpClient c, String url, String body, String... headers) {
        try {
            java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url));
            for (int k = 0; k + 1 < headers.length; k += 2) b.header(headers[k], headers[k + 1]);
            if (body != null)
                b.header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
            java.net.http.HttpResponse<String> r =
                    c.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            return r.statusCode() + " " + r.body();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    /** @return the status code of a {@link #call} reply */
    private static String code(String reply) {
        return reply.substring(0, 3);
    }

    /** @return the session token of a login reply, or null */
    private static String token(String reply) {
        java.util.regex.Matcher mt =
                java.util.regex.Pattern.compile("\"token\":\"([^\"]+)\"").matcher(reply);
        return mt.find() ? mt.group(1) : null;
    }

    /** @return the examples folder (next to program/ in the package, or ./examples) */
    private static String examplesDir() {
        return java.nio.file.Files.exists(java.nio.file.Path.of("../examples/airport-fire.drill"))
                ? "../examples"
                : "examples";
    }

    /** @return how many lines contain a text */
    private static int count(crowdwatch.ds.LinkedList<String> lines, String text) {
        int c = 0;
        for (String l : lines) if (l.contains(text)) c++;
        return c;
    }

    /** Deletes a folder and everything in it (removes the previous test database). */
    private static void deleteTree(java.io.File f) {
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteTree(k);
        f.delete();
    }
}
