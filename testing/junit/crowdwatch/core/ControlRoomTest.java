package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The control room's own actions: units, the officer's check-in and review, acknowledgements, broadcasts. */
class ControlRoomTest {
    static final String VENUE = """
        venue: Control
        code: control
        thresholds: 40 70 90
        supervision: 20
        auto: CROWD HIGH
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 200
        area: STORE | Store Room | Ground | STORE | 20 | restricted
        area: ISLAND | Island | Ground | HALL | 50
        link: ENT HALL 2
        link: HALL STORE 1
        category: MED | Medical | CRITICAL | first-aid
        category: CROWD | Crowd build-up | HIGH | crowd-control
        unit: M1 | Medic | ENT | first-aid
        unit: G1 | Guard | HALL | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    // ---------------------------------------------------------------- units

    @Test
    void aUnitNeedsAnIdANameAndAKnownAreaAndItsIdIsUnique() {
        assertFalse(m.addUnit(" ", "Name", "ENT").ok);
        assertFalse(m.addUnit("X1", "", "ENT").ok);
        assertFalse(m.addUnit("m1", "Again", "ENT").ok, "IDs are not case-sensitive");
        assertFalse(m.addUnit("X1", "Name", "NOWHERE").ok);
        assertTrue(m.addUnit("x1", "Name", "ent", "first-aid", " ", null).ok);
        assertEquals("[first-aid]", m.findUnit("X1").skills.toString());
    }

    @Test
    void aUnitMovesOnlyToAnotherReachableArea() {
        assertFalse(m.moveUnit("NOPE", "HALL", null).ok);
        assertFalse(m.moveUnit("M1", "NOWHERE", null).ok);
        assertFalse(m.moveUnit("M1", "ENT", null).ok, "already there");
        assertFalse(m.moveUnit("M1", "ISLAND", null).ok, "no walking link");
        Result r = m.moveUnit("M1", "HALL", null);
        assertTrue(r.ok, r.message);
        assertEquals("HALL", m.findUnit("M1").area.id);
    }

    @Test
    void aRestrictedAreaNeedsTheNameOfWhoApprovedAndKeepsIt() {
        assertFalse(m.moveUnit("G1", "STORE", " ").ok);
        Result r = m.moveUnit("G1", "STORE", "Sam");
        assertTrue(r.message.endsWith("(approved by Sam)."), r.message);
        assertTrue(m.findUnit("G1").history.toString().contains("approved by Sam"));
    }

    // ---------------------------------------------------------------- the officer

    @Test
    void anOfficerChecksInWithANameOfAtMost40Characters() {
        assertFalse(m.officerCheckIn(null).ok);
        assertFalse(m.officerCheckIn("x".repeat(41)).ok);
        Result r = m.officerCheckIn("  Olga  ");
        assertTrue(r.message.startsWith("Olga checked in at"), r.message);
        assertTrue(r.message.contains("within 20 min"), r.message);
        assertEquals("Olga", m.officer());
    }

    @Test
    void theCheckInSaysHowManyAutomaticIncidentsAwaitReview() {
        m.updateOccupancy("HALL", 150, Source.SENSOR);
        assertTrue(m.officerCheckIn("Olga").message.contains("1 automatic incident(s) await your review"));
    }

    private Incident automatic() {
        m.updateOccupancy("HALL", 150, Source.SENSOR);
        Incident i = m.findIncident(m.findArea("HALL").autoIncident);
        assertTrue(i.automatic);
        return i;
    }

    @Test
    void confirmingAnAutomaticIncidentKeepsItOpenAndRecordsWhoReviewed() {
        Incident i = automatic();
        assertTrue(m.review(i.id, "Olga", true, "  seen on camera ").ok);
        assertEquals("Olga", i.reviewedBy);
        assertTrue(i.open());
        assertTrue(i.history.toString().contains("dispatch confirmed: seen on camera"));
        assertEquals(0, m.awaitingReview().length);
    }

    @Test
    void aFalseAlarmResolvesItAndFreesTheUnit() {
        Incident i = automatic();
        String unit = i.unitId;
        assertTrue(m.review(i.id, "Olga", false, null).ok);
        assertFalse(i.open());
        assertEquals(UnitStatus.AVAILABLE, m.findUnit(unit).status);
    }

    @Test
    void onlyAutomaticIncidentsAreReviewedAndOnlyOnce() {
        assertTrue(m.reportIncident("MED", "ENT", "fell", "", null).ok);
        assertFalse(m.review(m.nextIncidentId() - 1, "Olga", true, null).ok, "reported by a person");
        Incident i = automatic();
        m.review(i.id, "Olga", true, null);
        Result again = m.review(i.id, "Omar", false, null);
        assertFalse(again.ok);
        assertTrue(again.message.contains("already reviewed by Olga"));
        assertFalse(m.review(424242, "Olga", true, null).ok);
    }

    @Test
    void aReviewNeedsTheOfficersNameAndANoteOfAtMost200Characters() {
        Incident i = automatic();
        assertFalse(m.review(i.id, "", true, null).ok);
        assertFalse(m.review(i.id, "Olga", true, "x".repeat(201)).ok);
        assertNull(i.reviewedBy);
    }

    // ---------------------------------------------------------------- units answering

    @Test
    void anAcknowledgementIsRecordedOnce() {
        assertTrue(m.reportIncident("MED", "ENT", "fell", "", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("M1 acknowledged " + i + ".", m.acknowledge("M1").message);
        LocalDateTime first = i.acknowledged;
        time = time.plusMinutes(1);
        assertTrue(m.acknowledge("M1").message.contains("already acknowledged"));
        assertEquals(first, i.acknowledged);
    }

    @Test
    void aUnitWithoutATaskCanStillAnswer() {
        assertEquals("M1 has no open task.", m.acknowledge("m1").message);
        assertFalse(m.acknowledge("NOPE").ok);
    }

    @Test
    void aDevicePollShowsTheUnitIsOnline() {
        m.devicePoll("M1");
        assertEquals(time, m.findUnit("M1").lastContact);
        assertDoesNotThrow(() -> m.devicePoll("NOPE"));
    }

    // ---------------------------------------------------------------- broadcast

    @Test
    void aBroadcastGoesToEveryUnitOnDuty() {
        m.findUnit("G1").status = UnitStatus.OFF_DUTY;
        Result r = m.broadcast(" Gate C closed ", "Olga");
        assertEquals("Message sent to 1 unit(s).", r.message);
        assertEquals("Olga", m.officer(), "a broadcast counts as a check-in");
    }

    @Test
    void aBroadcastNeedsTextOfAtMost300CharactersAndAnOfficer() {
        assertFalse(m.broadcast(null, "Olga").ok);
        assertFalse(m.broadcast("x".repeat(301), "Olga").ok);
        assertFalse(m.broadcast("Gate C closed", " ").ok);
    }

    // ---------------------------------------------------------------- places

    private static String ids(crowdwatch.ds.LinkedList<crowdwatch.model.Area> areas) {
        StringBuilder sb = new StringBuilder();
        for (crowdwatch.model.Area a : areas) sb.append(sb.length() == 0 ? "" : " ").append(a.id);
        return sb.toString();
    }

    @Test
    void aZoneIsAnAreaOrEveryAreaOfASector() {
        assertEquals("HALL", ids(m.zoneAreas(" hall ")));
        assertEquals("ENT HALL ISLAND STORE", ids(m.zoneAreas("ground")));
        assertEquals("", ids(m.zoneAreas(" ")));
        assertEquals("", ids(m.zoneAreas("Nowhere")));
    }

    @Test
    void aZoneMayBeAFireZoneOfTheVenueFile() {
        m.loadVenue(VenueProfile.parse(VENUE + "zone: West wing | HALL STORE HALL\n"), true);
        assertEquals("HALL STORE", ids(m.zoneAreas("west wing")), "each area once");
        assertEquals("West wing", m.fireZoneOf("store"));
        assertNull(m.fireZoneOf("ENT"));
    }
}
