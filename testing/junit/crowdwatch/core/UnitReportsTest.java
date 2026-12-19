package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.UnitStatus;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** What a unit reports from the field, and its status, at the edges of each rule. */
class UnitReportsTest {
    static final String VENUE = """
        venue: Unit test
        code: units
        area: HALL | Hall | Ground | HALL | 500
        area: GATE | Gate | Ground | ENTRANCE | 500
        area: STAFF | Staff room | Ground | HALL | 50 | restricted
        link: HALL GATE 1
        link: HALL STAFF 1
        category: MED | Medical | HIGH | first-aid
        unit: U1 | Medic one | HALL | first-aid
        unit: U2 | Medic two | GATE | first-aid
        """;

    private static CrowdMonitor monitor() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 15, 10, 0);
        CrowdMonitor m = new CrowdMonitor(() -> t);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        return m;
    }

    private static long batteryAlerts(CrowdMonitor m) {
        long n = 0;
        for (Alert a : m.alerts()) if (a.kind == AlertKind.BATTERY) n++;
        return n;
    }

    @Test
    void oneBatteryAlertAt15PercentAndAgainOnlyAfterCharging() {
        CrowdMonitor m = monitor();
        m.battery("U1", 16);
        assertEquals(0, batteryAlerts(m), "16% is not low yet");
        m.battery("U1", 15);
        assertEquals(1, batteryAlerts(m), "15% is low");
        m.battery("U1", 10);
        m.battery("U1", 29);
        m.battery("U1", 12);
        assertEquals(1, batteryAlerts(m), "no repeat until the phone has been charged to 30%");
        m.battery("U1", 30);
        m.battery("U1", 14);
        assertEquals(2, batteryAlerts(m), "charged to 30%, then low again");
        m.battery("U1", 101);
        m.battery("NOBODY", 5);
        assertEquals(14, m.findUnit("U1").battery, "impossible readings and unknown units are ignored");
    }

    @Test
    void aUnitMovesItselfButNotIntoAStaffOnlyArea() {
        CrowdMonitor m = monitor();
        assertTrue(m.reportPosition("U1", "gate").ok, "area names ignore case");
        assertEquals("GATE", m.findUnit("U1").area.id);
        assertEquals("U1 is at GATE.", m.reportPosition("U1", "GATE").message);
        Result staff = m.reportPosition("U1", "STAFF");
        assertFalse(staff.ok);
        assertTrue(staff.message.contains("staff-only"), staff.message);
        assertEquals("GATE", m.findUnit("U1").area.id);
        assertFalse(m.reportPosition("U1", "NOWHERE").ok);
        assertFalse(m.reportPosition("NOBODY", "HALL").ok);
    }

    @Test
    void goingOffDutyWithAnOpenTaskIsRefusedAndBusyIsNeverSetByHand() {
        CrowdMonitor m = monitor();
        assertTrue(m.reportIncident("MED", "HALL", "fell", "", null).ok);
        Result off = m.duty("U1", false);
        assertFalse(off.ok, "U1 has the incident");
        assertTrue(off.message.contains("finish or hand it over"), off.message);
        assertFalse(m.setUnitStatus("U1", UnitStatus.OFF_DUTY).ok);
        assertFalse(m.setUnitStatus("U2", UnitStatus.BUSY).ok, "BUSY comes only from an assignment");
        assertFalse(m.setUnitStatus("U2", UnitStatus.AVAILABLE).ok, "already AVAILABLE");

        assertTrue(m.duty("U2", false).ok);
        assertEquals(UnitStatus.OFF_DUTY, m.findUnit("U2").status);
        assertTrue(m.reportIncident("MED", "GATE", "faint", "", null).ok);
        assertEquals(1, m.waitingCount(), "the only free medic is off duty: the incident waits");
        Result on = m.duty("U2", true);
        assertTrue(on.ok, on.message);
        assertEquals(0, m.waitingCount(), "back on duty, the waiting incident is sent to U2 at once");
        assertEquals(UnitStatus.BUSY, m.findUnit("U2").status);
        assertTrue(m.findUnit("U2").history.toString().contains("Started duty (phone)"));
    }

    @Test
    void messagesHaveALimitAndAMessageFromAUnitIsAnAlert() {
        CrowdMonitor m = monitor();
        assertTrue(m.messageUnit("U1", "x".repeat(300), "Ops", 0).ok, "300 characters to a unit");
        assertFalse(m.messageUnit("U1", "x".repeat(301), "Ops", 0).ok);
        assertFalse(m.messageUnit("U1", "  ", "Ops", 0).ok, "a message needs text");
        assertTrue(m.messageFromUnit("U1", "y".repeat(500), 0, null).ok, "500 characters from a unit");
        assertFalse(m.messageFromUnit("U1", "y".repeat(501), 0, null).ok);
        assertFalse(m.messageFromUnit("U1", " ", 0, null).ok, "text or a photo");
        assertTrue(m.messageFromUnit("U1", "", 0, "p.jpg").ok, "a photo alone is enough");

        long fromUnits = 0;
        for (Alert a : m.alerts()) if (a.kind == AlertKind.MESSAGE) fromUnits++;
        assertEquals(2, fromUnits, "each message from a unit is an alert in the control room");
        assertEquals(3, m.records.messages("U1", 0).size(), "one to the unit and two from it are kept");
    }
}
