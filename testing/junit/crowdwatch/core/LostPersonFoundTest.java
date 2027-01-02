package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A lost person found: who stays with them, who is told what, and an unaccompanied person found before anyone asks. */
class LostPersonFoundTest {
    // A -2- B -3- C -4- D in a line; H1 cannot search for people but can stay with one
    static final String VENUE = """
        venue: Found
        code: found
        lost: 2 3
        area: A | Area A | Ground | HALL | 200
        area: B | Area B | Ground | HALL | 200
        area: C | Area C | Ground | HALL | 200
        area: D | Area D | Ground | HALL | 200
        area: X | Island | Ground | HALL | 200
        link: A B 2
        link: B C 3
        link: C D 4
        exit: D
        category: LOST | Lost person | HIGH | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        unit: G1 | Guard one | A | lost-person
        unit: G2 | Guard two | C | lost-person
        unit: G3 | Guard three | D | lost-person
        unit: H1 | Helper | B | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    private CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    private Incident lost(String area, String details) {
        Result r = m.reportIncident("LOST", area, details, "", null);
        assertTrue(r.ok, r.message);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private UnitMessage last(String unit) {
        return m.findUnit(unit).inbox.last();
    }

    private Alert lastLostAlert() {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.LOST) return a;
        return null;
    }

    // ------------------------------------------------------------------ found

    // "go to A", said the message, and the task under it went on showing the way to where the person had been lost
    @Test
    void theTaskShowsTheWayToTheMeetingPointAndTheFinderWhereToBringThem() {
        Incident i = lost("B", "Man in a blue coat");
        m.reportPosition("H1", "A");
        i = m.findIncident(i.id);
        String on = i.unitId;
        assertEquals("G1", on);
        assertTrue(m.acknowledge(on).ok);
        assertNull(m.foundNow(i));
        assertTrue(m.found(i.id, "C", "G2").ok);
        assertEquals("B", i.area.id, "where they were last seen stays known");
        assertEquals(m.meetingFor("B"), i.place().id);
        assertEquals("FOUND at C: go to B to reunite the person with the reporter, then resolve.", m.foundNow(i));
        assertEquals("You are with the person of I1001: bring them to B. Route: [C -> B] (3 min).", m.brings(m.findUnit("G2")));
        assertNull(m.brings(m.findUnit(on)));
        assertNull(m.brings(m.findUnit("G3")));
        m.resolve(i.id, "reunited");
        assertNull(m.brings(m.findUnit("G2")));
    }

    // a visitor or the control room found them: nobody of the staff is there, so the unit of the case fetches them
    @Test
    void ifNobodyOfTheStaffIsWithThemTheUnitGoesThereFirst() {
        Incident i = lost("A", "Man in a blue coat");
        assertTrue(m.found(i.id, "C", "a visitor").ok);
        assertEquals("C", i.place().id);
        assertEquals("FOUND at C: go there, then bring the person to A.", m.foundNow(i));
        assertTrue(m.confirmOnScene(i.id).ok);
        assertEquals("C", m.findUnit("G1").area.id, "not where the person was lost");
        assertEquals("A", i.place().id);
        assertEquals("FOUND at C: bring the person to A, then resolve.", m.foundNow(i));
        m.reportPosition("G1", "B");
        assertEquals("A", i.place().id, "on the way it does not turn round");
        m.resolve(i.id, "reunited");
        assertEquals("A", m.findUnit("G1").area.id);
    }

    @Test
    void theUnitOfTheCaseFindsThemItself() {
        Incident i = lost("A", "Man in a blue coat");
        assertTrue(m.found(i.id, "C", "G1").ok);
        assertEquals("FOUND at C: bring the person to A, then resolve.", m.foundNow(i));
        assertNull(m.brings(m.findUnit("G1")), "its task says it");
    }

    @Test
    void whereTheyAreBroughtIsKnownAfterARestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        Incident i = lost("A", "Man in a blue coat");
        m.found(i.id, "C", "G2");
        var db = new crowdwatch.db.Database(dir.resolve("found").toString());
        db.save(m);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        db.close();
        i = m.findIncident(i.id);
        assertEquals("A", i.place().id);
        assertEquals("FOUND at C: go to A to reunite the person with the reporter, then resolve.", m.foundNow(i));
        assertNotNull(m.brings(m.findUnit("G2")));
    }

    // somebody who was found before anybody missed them: the unit goes to them, as before
    @Test
    void whoeverWasFoundAloneIsWhereTheyWereFound() {
        assertTrue(m.foundPerson("B", "a girl, 5", "", "H1").ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("B", i.place().id);
        assertNull(m.foundNow(i));
    }

    @Test
    void theFinderStaysWithThePersonAndTheUnitOnTheCaseGoesToTheMeetingPoint() {
        Incident i = lost("A", "Man in a blue coat");
        assertEquals("G1", i.unitId);
        time = time.plusMinutes(4);
        Result r = m.found(i.id, "C", " G2 ");
        assertEquals(
                "I1001 found at C. Lookout stopped; G2 brings the person to A. Resolve the case when they are reunited.",
                r.message);
        assertEquals(time, i.foundAt);
        assertEquals("C", i.foundWhere);
        assertEquals("G2", i.foundBy);
        assertEquals("FOUND at C by G2 after 4 min; bring to A", i.history.getLast().text);
        assertEquals(
                "FOUND I1001 at C: stay with the person and bring them to A via [C -> B -> A] (5 min). Check who they"
                        + " are with the reporter, then resolve.",
                last("G2").text);
        UnitMessage toCase = last("G1");
        assertEquals(MessageKind.TASK, toCase.kind);
        assertEquals(
                "I1001 FOUND at C by G2: go to A to reunite the person with the reporter, then resolve.", toCase.text);
        assertEquals(MessageKind.LOOKOUT, last("G3").kind);
        assertEquals("STAND DOWN lookout I1001: found at C. Thank you.", last("G3").text);
        assertEquals("STAND DOWN lookout I1001: found at C. Thank you.", last("H1").text);
        Alert a = lastLostAlert();
        assertEquals("I1001", a.ref);
        assertEquals("I1001 FOUND at C by G2 after 4 min; G2 brings them to A", a.text);
        assertEquals("G1", i.unitId, "the case stays with its unit");
        assertTrue(i.open());
    }

    @Test
    void foundByTheControlRoomTheUnitOnTheCaseStaysWithThePerson() {
        Incident i = lost("A", "Man in a blue coat");
        Result r = m.found(i.id, "A", "  ");
        assertTrue(r.message.contains("; G1 brings the person to A."), r.message);
        assertEquals("control room", i.foundBy);
        assertEquals(
                "FOUND I1001 at A: stay with the person and bring them to A. Check who they are with the reporter,"
                        + " then resolve.",
                last("G1").text,
                "already at the meeting point: no route");
        assertEquals("STAND DOWN lookout I1001: found at A. Thank you.", last("G2").text);
    }

    @Test
    void withoutAFinderTheControlRoomFinds() {
        Incident i = lost("A", "Man in a blue coat");
        m.found(i.id, "B", null);
        assertEquals("control room", i.foundBy);
        assertEquals("FOUND at B by control room after 0 min; bring to A", i.history.getLast().text);
    }

    @Test
    void aCaseNobodyWasOnGetsTheNearestFreeUnit() {
        m.duty("G1", false);
        m.duty("G2", false);
        m.duty("G3", false);
        Incident i = lost("A", "Man in a blue coat");
        assertEquals(IncidentStatus.WAITING, i.status);
        int before = m.findUnit("G1").inbox.size();
        Result r = m.found(i.id, "B", null);
        assertTrue(r.message.contains("; H1 brings the person to A."), r.message);
        assertEquals("H1", i.unitId);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertEquals(0, m.waitingCount());
        assertEquals("I1001 FOUND at B by control room after 0 min; H1 brings them to A", lastLostAlert().text);
        assertEquals(before, m.findUnit("G1").inbox.size(), "off duty: no stand-down");
    }

    @Test
    void aFreeFinderTakesACaseNobodyWasOn() {
        m.duty("G1", false);
        m.duty("G2", false);
        m.duty("G3", false);
        Incident i = lost("A", "Man in a blue coat");
        m.findUnit("G3").status = UnitStatus.AVAILABLE; // back, but not yet given the case
        assertEquals(IncidentStatus.WAITING, i.status);
        Result r = m.found(i.id, "B", "G3"); // H1 is nearer to B, but the finder is free
        assertTrue(r.message.contains("; G3 brings the person to A."), r.message);
        assertEquals("G3", i.unitId);
    }

    @Test
    void anOffDutyFinderHandsThePersonToTheUnitOnTheCase() {
        Incident i = lost("A", "Man in a blue coat");
        m.duty("G3", false);
        Result r = m.found(i.id, "D", "G3");
        assertTrue(r.message.contains("; G1 brings the person to A."), r.message);
    }

    @Test
    void withNobodyFreeTheControlRoomIsAskedToSendAUnit() {
        CrowdMonitor x = load(VENUE.replace("unit: H1 | Helper | B | first-aid\n", ""));
        x.duty("G1", false);
        x.duty("G2", false);
        x.duty("G3", false);
        x.reportIncident("LOST", "A", "Man in a blue coat", "", null);
        Result r = x.found(1001, "B", null);
        assertEquals("I1001 found at B. Lookout stopped. Resolve the case when they are reunited.", r.message);
        String text = null;
        for (Alert a : x.alerts()) if (a.kind == AlertKind.LOST && text == null) text = a.text;
        assertEquals("I1001 FOUND at B by control room after 0 min; send a unit to B", text);
    }

    @Test
    void foundIsRefusedForAWrongCaseOrPlace() {
        assertEquals("No incident I9.", m.found(9, "A", null).message);
        m.reportIncident("MED", "A", "fell", "", null);
        assertEquals("I1001 is not a lost-person case.", m.found(1001, "A", null).message);
        Incident i = lost("A", "Man in a blue coat");
        assertEquals("Unknown area: NOWHERE", m.found(i.id, "NOWHERE", null).message);
        assertFalse(m.found(i.id, "A", "x".repeat(41)).ok);
        assertNull(i.foundAt, "nothing recorded when refused");
        m.resolve(i.id, "");
        assertEquals("I1002 is already closed.", m.found(i.id, "A", null).message);
    }

    @Test
    void withNoPlaceAndNoFinderThePersonWasFoundWhereLastSeen() {
        Incident i = lost("B", "Man in a blue coat");
        m.found(i.id, " ", null);
        assertEquals("B", i.foundWhere);
    }

    // ------------------------------------------------------------------ an unaccompanied person

    @Test
    void anUnaccompaniedPersonWithNoOpenCaseToCompare() {
        Result r = m.foundPerson("C", "  Small boy crying ", " 0700 ", "G2");
        assertEquals("I1001 recorded and assigned to G2 at C. No open lost-person case to compare with.", r.message);
        Incident i = m.findIncident(1001);
        assertEquals("FOUND PERSON: Small boy crying", i.details);
        assertEquals("0700", i.contact);
        assertEquals("G2", i.foundBy);
        assertEquals(time, i.foundAt);
        assertEquals("C", i.foundWhere);
        assertEquals("Unaccompanied person found at C; open lost cases to compare: none", i.history.getLast().text);
        assertEquals(
                "Unaccompanied person found at C: Small boy crying. Compare with no open lost case",
                lastLostAlert().text);
        assertEquals("I1001", lastLostAlert().ref);
    }

    @Test
    void theOpenCasesAreListedToCompareButNotTheFoundOnes() {
        lost("A", "Man in a blue coat");
        Incident b = lost("B", "Woman in a red coat");
        Incident c = lost("C", "Girl with a dog");
        m.found(c.id, "C", null);
        Result r = m.foundPerson("D", "Elderly man", "", null);
        String list = "I1001 (Man in a blue coat, last seen A); I1002 (Woman in a red coat, last seen B)";
        assertTrue(r.message.endsWith(" Compare with: " + list + "."), r.message);
        Incident f = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("control room", f.foundBy);
        assertEquals("Unaccompanied person found at D; open lost cases to compare: " + list, f.history.getLast().text);
        assertEquals("Unaccompanied person found at D: Elderly man. Compare with " + list, lastLostAlert().text);
        assertNotNull(b);
    }

    @Test
    void withNoPlaceThePersonWasFoundWhereTheFinderIs() {
        m.foundPerson(" ", "Small boy", "", "G3");
        assertEquals("D", m.findIncident(1001).foundWhere);
        m.foundPerson("B", "Small girl", "", " ");
        assertEquals("control room", m.findIncident(1002).foundBy);
    }

    @Test
    void anUnaccompaniedPersonIsRefusedWithoutAPlaceADescriptionOrALostPersonCategory() {
        assertEquals("Where was the person found? Choose an area.", m.foundPerson(null, "Small boy", "", null).message);
        assertEquals(
                "Where was the person found? Choose an area.", m.foundPerson("NOWHERE", "Small boy", "", "G1").message);
        assertEquals("Describe the person who was found.", m.foundPerson("C", null, "", null).message);
        assertEquals("Describe the person who was found.", m.foundPerson("C", " ", "", null).message);
        assertFalse(m.foundPerson("C", "x".repeat(381), "", null).ok);
        assertTrue(m.foundPerson("C", "x".repeat(380), "", null).ok);
        assertFalse(m.foundPerson("C", "boy", "x".repeat(121), null).ok);
        CrowdMonitor none = load(VENUE.replace("lost-person", "searching"));
        assertEquals("This venue has no lost-person category.", none.foundPerson("C", "Small boy", "", null).message);
    }
}
