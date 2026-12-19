package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Scheduled peaks ({@code event:} lines): from the lead time before the start until the end, the zone's levels
 * start earlier and free units are sent ahead; afterwards the levels are normal again. Once a day each.
 */
class ScheduledEventsTest {
    static final String VENUE = """
        venue: Events
        code: events
        thresholds: 40 70 90
        eventlead: 30
        eventoffset: 10
        cover: off
        preposition: off
        holdflow: off
        reinforce: 0 0
        area: STAGE | Stage front | Arena | HALL | 100
        area: BAR | Bar | Arena | HALL | 100
        area: LOBBY | Lobby | Entry | HALL | 100
        area: OFFICE | Office | Arena | OFFICE | 10 | restricted
        link: STAGE BAR 2
        link: BAR LOBBY 3
        link: BAR OFFICE 1
        category: MED | Medical | CRITICAL | first-aid
        unit: U1 | Steward one | LOBBY | crowd-control
        unit: U2 | Steward two | LOBBY | crowd-control
        unit: U3 | Steward three | LOBBY | crowd-control
        event: 10:30 | 60 | Arena | Concert
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 9, 59);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        m.updateOccupancy("STAGE", 65, Source.STAFF); // MODERATE; HIGH once levels start 10 points earlier
    }

    private String lastEventAlert() {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.EVENT) return a.text;
        return null;
    }

    @Test
    void beforeTheLeadTimeNothingHappens() {
        assertFalse(m.tick().contains("EVENT"));
        assertTrue(m.activeEvents().isEmpty());
        assertEquals(CrowdLevel.MODERATE, m.findArea("STAGE").level);
    }

    @Test
    void atTheLeadTimeLevelsStartEarlierAndFreeUnitsAreSentAhead() {
        time = time.plusMinutes(1); // 10:00, 30 min before
        String done = m.tick();
        assertTrue(done.contains("EVENT Concert"), done);
        assertEquals(10, m.findArea("STAGE").thresholdOffset);
        assertEquals(0, m.findArea("LOBBY").thresholdOffset, "outside the zone");
        assertEquals(CrowdLevel.HIGH, m.findArea("STAGE").level, "65% counts as 75%");
        // areas in name order: BAR, then OFFICE (restricted: nobody), then STAGE
        assertEquals("BAR", m.findUnit("U1").stagedFor);
        assertEquals("STAGE", m.findUnit("U2").stagedFor);
        assertNull(m.findUnit("U3").stagedFor, "the last free unit of the entry stays there");
        assertSame(m.findArea("STAGE"), m.findUnit("U2").area);
        assertEquals(
                "MOVE TO STAGE for Concert at 10:30: be in position before the peak.",
                m.findUnit("U2").inbox.last().text);
        assertEquals(
                "Peak expected: Concert at 10:30 in Arena. Levels there start 10 points earlier until 11:30; 2 unit(s) sent ahead",
                lastEventAlert());
        assertEquals("Concert at 10:30 (Arena)", m.activeEvents().getFirst());
    }

    @Test
    void aUnitAlreadyInTheZoneStaysWhereItIsAndItsAreaGetsNoMore() {
        m.findUnit("U1").area = m.findArea("STAGE");
        time = time.plusMinutes(1);
        m.tick();
        assertNull(m.findUnit("U1").stagedFor, "already there: not pulled to the nearer BAR");
        assertSame(m.findArea("STAGE"), m.findUnit("U1").area);
        assertEquals("BAR", m.findUnit("U2").stagedFor);
        assertNull(m.findUnit("U3").stagedFor);
        assertTrue(lastEventAlert().endsWith("; 1 unit(s) sent ahead"), lastEventAlert());
    }

    @Test
    void withNoFreeUnitTheEventStillStartsAndSaysNoneWereSent() {
        for (String u : new String[] {"U1", "U2", "U3"}) m.findUnit(u).status = UnitStatus.OFF_DUTY;
        time = time.plusMinutes(1);
        m.tick();
        assertTrue(lastEventAlert().endsWith("; 0 unit(s) sent ahead"), lastEventAlert());
    }

    @Test
    void withAutomationOffNothingStartsUntilItIsOnAgain() {
        m.setAutomation(false);
        time = time.plusMinutes(1);
        assertFalse(m.tick().contains("EVENT"));
        assertEquals(0, m.findArea("STAGE").thresholdOffset);
        assertEquals(CrowdLevel.MODERATE, m.findArea("STAGE").level);
        assertNull(lastEventAlert());
        assertFalse(m.activeEvents().isEmpty(), "the event window itself is running");
        m.setAutomation(true);
        time = time.plusMinutes(10);
        assertTrue(m.tick().contains("EVENT Concert"));
        assertEquals(CrowdLevel.HIGH, m.findArea("STAGE").level);
    }

    @Test
    void theEventStartsOnceAndEndsOnceAtItsEnd() {
        time = time.plusMinutes(1);
        m.tick();
        time = time.plusMinutes(5);
        assertFalse(m.tick().contains("EVENT"), "started already");
        time = LocalDateTime.of(2026, 12, 16, 11, 29);
        assertFalse(m.tick().contains("EVENT_END"));
        assertFalse(m.activeEvents().isEmpty());
        time = time.plusMinutes(1); // 11:30
        String done = m.tick();
        assertTrue(done.contains("EVENT_END Concert"), done);
        assertEquals(0, m.findArea("STAGE").thresholdOffset);
        assertEquals(CrowdLevel.MODERATE, m.findArea("STAGE").level);
        assertEquals("Concert over: normal levels again in Arena", lastEventAlert());
        assertTrue(m.activeEvents().isEmpty());
        time = time.plusMinutes(1);
        assertFalse(m.tick().contains("EVENT"), "ended already");
    }

    @Test
    void theNextDayItRunsAgain() {
        time = time.plusMinutes(1);
        m.tick();
        time = LocalDateTime.of(2026, 12, 16, 11, 30);
        m.tick();
        time = LocalDateTime.of(2026, 12, 17, 10, 0);
        assertTrue(m.tick().contains("EVENT Concert"));
    }

    @Test
    void startedAfterTheEndTheEventIsSkippedForTheDay() {
        time = LocalDateTime.of(2026, 12, 16, 11, 30);
        String done = m.tick();
        assertFalse(done.contains("EVENT"), done);
    }

    @Test
    void theLevelIsTheHigherOfThePercentageAndTheDensity() {
        time = time.plusMinutes(1);
        m.tick();
        m.updateOccupancy("STAGE", 85, Source.STAFF); // 95% with the offset
        assertEquals(CrowdLevel.CRITICAL, m.findArea("STAGE").level);
    }
}
