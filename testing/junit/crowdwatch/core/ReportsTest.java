package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The period report: what is counted, the peaks and busiest hours, the response times, and its three formats. */
class ReportsTest {
    static final String VENUE = """
        venue: Report <Venue> & Co
        code: report
        thresholds: 40 70 90
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 200
        area: OPS | Ops room | Ground | RESTRICTED | 50 | restricted
        area: VOID | Nowhere | Ground | HALL | 0
        link: ENT HALL 2
        link: HALL OPS 1
        link: HALL VOID 1
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic one | ENT | first-aid
        """;
    static final String[] IDS = {"ENT", "HALL", "OPS", "VOID", "GONE"};
    static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    CrowdMonitor m;
    LinkedList<Records.Frame> frames = new LinkedList<>();
    LinkedList<Object[]> incidents = new LinkedList<>();
    LinkedList<Alert> alerts = new LinkedList<>();

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> DAY.atTime(12, 0));
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), false);
    }

    private void frame(LocalDateTime t, int ent, int hall) {
        frames.addLast(Records.frame(t, IDS, new int[] {ent, hall, 40, 5, 99}, new String[] {"LOW", "LOW", "LOW", "LOW", "LOW"}));
    }

    private static LocalDateTime at(int h, int min) {
        return DAY.atTime(h, min);
    }

    // id, category, area, reported, acknowledged, on scene, resolved, automatic
    private void incident(int id, String cat, LocalDateTime rep, Integer ackMin, Integer sceneMin, boolean auto) {
        incidents.addLast(new Object[] {
            id, cat, "ENT", rep, ackMin == null ? null : rep.plusSeconds(ackMin * 60L),
            sceneMin == null ? null : rep.plusSeconds(sceneMin * 60L), null, auto
        });
    }

    private Reports.Report build() {
        return Reports.build(m, DAY, DAY, frames, incidents, alerts);
    }

    private Object[] area(Reports.Report r, String id) {
        for (Object[] a : r.areas) if (a[0].equals(id)) return a;
        return null;
    }

    // ------------------------------------------------------------------ crowds

    @Test
    void onlyFramesInsideThePeriodCount() {
        frame(DAY.minusDays(1).atTime(23, 59), 100, 200);
        frame(at(0, 0), 10, 20); // the first minute of the period
        frame(at(23, 59), 10, 20); // the last
        frame(DAY.plusDays(1).atStartOfDay(), 100, 200); // the next day
        Reports.Report r = build();
        assertEquals(2, r.frames);
        assertEquals(10, area(r, "ENT")[2], "the peak is from inside the period");
    }

    @Test
    void theReportNamesItsVenueAndPeriod() {
        Reports.Report r = build();
        assertEquals("Report <Venue> & Co", r.venue);
        assertEquals(DAY, r.from);
        assertEquals(DAY, r.to);
    }

    @Test
    void thePeakIsTheHighestCountWithItsPercentAndFirstTime() {
        frame(at(9, 0), 30, 101);
        frame(at(10, 0), 30, 150);
        frame(at(11, 0), 30, 150); // the same count later does not move the peak
        Reports.Report r = build();
        Object[] hall = area(r, "HALL");
        assertEquals("Hall", hall[1]);
        assertEquals(150, hall[2]);
        assertEquals(75, hall[3]);
        assertEquals(at(10, 0), hall[4]);
        assertEquals(at(9, 0), area(r, "ENT")[4], "the first of equal peaks");
    }

    @Test
    void percentsAreRounded() {
        frame(at(9, 0), 0, 101); // 50.5 %
        assertEquals(51, area(build(), "HALL")[3]);
    }

    @Test
    void anAreaWithoutCapacityIsAtZeroPercent() {
        frame(at(9, 0), 0, 0);
        assertEquals(0, area(build(), "VOID")[3]);
    }

    @Test
    void staffOnlyAndUnknownAreasAreLeftOut() {
        frame(at(9, 0), 10, 20);
        Reports.Report r = build();
        assertNull(area(r, "OPS"));
        assertNull(area(r, "GONE"));
        assertEquals(3, r.areas.size());
    }

    @Test
    void theBusiestHourIsTheHourWithTheHighestAveragePercent() {
        frame(at(9, 0), 50, 0); // ENT 50 %
        frame(at(9, 30), 70, 0); // ENT 70 %: 9:00 averages 60 %
        frame(at(14, 0), 65, 0); // 14:00 averages 65 %
        frame(at(15, 0), 65, 0); // a tie: the earlier hour stays
        Object[] ent = area(build(), "ENT");
        assertEquals("14:00-15:00", ent[5]);
        assertEquals(65, ent[6]);
    }

    @Test
    void theLastHourOfTheDayEndsAtMidnight() {
        frame(at(23, 0), 90, 0);
        assertEquals("23:00-00:00", area(build(), "ENT")[5]);
    }

    @Test
    void theBusiestHourAverageIsRounded() {
        frame(at(9, 0), 50, 0);
        frame(at(9, 1), 51, 0); // 50.5 %
        assertEquals(51, area(build(), "ENT")[6]);
    }

    @Test
    void theBusiestAreasComeFirst() {
        frame(at(9, 0), 90, 20); // ENT 90 %, HALL 10 %
        Reports.Report r = build();
        assertEquals("ENT", r.areas.get(0)[0]);
        assertEquals("HALL", r.areas.get(1)[0]);
    }

    @Test
    void theVenueAveragePerHourCountsPublicAreasOnly() {
        // 35 people with the 5 in the area without a capacity (the staff room's 40 and the unknown area's 99 are
        // not counted), then 40: the hour averages 37.5, rounded to 38
        frame(at(9, 0), 10, 20);
        frame(at(9, 30), 15, 20);
        Reports.Report r = build();
        assertEquals(38, r.hourly[9]);
        assertEquals(0, r.hourly[10]);
    }

    // ------------------------------------------------------------------ incidents

    @Test
    void onlyIncidentsReportedInThePeriodCountAndEachOnce() {
        incident(1, "MED", at(0, 0), null, null, false);
        incident(1, "MED", at(0, 0), null, null, false); // the same incident read twice (memory and archive)
        incident(2, "MED", DAY.minusDays(1).atTime(23, 59), null, null, false);
        incident(3, "MED", DAY.plusDays(1).atStartOfDay(), null, null, false);
        incidents.addLast(new Object[] {4, "MED", "ENT", null, null, null, null, false});
        assertEquals(1, build().incidents);
    }

    @Test
    void automaticIncidentsAreCounted() {
        incident(1, "MED", at(9, 0), null, null, true);
        incident(2, "MED", at(9, 0), null, null, false);
        Reports.Report r = build();
        assertEquals(2, r.incidents);
        assertEquals(1, r.automatic);
    }

    @Test
    void incidentsAreCountedPerDay() {
        incident(1, "MED", at(9, 0), null, null, false);
        incident(2, "MED", at(10, 0), null, null, false);
        Reports.Report r = Reports.build(m, DAY.minusDays(1), DAY, frames, incidents, alerts);
        incident(3, "MED", DAY.minusDays(1).atTime(8, 0), null, null, false);
        r = Reports.build(m, DAY.minusDays(1), DAY, frames, incidents, alerts);
        assertEquals(2, r.days.size());
        assertArrayEquals(new Object[] {"2026-12-15", 1}, r.days.get(0));
        assertArrayEquals(new Object[] {"2026-12-16", 2}, r.days.get(1));
    }

    @Test
    void theTimesToAcknowledgeAndToBeOnSceneAreMedianAndNinetiethPercentile() {
        int[] ack = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        for (int k = 0; k < ack.length; k++) incident(k + 1, "MED", at(9, k), ack[k], ack[k] * 2, false);
        Reports.Report r = build();
        assertEquals(10, r.acknowledged);
        assertEquals(10, r.onScene);
        assertEquals(5.0, r.ackMedian); // nearest rank: the 5th of 10
        assertEquals(9.0, r.ackP90); // the 9th of 10
        assertEquals(10.0, r.sceneMedian);
        assertEquals(18.0, r.sceneP90);
    }

    @Test
    void timesAreInMinutesToATenth() {
        LocalDateTime rep = at(9, 0);
        incidents.addLast(new Object[] {1, "MED", "ENT", rep, rep.plusSeconds(100), null, null, false}); // 1.67 min
        assertEquals(1.7, build().ackMedian);
    }

    @Test
    void aTimeBeforeTheReportCountsAsZero() {
        LocalDateTime rep = at(9, 0);
        incidents.addLast(new Object[] {1, "MED", "ENT", rep, rep.minusMinutes(3), null, null, false});
        assertEquals(0.0, build().ackMedian);
    }

    @Test
    void withoutTimesTheMediansAreMinusOne() {
        incident(1, "MED", at(9, 0), null, null, false);
        Reports.Report r = build();
        assertEquals(0, r.acknowledged);
        assertEquals(-1, r.ackMedian);
        assertEquals(-1, r.ackP90);
        assertEquals(-1, r.sceneMedian);
        assertEquals(-1, r.sceneP90);
    }

    @Test
    void eachCategoryHasItsCountAndMedianTimeOnScene() {
        incident(1, "MED", at(9, 0), 1, 4, false);
        incident(2, "MED", at(9, 1), 1, null, false); // never on scene: counted, not timed
        incident(3, "MED", at(9, 2), 1, 8, false);
        incident(4, "FIRE", at(9, 3), null, null, false);
        Reports.Report r = build();
        assertArrayEquals(new Object[] {"FIRE", 1, -1.0}, r.categories.get(0));
        assertArrayEquals(new Object[] {"MED", 3, 4.0}, r.categories.get(1));
    }

    // ------------------------------------------------------------------ alerts

    @Test
    void overdueCheckInsUnansweredTasksAndSosCallsInThePeriodAreCounted() {
        long n = 1;
        // SOS calls are counted as incidents: they are kept for good, the alerts about them are not
        incident(1, "SOS", at(9, 0), null, null, false);
        incident(2, "SOS", DAY.minusDays(1).atTime(23, 59), null, null, false);
        for (AlertKind k : new AlertKind[] {AlertKind.SUPERVISION, AlertKind.SUPERVISION, AlertKind.NO_ACK, AlertKind.SOS, AlertKind.CROWD})
            alerts.addLast(new Alert(n++, at(9, 0), k, "x", "t"));
        alerts.addLast(new Alert(n++, DAY.minusDays(1).atTime(23, 59), AlertKind.SOS, "x", "t"));
        alerts.addLast(new Alert(n++, DAY.plusDays(1).atStartOfDay(), AlertKind.SOS, "x", "t"));
        alerts.addLast(new Alert(n, at(0, 0), AlertKind.NO_ACK, "x", "t"));
        Reports.Report r = build();
        assertEquals(2, r.overdue);
        assertEquals(2, r.noAnswer);
        assertEquals(1, r.sos);
        assertTrue(r.notes.isEmpty());
    }

    // a report of a month said "0 units did not answer" because only the last 1000 alerts are kept
    @Test
    void aReportOfALongPeriodSaysFromWhenOnAlertsAreCounted() {
        for (int k = 0; k < CrowdMonitor.MAX_ALERTS; k++) alerts.addLast(new Alert(k + 1, at(14, 0), AlertKind.CROWD, "x", "t"));
        Reports.Report r = build();
        assertEquals(
                "[Overdue check-ins and units that did not answer are counted from 2026-12-16 14:00 on: older alerts are not kept]",
                r.notes.toString());
        assertTrue(Reports.csv(r).endsWith("\nNote," + r.notes.getFirst() + "\n"));
        assertTrue(Reports.html(r).contains("<p><b>Note:</b> Overdue check-ins"));
    }

    @Test
    void anIncidentsTimesAreTakenFromIt() {
        Result made = m.reportIncident("MED", "ENT", "x", "", null);
        int id = Integer.parseInt(made.message.replaceAll("^I(\\d+).*$", "$1"));
        Object[] t = Reports.times(m.findIncident(id));
        assertEquals(id, t[0]);
        assertEquals("MED", t[1]);
        assertEquals("ENT", t[2]);
        assertEquals(DAY.atTime(12, 0), t[3]);
        assertNull(t[5]);
        assertEquals(false, t[7]);
    }

    // ------------------------------------------------------------------ formats

    private Reports.Report sample() {
        frame(at(9, 0), 90, 20);
        incident(1, "MED", at(9, 0), 2, 4, true);
        incident(2, "=SUM(A1)", at(9, 5), null, null, false);
        Reports.Report r = build();
        r.sos = 1;
        return r;
    }

    @Test
    void theCsvHasEverySectionInOrder() {
        String csv = Reports.csv(sample());
        String[] lines = csv.split("\n", -1);
        assertEquals("CrowdWatch report,Report <Venue> & Co,2026-12-16,2026-12-16", lines[0]);
        assertEquals("", lines[1]);
        assertEquals("Area,Name,Peak people,Peak %,Peak at,Busiest hour,Average % in that hour", lines[2]);
        assertEquals("ENT,Entrance,90,90,2026-12-16 09:00,09:00-10:00,90", lines[3]);
        assertTrue(csv.contains("\nHour,Average people on site\n00:00,0\n"), csv);
        assertTrue(csv.contains("\n09:00,115\n"), csv);
        assertTrue(csv.contains("\nDay,Incidents\n2026-12-16,2\n"), csv);
        assertTrue(csv.contains("\nCategory,Incidents,Median minutes to on scene\n'=SUM(A1),1,\nMED,1,4.0\n"), csv);
        assertTrue(csv.endsWith("\nMeasure,Value\nIncidents,2\nAutomatic incidents,1\nMedian minutes to acknowledge,2.0\n"
                + "90% acknowledged within (min),2.0\nMedian minutes to on scene,4.0\n90% on scene within (min),4.0\n"
                + "Officer check-in overdue,0\nUnits that did not answer a task,0\nSOS,1\n"), csv);
    }

    @Test
    void csvCellsCannotBecomeFormulasAndAreQuotedWhenNeeded() {
        Reports.Report r = new Reports.Report();
        r.venue = "A, \"B\"";
        r.from = DAY;
        r.to = DAY;
        for (String bad : new String[] {"=1", "+1", "-1", "@1", "x\ny"})
            r.categories.addLast(new Object[] {bad, 1, -1.0});
        String csv = Reports.csv(r);
        assertTrue(csv.startsWith("CrowdWatch report,\"A, \"\"B\"\"\",2026-12-16,2026-12-16\n"), csv);
        for (String ok : new String[] {"'=1,1,", "'+1,1,", "'-1,1,", "'@1,1,", "\"x\ny\",1,"})
            assertTrue(csv.contains("\n" + ok + "\n"), ok + " in " + csv);
    }

    @Test
    void emptyMeasuresAreBlankInTheCsv() {
        String csv = Reports.csv(build());
        assertTrue(csv.contains("\nMedian minutes to acknowledge,\n90% acknowledged within (min),\n"
                + "Median minutes to on scene,\n90% on scene within (min),\n"), csv);
    }

    @Test
    void thePageEscapesTextAndShowsEachFigure() {
        String page = Reports.html(sample());
        assertTrue(page.startsWith("<!DOCTYPE html><html><head><meta charset='utf-8'><title>CrowdWatch report - Report &lt;Venue&gt; &amp; Co</title>"), page);
        assertTrue(page.contains("<h1>Report &lt;Venue&gt; &amp; Co</h1><div>Report 2026-12-16 to 2026-12-16 - 1 minutes recorded</div>"), page);
        assertTrue(page.contains("<span class='k'><b>2</b>Incidents</span><span class='k'><b>1</b>Automatic</span>"), page);
        assertTrue(page.contains("<span class='k'><b>2.0</b>Median to acknowledge (min)</span><span class='k'><b>2.0 min</b>90% acknowledged within</span>"), page);
        assertTrue(page.contains("<span class='k'><b>4.0</b>Median to on scene (min)</span><span class='k'><b>4.0 min</b>90% on scene within</span>"), page);
        assertTrue(page.contains("<span class='k'><b>0</b>Check-in overdue</span><span class='k'><b>0</b>Unit did not answer</span><span class='k'><b>1</b>SOS</span>"), page);
        assertTrue(page.contains("<tr><td><b>ENT</b> Entrance</td><td>90 (90%)</td><td>2026-12-16 09:00</td><td>09:00-10:00 (90%)</td></tr>"), page);
        assertTrue(page.contains("<tr><td style='width:70px'>09:00</td><td><span class='bar' style='width:400px'></span> 115</td></tr>"), page);
        assertFalse(page.contains("<td style='width:70px'>10:00</td>"), "hours without people are left out");
        assertTrue(page.contains("<tr><td>2026-12-16</td><td>2</td></tr>"), page);
        assertTrue(page.contains("<tr><td>=SUM(A1)</td><td>1</td><td>-</td></tr><tr><td>MED</td><td>1</td><td>4.0 min</td></tr>"), page);
        assertTrue(page.endsWith("</table></body></html>"));
    }

    @Test
    void theBarsAreScaledToTheBusiestHour() {
        frame(at(9, 0), 50, 50); // 105 people (5 in the area without a capacity)
        frame(at(10, 0), 25, 0); // 30 people: 30 / 105 of the longest bar, 114 of 400 pixels
        String page = Reports.html(build());
        assertTrue(page.contains("<span class='bar' style='width:114px'></span> 30"), page);
    }

    @Test
    void missingMeasuresShowADashOnThePage() {
        String page = Reports.html(build());
        assertTrue(page.contains("<b>-</b>Median to acknowledge (min)"), page);
        assertTrue(page.contains("<b>-</b>90% acknowledged within"), page);
        assertTrue(page.contains("<b>-</b>Median to on scene (min)"), page);
        assertTrue(page.contains("<b>-</b>90% on scene within"), page);
    }
}
