package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The system only proposes an evacuation; an officer starts or dismisses it. One behaviour a test. */
class EvacuationProposalTest {
    static final String VENUE = """
        venue: Propose
        code: propose
        thresholds: 40 70 90
        propose: 10
        cover: off
        area: GATE | Gate | North | ENTRANCE | 500
        area: HALL | Hall | North | HALL | 200
        area: SHOP | Shop | South | HALL | 200
        link: GATE HALL 2
        link: HALL SHOP 2
        exit: GATE
        zone: Hall block | HALL
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | GATE | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String venue) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(venue), true);
    }

    @BeforeEach
    void load() {
        load(VENUE);
    }

    /** SHOP is CRITICAL and keeps rising, one count a minute, for the given minutes. */
    private String rising(int minutes) {
        String done = "";
        for (int k = 0; k <= minutes; k++) {
            m.updateOccupancy("SHOP", 182 + 2 * k, Source.SENSOR);
            done = m.tick();
            if (k < minutes) time = time.plusMinutes(1);
        }
        return done;
    }

    @Test
    void anAreaCriticalAndRisingForTheProposeTimeMakesAProposal() {
        assertFalse(rising(9).contains("PROPOSED"));
        time = time.plusMinutes(1);
        m.updateOccupancy("SHOP", 202, Source.SENSOR);
        assertTrue(m.tick().contains("PROPOSED SHOP"));
        assertEquals("SHOP", m.proposal()[0]);
        assertTrue(m.proposal()[1].startsWith("CRITICAL for 10 min"), m.proposal()[1]);
        assertNull(m.evacuationZone(), "only proposed, not started");
    }

    @Test
    void aCriticalAreaThatIsNotRisingIsNotProposed() {
        m.updateOccupancy("SHOP", 190, Source.SENSOR);
        time = time.plusMinutes(20);
        m.updateOccupancy("SHOP", 190, Source.SENSOR);
        assertFalse(m.tick().contains("PROPOSED"));
    }

    @Test
    void withoutExitsNothingIsProposed() {
        load(VENUE.replace("exit: GATE\n", ""));
        rising(12);
        assertNull(m.proposal());
    }

    @Test
    void aCrowdProposalIsWithdrawnWhenTheAreaIsNoLongerCritical() {
        rising(10);
        assertNotNull(m.proposal());
        m.updateOccupancy("SHOP", 120, Source.SENSOR);
        m.tick();
        assertNull(m.proposal());
    }

    @Test
    void anAlarmProposesItsFireZone() {
        Result r = m.alarm("HALL", null);
        assertTrue(r.ok, r.message);
        assertTrue(r.message.startsWith("Fire alarm at HALL"), r.message);
        assertEquals("Hall block", m.proposal()[0]);
    }

    @Test
    void anAlarmOutsideAFireZoneProposesItsSector() {
        assertTrue(m.alarm("SHOP", "Smoke").ok);
        assertEquals("South", m.proposal()[0]);
        assertEquals("Smoke at SHOP", m.proposal()[1]);
    }

    @Test
    void anAlarmProposalIsNotWithdrawnByCrowdLevels() {
        // a fire zone named after its one area: the proposal names an area that is not CRITICAL
        load(VENUE + "zone: SHOP | SHOP\n");
        m.alarm("SHOP", "Smoke");
        assertEquals("SHOP", m.proposal()[0]);
        m.tick();
        assertNotNull(m.proposal());
    }

    @Test
    void anAlarmNeedsAKnownAreaAndAShortText() {
        assertFalse(m.alarm("NOWHERE", null).ok);
        assertFalse(m.alarm("HALL", "x".repeat(121)).ok);
        assertNull(m.proposal());
    }

    @Test
    void anOfficerStartsTheProposedEvacuation() {
        m.alarm("SHOP", "Smoke");
        assertTrue(m.decideProposal(true, "Olga").ok);
        assertEquals("South", m.evacuationZone());
        assertNull(m.proposal());
    }

    @Test
    void anOfficerMayDismissIt() {
        m.alarm("SHOP", "Smoke");
        assertTrue(m.decideProposal(false, "Olga").ok);
        assertNull(m.proposal());
        assertNull(m.evacuationZone());
    }

    @Test
    void dismissingNeedsAnOfficersName() {
        m.alarm("SHOP", "Smoke");
        assertFalse(m.decideProposal(false, " ").ok);
        assertNotNull(m.proposal());
    }

    @Test
    void thereIsNothingToDecideWithoutAProposal() {
        assertFalse(m.decideProposal(true, "Olga").ok);
    }

    @Test
    void duringAnEvacuationNoNewProposalIsMade() {
        assertTrue(m.evacuate("North", "Olga").ok);
        rising(12);
        assertNull(m.proposal());
    }
}
