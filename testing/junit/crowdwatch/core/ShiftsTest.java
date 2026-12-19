package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Units going off and on duty with their shifts, and the handover report at each shift change. */
class ShiftsTest {
    static final String VENUE = """
        venue: Shifts
        code: shifts
        area: HALL | Hall | Ground | HALL | 200
        category: MED | Medical | CRITICAL | first-aid
        unit: D1 | Day guard | HALL | first-aid | 08:00-16:00
        unit: N1 | Night guard | HALL | first-aid | 22:00-06:00
        shift: 16:00
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 15, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private void at(int hour, int minute) {
        time = time.withHour(hour).withMinute(minute);
    }

    @ParameterizedTest(name = "{0} at {1}: {2}")
    @CsvSource({
        "08:00-16:00, 07:59, false",
        "08:00-16:00, 08:00, true",
        "08:00-16:00, 15:59, true",
        "08:00-16:00, 16:00, false",
        "22:00-06:00, 23:00, true",
        "22:00-06:00, 05:59, true",
        "22:00-06:00, 06:00, false",
        "22:00-06:00, 12:00, false",
        "8:00-9:30,   09:00, true",
        "not a shift, 03:00, true"
    })
    void aTimeIsInsideAShiftOrNot(String shift, String at, boolean inside) {
        assertEquals(inside, AutoRules.inShift(shift, LocalTime.parse(at)));
    }

    @Test
    void aFreeUnitIsSignedOffWhenItsShiftEnds() {
        at(16, 0);
        assertTrue(m.tick().contains("OFF D1"));
        Unit d = m.findUnit("D1");
        assertEquals(UnitStatus.OFF_DUTY, d.status);
        assertTrue(d.shiftOff);
    }

    @Test
    void aUnitOutsideItsShiftAtTheStartIsSignedOffAtTheFirstCheck() {
        assertTrue(m.tick().contains("OFF N1"));
    }

    @Test
    void aBusyUnitFinishesItsTaskFirst() {
        m.tick();
        assertTrue(m.reportIncident("MED", "HALL", "fell", "", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("D1", i.unitId);
        m.acknowledge("D1");
        at(16, 0);
        assertTrue(m.tick().contains("OFF_AFTER_TASK D1"));
        assertEquals(UnitStatus.BUSY, m.findUnit("D1").status);
        assertTrue(m.findUnit("D1").offAfterTask);
    }

    @Test
    void aUnitSignedOffByItsShiftComesBackWhenTheNextOneStarts() {
        at(16, 0);
        m.tick();
        time = time.plusDays(1).withHour(8).withMinute(0);
        assertTrue(m.tick().contains("ON D1"));
        assertEquals(UnitStatus.AVAILABLE, m.findUnit("D1").status);
        assertFalse(m.findUnit("D1").shiftOff);
    }

    @Test
    void aUnitSignedOffByHandIsNotPutBackOnDutyByItsShift() {
        m.findUnit("D1").status = UnitStatus.OFF_DUTY;
        at(9, 0);
        assertFalse(m.tick().contains("ON D1"));
    }

    @Test
    void theHandoverReportIsWrittenOnceAtTheShiftChange() {
        at(15, 59);
        assertFalse(m.tick().contains("HANDOVER"));
        at(16, 0);
        assertTrue(m.tick().contains("HANDOVER 16:00"));
        at(16, 15);
        assertFalse(m.tick().contains("HANDOVER"), "only once");
        assertEquals(1, m.handovers().size());
        assertTrue(m.handovers().get(0)[1].startsWith("CROWDWATCH HANDOVER REPORT - Shifts"));
    }

    @Test
    void aShiftChangeMoreThanHalfAnHourAgoIsNotReportedLate() {
        at(16, 31);
        assertFalse(m.tick().contains("HANDOVER"));
    }

    @Test
    void withAReportFolderTheHandoverIsAlsoAFile(@TempDir Path dir) throws Exception {
        m.setReportFolder(dir);
        at(16, 0);
        m.tick();
        Path file = dir.resolve("handover-2026-12-16-1600.txt");
        assertTrue(Files.exists(file));
        assertEquals(m.handovers().get(0)[1], Files.readString(file));
    }

    @Test
    void theReportListsTheUnitsAndSaysWhatIsOpen() {
        assertTrue(m.reportIncident("MED", "HALL", "fell", "", null).ok);
        String r = m.handoverReport();
        assertTrue(r.contains("UNITS\n  N1  AVAILABLE at HALL\n  D1  BUSY at HALL  on I1001"), r);
        assertTrue(r.contains("OPEN INCIDENTS (most urgent first)\n  I"), r);
        assertTrue(r.contains("LOST PERSONS\n  none"), r);
        assertTrue(r.contains("ALERTS IN MEMORY"), r);
    }
}
