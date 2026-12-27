package crowdwatch.feed;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The first drill with four phones, as docs/CrowdWatch_Drill-Plan tells people to play it: what the plan promises them is what
 * the program does. The script runs on a fast clock, and the people do what the plan says.
 */
class FirstDrillTest {
    static final Path EXAMPLES = Path.of(Files.isDirectory(Path.of("../examples")) ? "../examples" : "examples");
    private static final Pattern EVENT = Pattern.compile("(\\d+):(\\d\\d) (.*)");

    private final LocalDateTime start = LocalDateTime.of(2026, 12, 28, 14, 0);
    private LocalDateTime time = start;
    private int second;
    private CrowdMonitor m;
    private DrillScript script;
    private List<String> events;
    private final Set<String> phonesOff = new HashSet<>();

    @BeforeEach
    void open() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.fromFile(EXAMPLES.resolve("first-drill.venue")), true);
        events = new ArrayList<>(Files.readAllLines(EXAMPLES.resolve("first-drill.drill")));
        script = DrillScript.read(EXAMPLES.resolve("first-drill.drill"));
    }

    /** Lets the exercise run on to MM:SS: the script plays, the phones ask every second, the checks run every 15 seconds. */
    private void at(String mmss) {
        String[] t = mmss.split(":");
        int end = Integer.parseInt(t[0]) * 60 + Integer.parseInt(t[1]);
        assertTrue(end >= second, "the plan goes forward: " + mmss);
        for (; second <= end; second++) {
            time = start.plusSeconds(second);
            for (Unit u : m.unitTree().inOrder()) if (!phonesOff.contains(u.id)) m.devicePoll(u.id);
            for (String e : events) {
                Matcher x = EVENT.matcher(e);
                if (x.matches() && Integer.parseInt(x.group(1)) * 60 + Integer.parseInt(x.group(2)) == second)
                    script.run(m, x.group(3));
            }
            if (second % 15 == 0) m.tick();
        }
    }

    private static Result ok(Result r) {
        assertTrue(r.ok, r.message);
        return r;
    }

    private String task(String unit) {
        Incident i = m.activeIncident(unit);
        return i == null ? "no task" : i.category.code + " at " + i.area.id;
    }

    private void acknowledge(String unit) {
        ok(m.acknowledge(unit));
    }

    private void onScene(String unit) {
        ok(m.confirmOnScene(m.activeIncident(unit).id));
    }

    private void resolved(String unit) {
        ok(m.resolve(m.activeIncident(unit).id, "done"));
    }

    // the newest message of this kind on a phone
    private String told(String unit, MessageKind kind) {
        var inbox = m.findUnit(unit).inbox;
        for (int k = inbox.size() - 1; k >= 0; k--) if (inbox.get(k).kind == kind) return inbox.get(k).text;
        return "nothing";
    }

    private String alert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a.text;
        return "nothing";
    }

    @Test
    void whatThePlanPromisesHappens() {
        at("00:15");
        for (Unit u : m.unitTree().inOrder())
            assertTrue(told(u.id, MessageKind.BROADCAST).contains("EXERCISE starts"), u.id + " hears that it starts");
        assertTrue(m.officerOverdue(), "nobody is on watch yet");
        at("00:40");
        ok(m.officerCheckIn("Khalid"));

        at("01:05");
        assertEquals("CROWD at CHECKIN-1", task("A01"));
        assertTrue(told("A02", MessageKind.HOLD).startsWith("HOLD FLOW into CHECKIN-1"));
        at("01:20");
        acknowledge("A01");
        at("01:50");
        onScene("A01");
        at("02:30");
        assertEquals(1, m.awaitingReview().length, "the program sent somebody by itself: an officer looks at it");
        ok(m.review(m.awaitingReview()[0].id, "Khalid", true, ""));

        at("04:05");
        assertEquals("LOST_PERSON at GATE-A", task("A03"));
        for (String u : new String[] {"A01", "A02", "A04"})
            assertTrue(told(u, MessageKind.LOOKOUT).contains("red jacket"), u + " looks out for the boy");
        at("04:20");
        acknowledge("A03");
        at("05:30");
        ok(m.found(m.activeIncident("A03").id, "ARRIVALS-1", "A04"));
        assertTrue(told("A03", MessageKind.TASK).contains("go to ARRIVALS-1 to reunite"), told("A03", MessageKind.TASK));
        at("06:15");
        resolved("A01");
        at("06:30");
        resolved("A03");

        at("07:05");
        assertEquals("MEDICAL at SEC-1", task("A03"));
        at("07:20");
        acknowledge("A03");
        at("07:35");
        assertTrue(told("A02", MessageKind.HOLD).startsWith("OPEN AGAIN: CHECKIN-1 is back to LOW"));
        at("08:15");
        onScene("A03");
        at("08:45");
        ok(m.sos(null, "A02", "a man pushes people"));
        assertEquals("SOS at SEC-1", task("A01"));
        assertTrue(m.helpFor(m.findUnit("A02")).contains("A01 was told to come"));
        at("09:05");
        acknowledge("A01");
        assertTrue(m.helpFor(m.findUnit("A02")).contains("A01 is on the way"));
        at("09:30");
        onScene("A01");
        at("10:00");
        resolved("A01");
        at("10:15");
        resolved("A03");
        at("10:30"); // back to their places, and the phone says so
        ok(m.reportPosition("A01", "CHECKIN-1"));
        ok(m.reportPosition("A03", "GATE-A"));

        at("11:05");
        assertEquals("SOS at BAGGAGE-1", task("A04"));
        assertTrue(told("A04", MessageKind.HOLD).startsWith("LET NOBODY INTO BAGGAGE-1"));
        assertTrue(alert(AlertKind.PROPOSAL).startsWith("EVACUATION PROPOSED for T1 Landside"));
        at("11:20");
        acknowledge("A04");
        at("12:00");
        ok(m.decideProposal(true, "Khalid"));
        for (String[] u : new String[][] {{"A01", "CHECKIN-1 to exit CURB-1"}, {"A02", "SEC-1 to exit CURB-1"}, {"A04", "ARRIVALS-1 to exit CURB-1"}})
            assertTrue(told(u[0], MessageKind.EVACUATE).contains("guide everyone from " + u[1] + " via "), told(u[0], MessageKind.EVACUATE));
        assertTrue(told("A03", MessageKind.EVACUATE).contains("do not enter the zone"), told("A03", MessageKind.EVACUATE));
        assertTrue(told("A04", MessageKind.TASK).startsWith("STOP before BAGGAGE-1"));
        at("12:20");
        acknowledge("A04");

        at("13:05"); // somebody is still in there: nobody is sent, a person calls the fire brigade
        Incident inside = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("MEDICAL at BAGGAGE-1", inside.category.code + " at " + inside.area.id);
        assertNull(inside.unitId);
        assertTrue(m.nobodySent(inside).contains("TELL THE EMERGENCY SERVICES"), m.nobodySent(inside));
        at("14:00");
        ok(m.resolve(inside.id, "the fire brigade has brought him out"));

        at("14:15");
        phonesOff.add("A01");
        at("14:55");
        ok(m.sos(null, "A02", "test"));
        assertTrue(alert(AlertKind.SOS).contains("CALL A01 BY RADIO NOW"), alert(AlertKind.SOS));
        at("15:25");
        phonesOff.remove("A01");
        at("15:40");
        assertEquals("SOS at SEC-1", task("A01"));
        acknowledge("A01");
        at("15:45");
        onScene("A01");
        at("16:00");
        resolved("A01");

        at("16:30");
        assertEquals(1, m.pendingAnnouncements().length, "a message for the public waits for a decision");
        assertTrue(m.pendingAnnouncements()[0].text.contains("nearest exit (CURB-1, CURB-2, TRAIN)"));
        ok(m.endEvacuation("Khalid"));
        assertEquals("SOS at BAGGAGE-1", task("A04"));
        assertTrue(told("A04", MessageKind.SOS).startsWith("GO ON: "), "now it can go and look: " + told("A04", MessageKind.SOS));
        at("16:45");
        acknowledge("A04");
        at("17:00");
        onScene("A04");
        at("17:20");
        resolved("A04");
        at("17:45"); // a visitor asks for "Other help" on the help page
        ok(m.reportIncident("INFO", "GATE-A", "[visitor report] My mother cannot walk so far", "", null));
        assertEquals("INFO at GATE-A", task("A03"));
        at("18:05");
        acknowledge("A03");
        at("18:20");
        onScene("A03");
        at("19:00");
        resolved("A03");

        at("20:05");
        for (Incident i : m.incidentTree().inOrder()) assertFalse(i.open(), i + " is still open");
        for (Unit u : m.unitTree().inOrder()) {
            assertEquals(UnitStatus.AVAILABLE, u.status, u.id);
            assertTrue(told(u.id, MessageKind.BROADCAST).contains("EXERCISE over"));
        }
        for (Alert a : m.alerts()) {
            assertNotEquals(AlertKind.NO_UNIT, a.kind, "with four phones there is somebody for everything: " + a.text);
            assertNotEquals(AlertKind.NO_ACK, a.kind, a.text);
        }
        assertFalse(m.officerOverdue(), "whoever decides about the evacuation is on watch");
    }

    @Test
    void itIsMarkedAsAnExerciseEverywhere() throws Exception {
        for (String e : events) {
            Matcher x = EVENT.matcher(e);
            if (x.matches()) script.run(m, x.group(3));
        }
        for (Incident i : m.incidentTree().inOrder())
            if (!i.automatic) assertTrue(i.details.contains("[DRILL]"), i + ": " + i.details);
        assertTrue(m.venueName().startsWith("First drill"), m.venueName());
        assertTrue(DrillScript.read(EXAMPLES.resolve("airport-fire.drill")).size() > 10, "the other example can be read too");
    }
}
