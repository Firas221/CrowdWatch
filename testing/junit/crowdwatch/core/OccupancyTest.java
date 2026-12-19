package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The people in each area and what follows: levels with hysteresis, crowd alerts, the automatic incident, the trend
 * warning, and people moving between areas and through the gates. One behaviour a test.
 */
class OccupancyTest {
    static final String VENUE = """
        venue: Occupancy
        code: occupancy
        thresholds: 40 70 90
        exit: GATE
        auto: CROWD HIGH
        area: GATE | Gate | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 100
        area: SIDE | Side room | Ground | HALL | 100
        area: OPS | Ops room | Ground | RESTRICTED | 100 | restricted
        area: FAR | Far room | Upper | HALL | 100
        link: GATE HALL 2
        link: HALL SIDE 2
        link: HALL OPS 1
        link: SIDE FAR 3
        category: CROWD | Crowd control | HIGH | crowd-control
        category: MED | Medical | CRITICAL | first-aid
        unit: C1 | Steward one | GATE | crowd-control
        unit: C2 | Steward two | SIDE | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), false);
        x.setAutomation(true);
        return x;
    }

    private Area area(String id) {
        return m.findArea(id);
    }

    private LinkedList<Alert> alerts(AlertKind k) {
        LinkedList<Alert> out = new LinkedList<>();
        for (Alert a : m.alerts()) if (a.kind == k) out.addLast(a);
        return out;
    }

    private Result count(String id, int n) {
        return m.updateOccupancy(id, n, Source.SENSOR);
    }

    // ------------------------------------------------------------------ counts and levels

    @Test
    void aCountIsRecordedWithItsLevelSourceAndTime() {
        Result r = count("SIDE", 50);
        assertEquals("Recorded SIDE occupancy 50/100 (50%).", r.message);
        Area a = area("SIDE");
        assertEquals(50, a.occupancy);
        assertEquals(CrowdLevel.MODERATE, a.level);
        assertEquals(Source.SENSOR, a.source);
        assertEquals(time, a.updated);
    }

    @Test
    void anUnknownAreaOrANegativeCountIsRefused() {
        assertEquals("Unknown area: NOPE", count("NOPE", 5).message);
        Result neg = count("SIDE", -1);
        assertFalse(neg.ok);
        assertEquals("Occupancy cannot be negative.", neg.message);
        assertEquals(0, area("SIDE").occupancy);
        assertTrue(count("SIDE", 0).ok, "zero is a count");
    }

    @ParameterizedTest
    @CsvSource({"39, LOW", "40, MODERATE", "69, MODERATE", "70, HIGH", "89, HIGH", "90, CRITICAL"})
    void theLevelFollowsTheThresholds(int n, CrowdLevel level) {
        count("FAR", n);
        assertEquals(level, area("FAR").level);
    }

    @Test
    void aLevelDropsOnlyTwoPointsBelowItsThreshold() {
        count("FAR", 75); // HIGH
        count("FAR", 69); // just below 70: held
        assertEquals(CrowdLevel.HIGH, area("FAR").level);
        count("FAR", 68); // 2 below: drops
        assertEquals(CrowdLevel.MODERATE, area("FAR").level);
    }

    @Test
    void aCriticalAreaIsHeldJustBelowItsThreshold() {
        count("FAR", 95);
        count("FAR", 89);
        assertEquals(CrowdLevel.CRITICAL, area("FAR").level);
        count("FAR", 88);
        assertEquals(CrowdLevel.HIGH, area("FAR").level);
    }

    @Test
    void aModerateAreaIsHeldJustBelowItsThreshold() {
        count("FAR", 45);
        count("FAR", 39);
        assertEquals(CrowdLevel.MODERATE, area("FAR").level);
        count("FAR", 38);
        assertEquals(CrowdLevel.LOW, area("FAR").level);
    }

    @Test
    void aBigDropGoesStraightToTheNewLevel() {
        count("FAR", 95);
        count("FAR", 10);
        assertEquals(CrowdLevel.LOW, area("FAR").level);
    }

    @Test
    void theDensityRaisesTheLevelWhenTheAreaHasASize() {
        CrowdMonitor d = load(VENUE.replace("auto: CROWD HIGH\n", "") + "size: FAR 20\ndensity: 1 2 4\n");
        d.updateOccupancy("FAR", 30, Source.SENSOR); // 30 % but 1.5 people per m2
        assertEquals(CrowdLevel.MODERATE, d.findArea("FAR").level);
        d.updateOccupancy("FAR", 40, Source.SENSOR); // 2 per m2
        assertEquals(CrowdLevel.HIGH, d.findArea("FAR").level);
        d.updateOccupancy("FAR", 80, Source.SENSOR); // 4 per m2
        assertEquals(CrowdLevel.CRITICAL, d.findArea("FAR").level);
        d.updateOccupancy("FAR", 77, Source.SENSOR); // 3.85: within 5 % of the CRITICAL limit, held
        assertEquals(CrowdLevel.CRITICAL, d.findArea("FAR").level);
        d.updateOccupancy("FAR", 75, Source.SENSOR); // 3.75: below 3.8, drops
        assertEquals(CrowdLevel.HIGH, d.findArea("FAR").level);
    }

    @Test
    void adjustingAddsOrRemovesPeopleButNeverBelowZero() {
        count("SIDE", 10);
        assertTrue(m.adjustOccupancy("SIDE", 5, Source.SENSOR).ok);
        assertEquals(15, area("SIDE").occupancy);
        m.adjustOccupancy("SIDE", -50, Source.SENSOR);
        assertEquals(0, area("SIDE").occupancy);
        assertEquals("Unknown area: NOPE", m.adjustOccupancy("NOPE", 1, Source.SENSOR).message);
    }

    @Test
    void aLevelSeenByStaffIsRecordedWithoutACount() {
        Result r = m.recordLevel("SIDE", CrowdLevel.HIGH, Source.STAFF);
        assertTrue(r.message.startsWith("Recorded SIDE observed HIGH."), r.message);
        assertEquals(CrowdLevel.HIGH, area("SIDE").level);
        assertEquals(Source.STAFF, area("SIDE").source);
        assertEquals("Choose a crowd level.", m.recordLevel("SIDE", null, Source.STAFF).message);
        assertEquals("Unknown area: NOPE", m.recordLevel("NOPE", CrowdLevel.LOW, Source.STAFF).message);
    }

    @Test
    void theTimesBelowHighAndAtCriticalAreKept() {
        count("FAR", 95);
        assertEquals(time, area("FAR").criticalSince);
        assertNull(area("FAR").belowHighSince);
        time = time.plusMinutes(3);
        count("FAR", 96);
        assertEquals(time.minusMinutes(3), area("FAR").criticalSince, "kept from the first reading");
        count("FAR", 10);
        assertNull(area("FAR").criticalSince);
        assertEquals(time, area("FAR").belowHighSince);
        time = time.plusMinutes(1);
        count("FAR", 11);
        assertEquals(time.minusMinutes(1), area("FAR").belowHighSince);
    }

    // ------------------------------------------------------------------ alerts

    @Test
    void reachingHighRaisesACrowdAlert() {
        Result r = count("FAR", 75);
        Alert a = alerts(AlertKind.CROWD).getFirst();
        assertEquals("FAR", a.ref);
        assertEquals("Far room (Upper) reached HIGH - 75% via SENSOR", a.text);
        assertTrue(r.message.contains(" ALERT: Far room is HIGH."), r.message);
    }

    @Test
    void goingFromHighToCriticalRaisesAnotherAlertButStayingDoesNot() {
        count("FAR", 75);
        count("FAR", 80);
        assertEquals(1, alerts(AlertKind.CROWD).size());
        count("FAR", 95);
        assertEquals(2, alerts(AlertKind.CROWD).size());
    }

    @Test
    void moderateRaisesNoAlert() {
        Result r = count("FAR", 50);
        assertEquals(0, alerts(AlertKind.CROWD).size());
        assertFalse(r.message.contains("ALERT"));
    }

    @Test
    void droppingBelowHighRaisesAClearedAlert() {
        count("FAR", 75);
        count("FAR", 20);
        Alert a = alerts(AlertKind.CLEARED).getFirst();
        assertEquals("FAR", a.ref);
        assertEquals("Far room back to LOW", a.text);
        count("FAR", 10);
        assertEquals(1, alerts(AlertKind.CLEARED).size(), "once");
    }

    @Test
    void droppingFromCriticalToHighIsNotCleared() {
        count("FAR", 95);
        count("FAR", 75);
        assertEquals(0, alerts(AlertKind.CLEARED).size());
    }

    // ------------------------------------------------------------------ automatic incident

    private Incident autoIncident(String area) {
        int id = area(area).autoIncident;
        return id == 0 ? null : m.findIncident(id);
    }

    @Test
    void reachingTheAutoLevelReportsTheCrowdCategoryAndSendsAUnit() {
        Result r = count("SIDE", 75);
        Incident i = autoIncident("SIDE");
        assertNotNull(i);
        assertTrue(i.automatic);
        assertEquals("CROWD", i.category.code);
        assertEquals(Priority.HIGH, i.priority);
        assertEquals("Automatic: Side room at 75% (HIGH)", i.details);
        assertTrue(r.message.contains(" AUTO: " + i), r.message);
        Alert a = alerts(AlertKind.AUTO_DISPATCH).getFirst();
        assertEquals(i.toString(), a.ref);
        assertTrue(a.text.startsWith("Automatic Crowd control at SIDE (HIGH): " + i + " "), a.text);
        assertTrue(a.text.endsWith(" Officer review needed."), a.text);
        assertFalse(a.text.contains("  "), a.text);
    }

    @Test
    void aCriticalAreaGetsACriticalIncident() {
        count("SIDE", 95);
        assertEquals(Priority.CRITICAL, autoIncident("SIDE").priority);
        assertEquals("Automatic: Side room at 95% (CRITICAL)", autoIncident("SIDE").details);
    }

    @Test
    void anOpenAutomaticIncidentIsRaisedToCriticalNotRepeated() {
        count("SIDE", 75);
        Incident first = autoIncident("SIDE");
        Result r = count("SIDE", 95);
        assertSame(first, autoIncident("SIDE"));
        assertEquals(Priority.CRITICAL, first.priority);
        assertTrue(r.message.contains(" AUTO: " + first + " raised to CRITICAL."), r.message);
        count("SIDE", 50);
        count("SIDE", 96);
        assertEquals(1, alerts(AlertKind.AUTO_DISPATCH).size(), "still one automatic incident");
    }

    @Test
    void anAreaBackBelowHighNotesItOnItsOpenAutomaticIncident() {
        count("SIDE", 75);
        count("SIDE", 10);
        Incident i = autoIncident("SIDE");
        assertTrue(i.open(), "it stays open for the officer");
        assertEquals("SIDE back to LOW; officer to confirm and close", i.history.getLast().text);
    }

    @Test
    void aNewAutomaticIncidentFollowsOnceTheLastIsResolved() {
        count("SIDE", 75);
        Incident first = autoIncident("SIDE");
        m.resolve(first.id, "done");
        count("SIDE", 10);
        count("SIDE", 75);
        assertNotSame(first, autoIncident("SIDE"));
    }

    @Test
    void nothingIsReportedBelowTheAutoLevel() {
        CrowdMonitor c = load(VENUE.replace("auto: CROWD HIGH", "auto: CROWD CRITICAL"));
        c.updateOccupancy("SIDE", 85, Source.SENSOR);
        assertEquals(0, c.findArea("SIDE").autoIncident);
        c.updateOccupancy("SIDE", 92, Source.SENSOR);
        assertNotEquals(0, c.findArea("SIDE").autoIncident);
    }

    @Test
    void nothingIsReportedWithAutomationOffInAStaffAreaOrWithoutAnAutoLine() {
        m.setAutomation(false);
        count("SIDE", 75);
        assertNull(autoIncident("SIDE"));
        m.setAutomation(true);
        count("OPS", 95);
        assertNull(autoIncident("OPS"));
        CrowdMonitor none = load(VENUE.replace("auto: CROWD HIGH\n", ""));
        none.updateOccupancy("SIDE", 95, Source.SENSOR);
        assertEquals(0, none.findArea("SIDE").autoIncident);
    }

    // ------------------------------------------------------------------ trend

    // fills an area by `step` people every minute for `minutes` minutes, from `start`
    private Result fill(String id, int start, int step, int minutes) {
        Result r = null;
        for (int k = 0; k <= minutes; k++) {
            r = count(id, start + k * step);
            if (k < minutes) time = time.plusMinutes(1);
        }
        return r;
    }

    @Test
    void anAreaRisingTowardsCriticalGetsOneTrendWarning() {
        fill("FAR", 10, 6, 3); // 28 at 6 people a minute: 11 minutes to go, not yet
        assertEquals(0, alerts(AlertKind.TREND).size());
        time = time.plusMinutes(1);
        Result r = count("FAR", 34); // 10 minutes to go
        Alert a = alerts(AlertKind.TREND).getFirst();
        assertEquals("FAR", a.ref);
        assertEquals("Far room rising 6 people/min - CRITICAL expected in about 10 min", a.text);
        assertTrue(r.message.endsWith(" TREND: Far room expected CRITICAL in about 10 min."), r.message);
        time = time.plusMinutes(1);
        count("FAR", 40);
        assertEquals(1, alerts(AlertKind.TREND).size(), "not again on the next reading");
    }

    @Test
    void aSlowRiseRaisesNoTrendWarning() {
        fill("FAR", 10, 2, 5); // 20 at 2 a minute: 35 minutes to go
        assertEquals(0, alerts(AlertKind.TREND).size());
    }

    @Test
    void aCriticalAreaGetsNoTrendWarning() {
        count("FAR", 95);
        fill("FAR", 95, 1, 3);
        assertEquals(0, alerts(AlertKind.TREND).size());
    }

    @Test
    void theWarningIsReadyAgainOnceTheAreaStopsRising() {
        fill("FAR", 10, 6, 4);
        assertTrue(area("FAR").trendWarned);
        time = time.plusMinutes(1);
        count("FAR", 5); // falling
        assertFalse(area("FAR").trendWarned);
    }

    @Test
    void afterATrendWarningTheAreaIsQuietForTenMinutes() {
        fill("FAR", 10, 6, 4);
        LocalDateTime warned = area("FAR").lastTrendAlert;
        assertEquals(time, warned);
        area("FAR").trendWarned = false; // as if the rise had stopped and started again
        time = time.plusMinutes(1);
        count("FAR", 40);
        assertEquals(1, alerts(AlertKind.TREND).size(), "within ten minutes: quiet");
        assertEquals(warned, area("FAR").lastTrendAlert);
        area("FAR").trendWarned = false;
        area("FAR").lastTrendAlert = time.minusMinutes(10);
        time = time.plusMinutes(1);
        count("FAR", 46);
        assertEquals(2, alerts(AlertKind.TREND).size(), "ten minutes on: warned again");
        assertEquals(time, area("FAR").lastTrendAlert);
    }

    @Test
    void aTrendWarningOnlyStartsTheAutomaticIncidentWhenTheVenueSaysSo() {
        fill("SIDE", 10, 6, 4);
        assertEquals(1, alerts(AlertKind.TREND).size());
        assertNull(autoIncident("SIDE"), "34% is below the HIGH auto level");
    }

    @Test
    void aTrendCanStartTheAutomaticIncidentWhenTheVenueSaysSo() {
        CrowdMonitor t = load(VENUE.replace("auto: CROWD HIGH", "auto: CROWD CRITICAL trend"));
        m = t;
        Result r = fill("FAR", 10, 6, 4);
        Incident i = autoIncident("FAR");
        assertNotNull(i);
        assertEquals("Automatic: Far room at 34% (rising fast, CRITICAL expected in about 10 min)", i.details);
        assertTrue(r.message.contains(" AUTO: " + i), r.message);
    }

    // ------------------------------------------------------------------ moving people

    @Test
    void peopleWalkingBetweenTwoLinkedAreasMoveTogether() {
        count("HALL", 30);
        Result r = m.movePeople("HALL", "SIDE", 10, Source.SENSOR);
        assertEquals("10 moved HALL -> SIDE.", r.message);
        assertEquals(20, area("HALL").occupancy);
        assertEquals(10, area("SIDE").occupancy);
    }

    @Test
    void movingMorePeopleThanCountedSaysTheCountWasTooLow() {
        count("HALL", 3);
        Result r = m.movePeople("HALL", "SIDE", 10, Source.SENSOR);
        assertEquals(
                "10 moved HALL -> SIDE. HALL had only 3 counted, so its count was too low: recount it.", r.message);
        assertEquals(0, area("HALL").occupancy);
        assertEquals(10, area("SIDE").occupancy);
    }

    @ParameterizedTest
    @CsvSource({"0", "10001", "-3"})
    void theNumberOfPeopleMustBeOneToTenThousand(int n) {
        assertEquals(
                "The number of people must be 1 to 10,000.", m.movePeople("HALL", "SIDE", n, Source.SENSOR).message);
    }

    @Test
    void tenThousandIsAllowed() {
        assertTrue(m.movePeople("HALL", "SIDE", 10_000, Source.SENSOR).ok);
    }

    @Test
    void movesBetweenWrongAreasAreRefused() {
        assertEquals("Choose at least one area.", m.movePeople("outside", " OUTSIDE ", 1, Source.SENSOR).message);
        assertEquals("Unknown area: NOPE", m.movePeople("NOPE", "HALL", 1, Source.SENSOR).message);
        assertEquals("Unknown area: NOPE", m.movePeople("HALL", "NOPE", 1, Source.SENSOR).message);
        assertEquals("From and to are the same area.", m.movePeople("HALL", "HALL", 1, Source.SENSOR).message);
        assertEquals(
                "HALL and FAR have no walking link: check which areas this counter is between.",
                m.movePeople("HALL", "FAR", 1, Source.SENSOR).message);
        assertEquals(
                "HALL is not an exit: people can only enter or leave the venue through an exit area.",
                m.movePeople("OUTSIDE", "HALL", 1, Source.SENSOR).message);
        assertEquals(
                "SIDE is not an exit: people can only enter or leave the venue through an exit area.",
                m.movePeople("SIDE", "OUTSIDE", 1, Source.SENSOR).message);
        assertEquals(0, area("HALL").occupancy, "nothing moved");
        assertNull(m.countCheck(), "and gate counting did not start");
    }

    @Test
    void peopleComingInAndGoingOutThroughTheGateAreCountedForTheCheck() {
        count("HALL", 20); // already inside before the gates count
        assertEquals("12 moved in through GATE.", m.movePeople("OUTSIDE", "GATE", 12, Source.SENSOR).message);
        assertEquals("4 moved out through GATE.", m.movePeople("GATE", "outside", 4, Source.SENSOR).message);
        assertEquals(8, area("GATE").occupancy);
        long[] g = m.gateCounts();
        assertEquals(20, g[0], "the starting point: the people already counted");
        assertEquals(12, g[1]);
        assertEquals(4, g[2]);
        assertEquals(1, g[3]);
        assertArrayEquals(new long[] {28, 28, 0}, m.countCheck());
    }
}
