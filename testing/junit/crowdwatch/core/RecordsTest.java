package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the monitor records beside its state: a frame a minute, the messages, and the weather. One behaviour a test. */
class RecordsTest {
    static final String VENUE = """
        venue: Records
        code: records
        thresholds: 40 70 90
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 200
        area: YARD | Yard | Ground | COURTYARD | 300
        link: ENT HALL 2
        link: HALL YARD 2
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic one | ENT | first-aid
        unit: M2 | Medic two | HALL | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0, 30);
    CrowdMonitor m;
    Records r;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), false);
        r = m.records;
    }

    private LinkedList<Alert> heatAlerts() {
        LinkedList<Alert> out = new LinkedList<>();
        for (Alert a : m.alerts()) if (a.kind == AlertKind.HEAT) out.addLast(a);
        return out;
    }

    // ------------------------------------------------------------------ frames

    @Test
    void aFrameHoldsEveryAreasCountAndLevelAtTheMinute() {
        m.updateOccupancy("HALL", 150, Source.SENSOR);
        r.sample(time);
        Records.Frame f = r.frames(time.minusHours(1), time.plusHours(1)).getFirst();
        assertEquals(LocalDateTime.of(2026, 12, 16, 10, 0), f.minute, "truncated to the minute");
        assertArrayEquals(new String[] {"ENT", "HALL", "YARD"}, f.ids);
        assertArrayEquals(new int[] {0, 150, 0}, f.occupancy);
        assertEquals("HIGH", f.level[1]);
        assertEquals("LOW", f.level[0]);
    }

    @Test
    void oneFrameAMinuteHowEverOftenItIsAsked() {
        r.sample(time);
        r.sample(time.plusSeconds(20));
        assertEquals(1, r.frames(time.minusHours(1), time.plusHours(1)).size());
        r.sample(time.plusSeconds(40)); // 10:01:10
        assertEquals(2, r.frames(time.minusHours(1), time.plusHours(1)).size());
        r.sample(time.minusMinutes(5)); // a clock going back adds nothing
        assertEquals(2, r.frames(time.minusHours(1), time.plusHours(1)).size());
    }

    @Test
    void framesAreReadBetweenTwoMinutesBothIncluded() {
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 16, 10, 0);
        for (int k = 0; k < 5; k++) r.sample(t0.plusMinutes(k));
        LinkedList<Records.Frame> mid = r.frames(t0.plusMinutes(1), t0.plusMinutes(3));
        assertEquals(3, mid.size());
        assertEquals(t0.plusMinutes(1), mid.getFirst().minute);
        assertEquals(t0.plusMinutes(3), mid.getLast().minute);
        assertEquals(0, r.frames(t0.plusMinutes(10), t0.plusMinutes(20)).size());
        assertEquals(t0, r.firstFrame());
    }

    @Test
    void withoutFramesThereIsNoFirstFrame() {
        assertNull(r.firstFrame());
    }

    @Test
    void unsavedFramesAreHandedOverOnceAndPutBackInOrderAfterAFailedSave() {
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 16, 10, 0);
        r.sample(t0);
        r.sample(t0.plusMinutes(1));
        LinkedList<Records.Frame> taken = r.takeUnsaved();
        assertEquals(2, taken.size());
        assertEquals(0, r.takeUnsaved().size(), "handed over once");
        r.sample(t0.plusMinutes(2));
        r.returnUnsaved(taken); // the save failed
        LinkedList<Records.Frame> again = r.takeUnsaved();
        assertEquals(3, again.size());
        assertEquals(t0, again.get(0).minute, "the returned frames first");
        assertEquals(t0.plusMinutes(2), again.get(2).minute);
    }

    @Test
    void atMostADayOfUnsavedFramesIsKept() {
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 16, 0, 0);
        for (int k = 0; k <= Records.FRAMES_KEPT; k++) r.sample(t0.plusMinutes(k));
        LinkedList<Records.Frame> taken = r.takeUnsaved();
        assertEquals(Records.FRAMES_KEPT, taken.size());
        assertEquals(t0.plusMinutes(1), taken.getFirst().minute, "the oldest went first");
    }

    @Test
    void aFrameReadBackFromTheDatabaseKeepsItsValues() {
        Records.Frame f = Records.frame(time, new String[] {"A"}, new int[] {7}, new String[] {"LOW"});
        assertEquals(time, f.minute);
        assertEquals(7, f.occupancy[0]);
    }

    @Test
    void aNewVenueClearsFramesMessagesAndWeather() {
        r.sample(time);
        m.messageUnit("M1", "hello", "op", 0);
        m.weather(35, 60);
        m.loadVenue(VenueProfile.parse(VENUE), false);
        assertNull(m.records.firstFrame());
        assertEquals(0, m.records.allMessages().size());
        assertNull(m.records.weatherNow(time));
        assertEquals(1, m.records.addMessage(time, "M1", true, "M1", 0, "x", null).id, "numbering starts again");
    }

    // ------------------------------------------------------------------ messages

    @Test
    void messagesAreNumberedInOrderAndFoundByNumber() {
        Records.Message a = r.addMessage(time, "M1", false, "op", 0, "go to the hall", null);
        Records.Message b = r.addMessage(time, "M2", true, "M2", 4, "on my way", "p.jpg");
        assertEquals(1, a.id);
        assertEquals(2, b.id);
        assertSame(b, r.message(2));
        assertNull(r.message(3));
        assertEquals("p.jpg", r.message(2).photo);
        assertTrue(r.message(2).fromUnit);
    }

    @Test
    void messagesAreFilteredByUnitAndByIncident() {
        r.addMessage(time, "M1", false, "op", 0, "a", null);
        r.addMessage(time, "M2", true, "M2", 4, "b", null);
        r.addMessage(time, "M1", true, "M1", 4, "c", null);
        assertEquals(2, r.messages("m1", 0).size(), "the unit, in any case");
        assertEquals(2, r.messages(null, 4).size());
        assertEquals(1, r.messages("M1", 4).size());
        assertEquals("c", r.messages("M1", 4).getFirst().text);
        assertEquals(3, r.messages(null, 0).size());
        assertEquals(3, r.messages(null, -1).size(), "a negative incident is no filter");
    }

    @Test
    void atMostAThousandMessagesAreKept() {
        for (int k = 0; k <= Records.MESSAGES_KEPT; k++) r.addMessage(time, "M1", true, "M1", 0, "m" + k, null);
        assertEquals(Records.MESSAGES_KEPT, r.allMessages().size());
        assertNull(r.message(1), "the oldest went");
        assertNotNull(r.message(2));
    }

    @Test
    void restoredMessagesKeepTheirNumbersAndNewOnesFollow() {
        r.restoreMessage(new Records.Message(41, time, "M1", true, "M1", 0, "old", null));
        r.restoreMessage(new Records.Message(7, time, "M1", true, "M1", 0, "older", null));
        assertEquals(42, r.addMessage(time, "M1", false, "op", 0, "new", null).id);
    }

    // ------------------------------------------------------------------ weather

    @ParameterizedTest
    @CsvSource({
        "20, 50, 19.3611", // the simple formula (mild)
        "32.2222, 70, 41.0677", // 90 F at 70 %: the NWS table gives 106 F
        "35, 10, 31.9164", // dry heat: the low-humidity adjustment
        "29, 90, 37.2312", // humid: the high-humidity adjustment
        "40, 40, 48.265",
        "27, 85, 30.2239" // humid but not above 85 %: no adjustment
    })
    void theHeatIndexFollowsTheWeatherServiceFormula(double t, double rh, double expected) {
        assertEquals(expected, Records.heatIndex(t, rh), 0.001);
    }

    @ParameterizedTest
    @CsvSource({
        "26.99, NONE",
        "27, CAUTION",
        "31.99, CAUTION",
        "32, EXTREME CAUTION",
        "40.99, EXTREME CAUTION",
        "41, DANGER",
        "53.99, DANGER",
        "54, EXTREME DANGER"
    })
    void theHeatBandsStartAt27_32_41And54(double hi, String band) {
        assertEquals(band, Records.heatBand(hi));
    }

    @Test
    void eachBandHasItsOwnAdvice() {
        assertTrue(Records.heatAdvice("EXTREME DANGER").startsWith("heat stroke likely"));
        assertTrue(Records.heatAdvice("DANGER").startsWith("heat exhaustion likely"));
        assertTrue(Records.heatAdvice("EXTREME CAUTION").startsWith("heat cramps"));
        assertTrue(Records.heatAdvice("CAUTION").startsWith("fatigue possible"));
        assertEquals("no heat stress", Records.heatAdvice("NONE"));
    }

    @ParameterizedTest
    @CsvSource({"-40.1, 50", "60.1, 50", "30, -0.1", "30, 100.1"})
    void impossibleWeatherIsRefused(double t, double rh) {
        Result res = m.weather(t, rh);
        assertFalse(res.ok);
        assertTrue(res.message.startsWith("Weather out of range"));
        assertNull(r.weatherNow(time));
    }

    @ParameterizedTest
    @CsvSource({"-40, 0", "60, 100"})
    void theLimitsThemselvesAreAccepted(double t, double rh) {
        assertTrue(m.weather(t, rh).ok);
    }

    @Test
    void aReadingIsRecordedWithItsHeatIndex() {
        Result res = m.weather(40, 40);
        assertEquals("Weather recorded. Heat index 48 C (40 C, 40 % humidity): DANGER.", res.message);
        double[] now = r.weatherNow(time);
        assertEquals(40, now[0]);
        assertEquals(40, now[1]);
        assertEquals(48.265, now[2], 0.001);
        assertEquals("DANGER", r.heatBandNow(time));
    }

    @Test
    void aReadingCountsForThreeHours() {
        m.weather(40, 40);
        assertNotNull(r.weatherNow(time.plusHours(2).plusMinutes(59)));
        assertNull(r.weatherNow(time.plusHours(3)));
        assertNull(r.heatBandNow(time.plusHours(3)));
    }

    @Test
    void aFirstMildReadingRaisesNoAlert() {
        m.weather(20, 50);
        assertEquals(0, heatAlerts().size());
        assertEquals("NONE", r.heatBandNow(time));
    }

    @Test
    void risingHeatAlertsWithTheOutdoorAreasAndWhatToDo() {
        m.weather(40, 40);
        Alert a = heatAlerts().getFirst();
        assertEquals("weather", a.ref);
        assertEquals(
                "HEAT Heat index 48 C (40 C, 40 % humidity): DANGER - outdoor areas ENT, YARD - "
                        + Records.heatAdvice("DANGER"),
                a.text);
    }

    @Test
    void theSameBandAgainRaisesNoNewAlert() {
        m.weather(40, 40);
        m.weather(40.5, 40);
        assertEquals(1, heatAlerts().size());
    }

    @Test
    void easingHeatIsAlertedAsEasing() {
        m.weather(40, 40);
        m.weather(30, 40);
        Alert a = heatAlerts().getFirst();
        assertEquals(2, heatAlerts().size());
        assertTrue(a.text.startsWith("Heat stress easing: Heat index"), a.text);
        assertTrue(a.text.endsWith(Records.heatAdvice(Records.heatBand(Records.heatIndex(30, 40)))), a.text);
    }

    @Test
    void goingBackToNoHeatStressIsAlertedToo() {
        m.weather(30, 60); // CAUTION or above
        m.weather(15, 40);
        assertEquals(2, heatAlerts().size());
        assertTrue(heatAlerts().getFirst().text.endsWith("no heat stress"));
    }

    @Test
    void aRiseBetweenTwoHeatBandsIsAlertedAsHeat() {
        m.weather(30, 40);
        m.weather(40, 40);
        assertTrue(heatAlerts().getFirst().text.startsWith("HEAT "));
    }

    @Test
    void withoutOutdoorAreasTheAlertNamesNone() {
        m.loadVenue(VenueProfile.parse(VENUE.replace("ENTRANCE", "HALL").replace("COURTYARD", "HALL")), false);
        m.weather(40, 40);
        assertFalse(heatAlerts().getFirst().text.contains(" - outdoor areas "), heatAlerts().getFirst().text);
    }
}
