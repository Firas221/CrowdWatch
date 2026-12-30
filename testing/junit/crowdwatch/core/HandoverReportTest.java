package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Source;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The handover report: each section for a known situation, the alerts since the last one, files and how many are kept. */
class HandoverReportTest {
    static final String QUIET = """
        venue: Quiet
        code: quiet
        thresholds: 40 70 90
        area: GATE | Gate | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 100
        link: GATE HALL 2
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | GATE | first-aid
        """;

    static final String BUSY = """
        venue: Handover
        code: handover
        thresholds: 40 70 90
        exit: GATE
        auto: CROWD HIGH
        signs: on
        event: 10:30 | 60 | HALL | Concert
        area: GATE | Gate | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 100
        area: SIDE | Side room | Ground | HALL | 100
        area: CELLAR | Cellar | Below | HALL | 100
        link: GATE HALL 2
        link: HALL SIDE 2
        link: GATE CELLAR 2
        category: CROWD | Crowd control | HIGH | crowd-control
        category: LOST | Lost person | HIGH | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        unit: C1 | Steward | GATE | crowd-control,lost-person | 08:00-20:00
        unit: M1 | Medic | SIDE | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);

    private CrowdMonitor load(String venue) {
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(venue), true);
        return m;
    }

    @Test
    void aQuietVenueSaysNoneInEachSection() {
        CrowdMonitor m = load(QUIET);
        m.setAutomation(false);
        String expected = "CROWDWATCH HANDOVER REPORT - Quiet - 2026-12-16 10:00\n\n" + m.summary() + "\n\n" + """
                AREAS AT HIGH OR CRITICAL
                  none

                SENSORS
                  all reporting

                OPEN INCIDENTS (most urgent first)
                  none

                LOST PERSONS
                  none

                UNITS
                  M1  AVAILABLE at GATE

                ALERTS IN MEMORY: 2  SYSTEM 2
                """;
        assertEquals(expected, m.handoverReport());
    }

    // the probe situation: crowds, a gate count, sensor trouble, incidents, a lost child, a fire alarm, drafted signs
    private CrowdMonitor busy() {
        CrowdMonitor m = load(BUSY);
        m.movePeople("OUTSIDE", "GATE", 30, Source.SENSOR);
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        m.findArea("HALL").flowHeld = true;
        m.updateOccupancy("SIDE", 95, Source.SENSOR);
        m.findArea("SIDE").suspect = "jumped 60 in a minute";
        m.findArea("GATE").lastSensor = time.minusMinutes(7);
        m.findArea("GATE").staleSince = time.minusMinutes(2);
        time = time.plusMinutes(5);
        m.reportIncident("LOST", "SIDE", "boy, 6, red cap", "", null);
        m.reportIncident("MED", "HALL", "fell", "", null);
        m.alarm("CELLAR", "smoke"); // not in the zone of HALL and SIDE, where people are held back
        time = time.plusMinutes(3);
        return m;
    }

    @Test
    void theHotAreasComeFullestFirstWithTheirHeldFlows() {
        String r = busy().handoverReport();
        assertTrue(r.startsWith("CROWDWATCH HANDOVER REPORT - Handover - 2026-12-16 10:08\n\nVenue: Handover\n"), r);
        assertTrue(
                r.contains(
                        "AREAS AT HIGH OR CRITICAL\n  SIDE  95%  CRITICAL  flow held\n  HALL  75%  HIGH  flow held\n\n"),
                r);
    }

    @Test
    void theCountCheckAndSensorTroubleAreListed() {
        String r = busy().handoverReport();
        assertTrue(r.contains("\nCOUNT CHECK: areas 200, gates 30, difference 170\n"), r);
        assertTrue(r.contains("\nSENSORS\n  GATE  no data since 09:53\n  SIDE  suspect: jumped 60 in a minute\n"), r);
    }

    @Test
    void openIncidentsComeMostUrgentFirstAndSayWhatAwaitsReview() {
        String r = busy().handoverReport();
        assertTrue(
                r.contains("OPEN INCIDENTS (most urgent first)\n"
                        + "  I1002  CRITICAL  Crowd control at SIDE  WAITING  open 8 min  NEEDS REVIEW\n"
                        + "  I1003  CRITICAL  Lost person at SIDE  WAITING  open 3 min\n"
                        + "  I1004  CRITICAL  Medical at HALL  ASSIGNED (M1)  open 3 min\n"
                        + "  I1005  CRITICAL  SOS - person in danger at CELLAR  WAITING  open 3 min\n"
                        + "  I1001  HIGH  Crowd control at HALL  ASSIGNED (C1)  open 8 min  NEEDS REVIEW\n"),
                r);
    }

    @Test
    void aReviewedAutomaticIncidentNoLongerNeedsReview() {
        CrowdMonitor m = busy();
        m.findIncident(1001).reviewedBy = "Ann";
        assertTrue(m.handoverReport().contains("  I1001  HIGH  Crowd control at HALL  ASSIGNED (C1)  open 8 min\n"));
    }

    @Test
    void lostPersonsUnitsAndDecisionsAreListed() {
        String r = busy().handoverReport();
        assertTrue(r.contains("\nLOST PERSONS\n  I1003  MISSING 3 min, last seen SIDE\n"), r);
        assertTrue(r.contains("\nUNITS\n  C1  BUSY at GATE  on I1001\n  M1  BUSY at SIDE  on I1004\n"), r);
        assertTrue(r.contains("\nEVACUATION PROPOSED for Below: smoke at CELLAR - awaiting a decision\n"), r);
        assertTrue(
                r.contains("\nPUBLIC MESSAGES AWAITING APPROVAL\n"
                        + "  #1  Hall is very busy. Please wait here or follow staff directions.\n"
                        + "  #2  Side room is very busy. Please wait here or follow staff directions.\n"),
                r);
        assertTrue(r.contains("\nSCHEDULED PEAKS NOW: Concert at 10:30 (HALL)\n"), r);
    }

    @Test
    void theAlertsAreCountedByKind() {
        String r = busy().handoverReport();
        assertTrue(
                r.endsWith("\nALERTS IN MEMORY: 18  ALARM 1  ANNOUNCE 2  AUTO_DISPATCH 2  CROWD 2  ESCALATED 1  FLOW 2"
                        + "  LOST 1  NO_UNIT 2  PROPOSAL 1  REPOSITION 2  SOS 1  SYSTEM 1\n"),
                r);
    }

    @Test
    void aFoundPersonIsListedUntilReunited() {
        CrowdMonitor m = busy();
        assertTrue(m.found(1003, "HALL", "Ann").ok);
        assertTrue(m.handoverReport().contains("\nLOST PERSONS\n  I1003  FOUND at HALL, to be reunited\n"));
    }

    @Test
    void afterAShiftChangeOnlyTheNewAlertsAreCountedAndUnitsShowTheirShift() {
        CrowdMonitor m = load(BUSY);
        m.setAutomation(false);
        m.tick(); // reads the units' shifts
        m.rules.handover.atShiftChange(time);
        time = time.plusMinutes(1);
        m.alert(AlertKind.SYSTEM, "x", "one");
        m.alert(AlertKind.SYSTEM, "x", "two");
        String r = m.handoverReport();
        assertTrue(r.endsWith("\nALERTS SINCE 10:00: 2  SYSTEM 2\n"), r);
        assertTrue(r.contains("  C1  AVAILABLE at GATE  shift 08:00-20:00\n"), r);
    }

    @Test
    void anAlertAtTheSameMinuteAsTheHandoverWasInTheOldReport() {
        CrowdMonitor m = load(QUIET);
        m.rules.handover.atShiftChange(time);
        m.alert(AlertKind.SYSTEM, "x", "same moment");
        assertTrue(m.handoverReport().endsWith("\nALERTS SINCE 10:00: 0\n"));
    }

    @Test
    void theLastTwentyReportsAreKeptNewestFirst() {
        CrowdMonitor m = load(QUIET);
        for (int k = 0; k < 21; k++) assertNull(m.rules.handover.atShiftChange(time.plusMinutes(k)), "no folder");
        assertEquals(HandoverReport.KEPT, m.handovers().size());
        assertEquals("2026-12-16T10:20", m.handovers().getFirst()[0]);
        assertEquals("2026-12-16T10:01", m.handovers().getLast()[0]);
        m.loadVenue(VenueProfile.parse(QUIET), true);
        assertEquals(0, m.handovers().size(), "a new venue starts afresh");
        assertTrue(m.handoverReport().contains("ALERTS IN MEMORY"));
    }

    @Test
    void aReportIsWrittenToAFileNamedByItsTime(@TempDir Path dir) throws Exception {
        CrowdMonitor m = load(QUIET);
        m.setReportFolder(dir.resolve("reports"));
        LocalDateTime at = LocalDateTime.of(2026, 12, 16, 9, 5, 30, 123);
        assertEquals("handover-2026-12-16-0905.txt", m.rules.handover.atShiftChange(at));
        assertEquals(
                m.handovers().getFirst()[1], Files.readString(dir.resolve("reports/handover-2026-12-16-0905.txt")));
        assertEquals("2026-12-16T09:05:30", m.handovers().getFirst()[0]);
    }

    @Test
    void aReportThatCannotBeWrittenTellsTheControlRoom(@TempDir Path dir) throws Exception {
        CrowdMonitor m = load(QUIET);
        Path notAFolder = Files.writeString(dir.resolve("file"), "x");
        m.setReportFolder(notAFolder);
        assertNull(m.rules.handover.atShiftChange(time));
        Alert a = null;
        for (Alert x : m.alerts()) if (x.ref.equals("handover")) a = x;
        assertNotNull(a);
        assertEquals(AlertKind.SYSTEM, a.kind);
        assertTrue(a.text.startsWith("Handover report not written: "), a.text);
        assertEquals(1, m.handovers().size(), "still kept in memory");
    }
}
