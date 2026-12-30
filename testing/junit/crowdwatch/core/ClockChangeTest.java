package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.util.WallTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The emergency timers on the two nights the clocks change. Before {@link WallTime} a medical call nobody answered got
 * its reminder after 62 minutes instead of 2 in autumn, and in spring one minute brought 22 false alarms.
 */
class ClockChangeTest {
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private final TimeZone before = TimeZone.getDefault();
    private Instant now;
    private CrowdMonitor m;

    @BeforeEach
    void inBerlin() {
        TimeZone.setDefault(TimeZone.getTimeZone(BERLIN));
    }

    @AfterEach
    void back() {
        TimeZone.setDefault(before);
    }

    // the airport with fresh counts, an officer on watch and every open task acknowledged
    private void airportAt(String instant) {
        now = Instant.parse(instant);
        m = new CrowdMonitor(() -> WallTime.local(now.atZone(BERLIN)));
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        m.officerCheckIn("Olga");
        countAll();
        for (Unit u : m.unitTree().inOrder()) m.acknowledge(u.id);
    }

    private void countAll() {
        for (Area a : m.areaTree().inOrder()) m.updateOccupancy(a.id, a.occupancy, Source.SENSOR);
    }

    // real time passes in steps of 15 seconds with sensors reporting every minute
    private void run(Duration length) {
        for (int k = 1; k <= length.getSeconds() / 15; k++) {
            now = now.plusSeconds(15);
            if (k % 4 == 0) countAll();
            m.tick();
        }
    }

    @ParameterizedTest
    @CsvSource({"2026-10-25T00:59:00Z, clocks go back", "2027-03-28T00:59:00Z, clocks go forward", "2026-12-23T00:59:00Z, any other night"})
    void anUnansweredMedicalCallIsChasedAfterTwoAndFourRealMinutes(String start, String night) {
        airportAt(start);
        m.reportIncident("MEDICAL", "GATE-B", "chest pain", "", "");
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        String first = i.unitId;
        run(Duration.ofSeconds(105));
        assertEquals(0, i.reminders, night + ": not before two minutes");
        run(Duration.ofSeconds(15));
        assertEquals(1, i.reminders, night + ": reminded after two minutes");
        run(Duration.ofSeconds(120));
        assertNotEquals(first, i.unitId, night + ": passed on after four");
    }

    @ParameterizedTest
    @CsvSource({"2026-10-25T00:58:00Z", "2027-03-28T00:58:00Z"})
    void theChangeItselfRaisesNoAlarms(String start) {
        airportAt(start);
        long newest = m.alerts().getFirst().number;
        run(Duration.ofMinutes(8));
        for (Alert a : m.alerts())
            if (a.number > newest)
                assertFalse(
                        a.kind == AlertKind.SENSOR || a.kind == AlertKind.SUPERVISION || a.kind == AlertKind.NO_ACK,
                        a.toString());
        assertTrue(m.officerStatus().contains("checked in 8 min ago"), m.officerStatus());
    }

    @Test
    void anOfficerWhoLeavesInTheRepeatedHourIsStillMissed() {
        airportAt("2026-10-25T00:50:00Z");
        run(Duration.ofMinutes(16));
        assertEquals(AlertKind.SUPERVISION, newest(AlertKind.SUPERVISION).kind);
        assertTrue(newest(AlertKind.SUPERVISION).text.contains("has not checked in for 15 min"));
    }

    @Test
    void aSilentSensorIsNoticedAfterItsRealTime() {
        airportAt("2026-10-25T00:58:00Z");
        for (int k = 0; k < 4 * 6; k++) {
            now = now.plusSeconds(15);
            m.tick();
        }
        assertTrue(newest(AlertKind.SENSOR).text.contains("for 5 min"), newest(AlertKind.SENSOR).text);
    }

    @Test
    void theTrendIsMeasuredInRealMinutes() {
        airportAt("2026-10-25T00:57:00Z");
        Area a = m.findArea("GATE-C");
        for (int k = 0; k < 24; k++) {
            now = now.plusSeconds(15);
            m.updateOccupancy("GATE-C", k * 5, Source.SENSOR);
        }
        assertEquals(20, m.ratePerMinute(a), 2, "20 people a minute, across the change");
    }

    @Test
    void everyMinuteOfTheRepeatedHourIsRecorded() {
        airportAt("2026-10-24T23:30:00Z");
        run(Duration.ofHours(3));
        var frames = m.records.frames(m.now().minusHours(5), m.now().plusHours(1));
        assertEquals(180, frames.size(), 1, "one frame a real minute");
        assertEquals(2, java.util.stream.StreamSupport.stream(frames.spliterator(), false)
                .filter(f -> f.minute.withNano(0).toString().endsWith("T02:15")).count(), "02:15 happened twice");
    }

    private Alert newest(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a;
        throw new AssertionError("no " + kind + " alert");
    }
}
