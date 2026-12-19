package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Sensor health: a count that jumps more than the venue allows in a minute is suspect and a unit is asked to count
 * by eye; a person's count settles it; a sensor that goes silent is reported once, and again when it is back.
 */
class SensorHealthTest {
    static final String VENUE = """
        venue: Sensors
        code: sensors
        thresholds: 96 98 99
        jump: 40
        stale: 5
        cover: off
        preposition: off
        holdflow: off
        area: HALL | Hall | North | HALL | 100
        area: SIDE | Side | North | HALL | 100
        link: HALL SIDE 3
        category: MED | Medical | CRITICAL | first-aid
        unit: U1 | Steward | SIDE | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private Area hall() {
        return m.findArea("HALL");
    }

    private void seconds(int n) {
        time = time.plusSeconds(n);
    }

    private String lastSensorAlert() {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.SENSOR) return a.text;
        return null;
    }

    private String lastMessage(String unit) {
        Unit u = m.findUnit(unit);
        return u.inbox.size() == 0 ? null : u.inbox.last().text;
    }

    private void sensor(int count) {
        assertTrue(m.updateOccupancy("HALL", count, Source.SENSOR).ok);
    }

    @Test
    void aJumpOfMoreThanTheLimitWithinAMinuteIsSuspectAndAUnitIsAskedToCount() {
        sensor(10);
        seconds(60);
        sensor(51); // 41 people in 60 s in an area of 100: more than 40%
        assertEquals("count jumped from 10 to 51 in 60 s", hall().suspect);
        assertEquals(
                "HALL sensor count looks wrong: count jumped from 10 to 51 in 60 s. U1 asked to count.",
                lastSensorAlert());
        assertEquals(
                "COUNT CHECK at HALL (Hall): the sensor count jumped from 10 to 51 in 60 s. Count the people there and send the number to the control room.",
                lastMessage("U1"));
        assertEquals(MessageKind.CHECK, m.findUnit("U1").inbox.last().kind);
        assertEquals("Asked to count HALL", m.findUnit("U1").history.getLast().text);
    }

    @Test
    void aJumpOfExactlyTheLimitIsNotSuspect() {
        sensor(10);
        seconds(60);
        sensor(50);
        assertNull(hall().suspect);
        assertNull(lastSensorAlert());
    }

    @Test
    void theSameJumpOverMoreThanAMinuteIsNotSuspect() {
        sensor(10);
        seconds(61);
        sensor(60);
        assertNull(hall().suspect);
    }

    @Test
    void aFallIsCheckedLikeARise() {
        sensor(60);
        seconds(30);
        sensor(10);
        assertEquals("count jumped from 60 to 10 in 30 s", hall().suspect);
    }

    @Test
    void theFirstReadingIsNeverSuspect() {
        sensor(90);
        assertNull(hall().suspect);
    }

    @Test
    void aSuspectAreaIsNotReportedAgainForTheNextJump() {
        sensor(10);
        seconds(10);
        sensor(60);
        int alerts = m.alerts().size();
        seconds(10);
        sensor(5);
        assertEquals("count jumped from 10 to 60 in 10 s", hall().suspect, "the first reason is kept");
        assertEquals(alerts, m.alerts().size());
    }

    @Test
    void aCountByAPersonSettlesASuspectReading() {
        sensor(10);
        seconds(10);
        sensor(60);
        assertTrue(m.updateOccupancy("HALL", 58, Source.STAFF).ok);
        assertNull(hall().suspect);
        assertEquals("HALL count confirmed by STAFF: 58 people", lastSensorAlert());
    }

    @Test
    void aCountByAPersonWithNothingSuspectSaysNothing() {
        assertTrue(m.updateOccupancy("HALL", 58, Source.STAFF).ok);
        assertNull(lastSensorAlert());
        assertNull(hall().lastSensor, "a person's count is not sensor data");
    }

    @Test
    void withAutomationOffTheAlertSaysToSendStaff() {
        m.setAutomation(false);
        sensor(10);
        seconds(10);
        sensor(60);
        assertTrue(lastSensorAlert().endsWith(". Send staff to count."), lastSensorAlert());
        assertNull(lastMessage("U1"));
    }

    @Test
    void withNoFreeUnitTheAlertSaysToCheckTheCameras() {
        m.findUnit("U1").status = UnitStatus.OFF_DUTY;
        sensor(10);
        seconds(10);
        sensor(60);
        assertTrue(lastSensorAlert().endsWith(". No free unit to count it: check the cameras."), lastSensorAlert());
    }

    @Test
    void importedAndSimulatedCountsAreCheckedLikeSensors() {
        assertTrue(m.updateOccupancy("HALL", 10, Source.IMPORT).ok);
        seconds(10);
        assertTrue(m.updateOccupancy("HALL", 60, Source.SIMULATION).ok);
        assertNotNull(hall().suspect);
    }

    @Test
    void aSilentSensorIsReportedOnceAfterTheStaleTimeAndAgainWhenItIsBack() {
        sensor(20);
        time = time.plusMinutes(4);
        assertFalse(m.tick().contains("STALE"));
        time = time.plusMinutes(1);
        assertTrue(m.tick().contains("STALE HALL"));
        assertEquals(time, hall().staleSince);
        assertEquals(
                "No sensor data from HALL for 5 min: the count (20) may be out of date. U1 asked to count.",
                lastSensorAlert());
        assertTrue(lastMessage("U1").contains("no sensor data for 5 min"), lastMessage("U1"));
        time = time.plusMinutes(5);
        assertFalse(m.tick().contains("STALE"), "reported once");

        sensor(21);
        assertNull(hall().staleSince);
        assertEquals("Sensor data from HALL is coming in again", lastSensorAlert());
    }

    @Test
    void anAreaWithoutSensorsIsNeverStale() {
        time = time.plusMinutes(60);
        assertFalse(m.tick().contains("STALE"));
        assertNull(hall().staleSince);
    }
}
