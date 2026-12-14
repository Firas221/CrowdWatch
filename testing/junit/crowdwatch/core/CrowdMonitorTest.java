package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Unit tests for crowd levels, dispatch and the venue parser (crowdwatch.core). */
class CrowdMonitorTest {
    static final String MALL = """
        venue: Test Mall
        code: mall
        thresholds: 40 70 90
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: FOOD | Food Court | Level 1 | HALL | 200
        area: CINEMA | Cinema | Level 2 | HALL | 300
        area: STORE | Store Room | Ground | STORE | 20 | restricted
        link: ENT FOOD 2
        link: FOOD CINEMA 3
        link: ENT STORE 1
        category: LOST | Lost child | CRITICAL | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        category: SPILL | Spill | LOW | cleaning
        unit: G1 | Guard near entrance | ENT | lost-person
        unit: G2 | Guard at cinema | CINEMA | lost-person
        unit: M1 | Medic | CINEMA | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 14, 10, 0);
    CrowdMonitor m;

    @BeforeEach void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(MALL), true);
    }

    @ParameterizedTest(name = "{0}% is {1}")
    @DisplayName("Thresholds 40/70/90: each boundary")
    @CsvSource({"0,LOW", "39,LOW", "40,MODERATE", "69,MODERATE", "70,HIGH", "89,HIGH", "90,CRITICAL", "100,CRITICAL", "250,CRITICAL"})
    void levelForBoundaries(int percent, CrowdLevel expected) {
        assertEquals(expected, m.levelFor(percent));
    }

    @Test void occupancySetsLevelAndRejectsBadInput() {
        assertTrue(m.updateOccupancy("FOOD", 190, Source.SENSOR).ok);   // 95 %
        assertEquals(CrowdLevel.CRITICAL, m.findArea("FOOD").level);
        assertFalse(m.updateOccupancy("FOOD", -1, Source.SENSOR).ok);
        assertFalse(m.updateOccupancy("NOWHERE", 5, Source.SENSOR).ok);
        assertEquals(190, m.findArea("FOOD").occupancy, "a refused update changes nothing");
    }

    @Test @DisplayName("Hysteresis: HIGH holds until 2 points under the threshold")
    void hysteresis() {
        m.updateOccupancy("FOOD", 150, Source.SENSOR);               // 75 % -> HIGH
        assertEquals(CrowdLevel.HIGH, m.findArea("FOOD").level);
        time = time.plusMinutes(1);
        m.updateOccupancy("FOOD", 137, Source.SENSOR);               // 68.5 -> 69 %, within 2 points
        assertEquals(CrowdLevel.HIGH, m.findArea("FOOD").level);
        time = time.plusMinutes(1);
        m.updateOccupancy("FOOD", 130, Source.SENSOR);               // 65 %
        assertEquals(CrowdLevel.MODERATE, m.findArea("FOOD").level);
    }

    @Test void percentRoundsHalfUp() {
        Area a = m.findArea("ENT");
        a.occupancy = 45; assertEquals(45, a.percent());
        Area c = m.findArea("CINEMA");
        c.occupancy = 1; assertEquals(0, c.percent());
        c.occupancy = 2; assertEquals(1, c.percent());
    }

    @Test @DisplayName("Dispatch sends the nearest unit with the right skill")
    void nearestSuitableUnit() {
        Result r = m.reportIncident("LOST", "FOOD", "Boy, 6, red shirt", "", "");
        assertTrue(r.ok, r.message);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertEquals("G1", i.unitId, "G1 is 2 min away, G2 is 3 min away");
    }

    @Test @DisplayName("No suitable unit: the incident waits, served when one is free")
    void waitsForAUnit() {
        m.reportIncident("SPILL", "FOOD", "", "", "");
        Incident spill = m.findIncident(m.nextIncidentId() - 1);
        assertEquals(IncidentStatus.WAITING, spill.status, "nobody has the cleaning skill");
        assertEquals(1, m.waitingCount());
    }

    @Test void personalCategoryNeedsDetails() {
        assertFalse(m.reportIncident("LOST", "FOOD", "  ", "", "").ok);
        assertFalse(m.reportIncident("NOPE", "FOOD", "x", "", "").ok);
        assertFalse(m.reportIncident("MED", "NOWHERE", "x", "", "").ok);
    }

    @Test void routeAvoidsRestrictedAreas() {
        CrowdMonitor.Route r = m.route("ENT", "CINEMA", false);
        assertTrue(r.found());
        assertFalse(r.path.toString().contains("STORE"));
        assertEquals("[ENT -> FOOD -> CINEMA]", r.path.toString());
    }

    static final String ONE_AREA = "venue: X\ncode: x\narea: A | Hall | S | HALL | 100\n";

    static String refusal(String line) {
        return assertThrows(IllegalArgumentException.class, () -> VenueProfile.parse(ONE_AREA + line + "\n")).getMessage();
    }

    // Written after mutant M06 survived: no test checked that a venue without areas is refused.
    @Test void venueWithoutAreasIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> VenueProfile.parse("venue: Empty\ncode: empty\nthresholds: 60 80 95\n"));
        assertEquals("A venue needs at least one area", e.getMessage());
    }

    // Regression for finding F1 (differential fuzzing / debugging): thresholds out of order made a 20 % area CRITICAL.
    // The first version of this test had no area line, so it passed for the wrong reason ("needs at least one area").
    @ParameterizedTest(name = "thresholds: {0} is refused")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"90 50 10", "60 60 95", "0 80 95", "60 95 80"})
    void thresholdsMustRise(String t) {
        assertEquals("Line 4: thresholds must rise: MODERATE < HIGH < CRITICAL, e.g. 60 80 95", refusal("thresholds: " + t));
    }

    // Regression for findings F2 and F3: refusals must name the line, as parse() promises.
    @ParameterizedTest(name = "''{0}'' names line 4")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"thresholds: 50 abc 90", "thresholds: 50 999999999999 90", "event: 12:99 | 60 | A | Peak", "shift: 12:99 16:00"})
    void refusalsNameTheLine(String line) {
        assertTrue(refusal(line).startsWith("Line 4: "), refusal(line));
    }
}
