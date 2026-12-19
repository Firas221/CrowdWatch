package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** How a count becomes a level, and an area's own arithmetic: percentage, density, readings, rate, time to a level. */
class CrowdLevelsTest {
    final LocalDateTime t0 = LocalDateTime.of(2026, 12, 16, 10, 0);

    private static Area area(int capacity) {
        return new Area("A", "Hall", "S", "HALL", capacity, false);
    }

    private static CrowdLevels levels(int... t) {
        CrowdLevels l = new CrowdLevels();
        l.setThresholds(t);
        return l;
    }

    // ------------------------------------------------------------------ CrowdLevels

    @Test
    void theDefaultsAre50_75_90AndTwoFourFivePeoplePerSquareMetre() {
        CrowdLevels l = new CrowdLevels();
        assertArrayEquals(new int[] {50, 75, 90}, l.thresholds());
        assertArrayEquals(new double[] {2.0, 4.0, 5.0}, l.density());
    }

    @Test
    void theThresholdsAreCopiedNotShared() {
        int[] t = {60, 80, 95};
        CrowdLevels l = levels(t);
        t[0] = 1;
        assertEquals(60, l.thresholds()[0]);
        double[] d = {1, 2, 3};
        l.setDensity(d);
        d[0] = 9;
        assertEquals(1.0, l.density()[0]);
    }

    @ParameterizedTest
    @CsvSource({
        "0, LOW",
        "59, LOW",
        "60, MODERATE",
        "79, MODERATE",
        "80, HIGH",
        "94, HIGH",
        "95, CRITICAL",
        "200, CRITICAL"
    })
    void aPercentageBecomesALevel(int percent, CrowdLevel level) {
        assertEquals(level, levels(60, 80, 95).forPercent(percent));
    }

    @ParameterizedTest
    @CsvSource({"0, LOW", "19, LOW", "20, MODERATE", "39, MODERATE", "40, HIGH", "49, HIGH", "50, CRITICAL"})
    void aDensityBecomesALevel(int people, CrowdLevel level) {
        Area a = area(1000);
        a.sizeM2 = 10;
        a.occupancy = people;
        assertEquals(level, new CrowdLevels().forDensity(a));
    }

    @Test
    void withoutASizeTheDensityLevelIsLow() {
        Area a = area(1000);
        a.occupancy = 999;
        assertEquals(CrowdLevel.LOW, new CrowdLevels().forDensity(a));
        a.sizeM2 = -1;
        assertEquals(CrowdLevel.LOW, new CrowdLevels().forDensity(a));
    }

    @Test
    void theMoreDangerousOfPercentageAndDensityWins() {
        CrowdLevels l = new CrowdLevels();
        Area a = area(1000);
        a.sizeM2 = 10;
        a.occupancy = 45; // 4.5 % but 4.5 people per m2
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
        Area b = area(100);
        b.sizeM2 = 1000;
        b.occupancy = 95; // 95 % but hardly any density
        assertEquals(CrowdLevel.CRITICAL, l.next(b, 2));
    }

    @Test
    void risingIsImmediate() {
        Area a = area(100);
        a.level = CrowdLevel.MODERATE;
        a.occupancy = 75;
        assertEquals(CrowdLevel.HIGH, new CrowdLevels().next(a, 2));
    }

    @Test
    void aLevelIsHeldUntilTheCountIsTheGivenPointsBelowItsThreshold() {
        CrowdLevels l = new CrowdLevels(); // HIGH from 75
        Area a = area(100);
        a.level = CrowdLevel.HIGH;
        a.occupancy = 74;
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
        a.occupancy = 73;
        assertEquals(CrowdLevel.MODERATE, l.next(a, 2));
        a.occupancy = 72;
        assertEquals(CrowdLevel.HIGH, l.next(a, 4), "a wider margin holds longer");
        a.occupancy = 74;
        assertEquals(CrowdLevel.MODERATE, l.next(a, 0), "no margin: drops at once");
    }

    @Test
    void eachLevelIsHeldAgainstItsOwnThreshold() {
        CrowdLevels l = new CrowdLevels();
        Area a = area(100);
        a.level = CrowdLevel.MODERATE;
        a.occupancy = 49;
        assertEquals(CrowdLevel.MODERATE, l.next(a, 2));
        a.occupancy = 48;
        assertEquals(CrowdLevel.LOW, l.next(a, 2));
        a.level = CrowdLevel.CRITICAL;
        a.occupancy = 89;
        assertEquals(CrowdLevel.CRITICAL, l.next(a, 2));
        a.occupancy = 88;
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
    }

    @Test
    void aLowAreaFollowsTheCountStraightAway() {
        Area a = area(100);
        a.occupancy = 10;
        assertEquals(CrowdLevel.LOW, new CrowdLevels().next(a, 2));
    }

    @Test
    void aDenseAreaIsHeldUntilItIsFivePercentBelowTheLimit() {
        CrowdLevels l = new CrowdLevels(); // HIGH from 4 people per m2
        Area a = area(100_000);
        a.sizeM2 = 100;
        a.level = CrowdLevel.HIGH;
        a.occupancy = 381; // 3.81 > 3.8
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
        a.occupancy = 380; // 3.8: not above 95 % of the limit
        assertEquals(CrowdLevel.MODERATE, l.next(a, 2));
    }

    @Test
    void duringAnEventTheThresholdsAreLower() {
        CrowdLevels l = new CrowdLevels();
        Area a = area(100);
        a.occupancy = 70;
        a.thresholdOffset = 5;
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
        assertEquals(85, l.criticalPercent(a));
        a.thresholdOffset = 0;
        assertEquals(90, l.criticalPercent(a));
    }

    @Test
    void theOffsetCountsForTheHoldToo() {
        CrowdLevels l = new CrowdLevels();
        Area a = area(100);
        a.level = CrowdLevel.HIGH;
        a.occupancy = 70;
        a.thresholdOffset = 4; // counts as 74
        assertEquals(CrowdLevel.HIGH, l.next(a, 2));
    }

    // ------------------------------------------------------------------ Area

    @Test
    void anAreaKeepsWhatItWasGiven() {
        Area a = new Area("G1", "Gate one", "North", "ENTRANCE", 300, true);
        assertEquals("G1", a.id);
        assertEquals("Gate one", a.name);
        assertEquals("North", a.sector);
        assertEquals("ENTRANCE", a.type);
        assertEquals(300, a.capacity);
        assertTrue(a.restricted);
        assertEquals(CrowdLevel.LOW, a.level);
        assertEquals("G1", a.toString());
        assertEquals(60, a.readings.capacity());
    }

    @ParameterizedTest
    @CsvSource({"0, 200, 0", "1, 200, 1", "199, 200, 100", "101, 200, 51", "99, 200, 50", "5, 0, 0", "5, -3, 0"})
    void thePercentageIsRounded(int occupancy, int capacity, int percent) {
        Area a = area(capacity);
        a.occupancy = occupancy;
        assertEquals(percent, a.percent());
    }

    @Test
    void theDensityIsPeoplePerSquareMetre() {
        Area a = area(100);
        a.occupancy = 30;
        assertEquals(0.0, a.density());
        a.sizeM2 = 12;
        assertEquals(2.5, a.density(), 1e-9);
    }

    @Test
    void readingsCloserThanTenSecondsReplaceTheNewest() {
        Area a = area(100);
        a.record(t0, 10);
        a.record(t0.plusSeconds(1), 11);
        assertEquals(2, a.readings.size(), "the first two are both kept");
        a.record(t0.plusSeconds(5), 12); // within 10 s of the one before the newest: replaces 11
        assertEquals(2, a.readings.size());
        assertEquals(12, a.readings.last().occupancy);
        a.record(t0.plusSeconds(10), 13); // 10 s after the one before the newest: appended
        assertEquals(3, a.readings.size());
        assertEquals(13, a.readings.last().occupancy);
    }

    @Test
    void theRateIsPeoplePerMinuteOverTheWindow() {
        Area a = area(1000);
        assertEquals(0.0, a.ratePerMinute(t0, 10), "no readings");
        a.record(t0, 100);
        a.record(t0.plusMinutes(2), 160);
        assertEquals(30.0, a.ratePerMinute(t0.plusMinutes(2), 10), 1e-9);
        a.record(t0.plusMinutes(4), 140);
        assertEquals(10.0, a.ratePerMinute(t0.plusMinutes(4), 10), 1e-9, "from the oldest reading in the window");
        assertEquals(-10.0, a.ratePerMinute(t0.plusMinutes(4), 3), 1e-9, "only readings within the window");
    }

    @Test
    void aRateNeedsAtLeastHalfAMinuteOfReadings() {
        Area a = area(1000);
        a.record(t0, 100);
        a.record(t0.plusSeconds(29), 200);
        assertEquals(0.0, a.ratePerMinute(t0.plusSeconds(29), 10));
        a.record(t0.plusSeconds(30), 200);
        assertEquals(200.0, a.ratePerMinute(t0.plusSeconds(30), 10), 1e-9);
    }

    @Test
    void readingsOlderThanTheWindowAreLeftOut() {
        Area a = area(1000);
        a.record(t0, 0);
        a.record(t0.plusMinutes(11), 50);
        a.record(t0.plusMinutes(12), 80);
        assertEquals(30.0, a.ratePerMinute(t0.plusMinutes(12), 10), 1e-9);
        assertEquals(0.0, a.ratePerMinute(t0.plusMinutes(30), 10), "every reading too old");
    }

    @Test
    void minutesToALevelAreRoundedUp() {
        Area a = area(200);
        a.occupancy = 100;
        assertEquals(4, a.minutesTo(90, 20), "80 people at 20 a minute");
        assertEquals(5, a.minutesTo(90, 19.9));
        assertEquals(-1, a.minutesTo(90, 0), "not filling");
        assertEquals(-1, a.minutesTo(90, -5));
        a.occupancy = 180;
        assertEquals(0, a.minutesTo(90, 0), "already there");
        a.occupancy = 181;
        assertEquals(0, a.minutesTo(90, 10));
    }
}
