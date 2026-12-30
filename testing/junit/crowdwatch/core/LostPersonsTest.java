package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The lost-person workflow: lookout, widening search, escalation, found. One behaviour a test. */
class LostPersonsTest {
    static final String VENUE = """
        venue: Lost
        code: lost
        lost: 2 3
        area: A | Area A | Ground | HALL | 200
        area: B | Area B | Ground | HALL | 200
        area: C | Area C | Ground | HALL | 200
        area: D | Area D | Ground | HALL | 200
        area: S | Store | Ground | STORE | 20 | restricted
        link: A B 2
        link: B C 3
        link: C D 4
        link: A S 1
        exit: D
        category: LOST | Lost person | HIGH | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        unit: G1 | Guard one | A | lost-person
        unit: G2 | Guard two | C | lost-person
        unit: G3 | Guard three | D | lost-person
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private Incident lost(String details) {
        Result r = m.reportIncident("LOST", "A", details, "", null);
        assertTrue(r.ok, r.message);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource({
        "'Boy, red shirt', true",
        "'Elderly man with a cane', true",
        "'Woman in a wheelchair', true",
        "'Girl aged 7', true",
        "'man, 80 years', true",
        "'about 12yo', true",
        "'aged 13', false",
        "'74 years old', false",
        "'75 years', true",
        "'Tall man in a blue coat', false",
        "'room 150 years ago', false",
        "'gate 7, about 40 years, 2 bags', false",
        "'طفل يرتدي قميصاً أحمر', true",
        "'فُقدت الطفلة عند البوابة', true",
        "'ابنتي ضاعت', true",
        "'رجل مُسنّ معه عصا', true",
        "'امرأة على كرسي متحرك', true",
        "'عمره ٧ سنوات', true",
        "'رجل، 80 سنة', true",
        "'رجل عمره 74', false",
        "'رجل طويل بمعطف أزرق، 35 سنة', false"
    })
    void aChildOrAVulnerableAdultIsRecognisedFromTheDescription(String text, boolean vulnerable) {
        assertEquals(vulnerable, AutoRules.vulnerable(text));
    }

    @Test
    void noDescriptionIsNotVulnerable() {
        assertFalse(AutoRules.vulnerable(null));
    }

    @Test
    void aLostChildIsRaisedToCritical() {
        assertEquals(Priority.CRITICAL, lost("Boy, 6").priority);
    }

    @Test
    void aLostAdultKeepsTheCategorysPriority() {
        assertEquals(Priority.HIGH, lost("Man in a blue coat").priority);
    }

    @Test
    void theLookoutGoesToEveryUnitOnDutyExceptTheOneOnTheCase() {
        Result r = m.reportIncident("LOST", "A", "Man in a blue coat", "", null);
        assertTrue(r.message.contains("LOOKOUT sent to 2 unit(s)"), r.message);
    }

    @Test
    void theSearchStartsWithinTheVenuesRadiusAndLeavesOutRestrictedAreas() {
        Incident i = lost("Man in a blue coat");
        assertEquals("[A -> B]", m.searchAreas(i).toString());
    }

    @Test
    void withAutomationOffNoLookoutIsSent() {
        m.setAutomation(false);
        Incident i = lost("Man in a blue coat");
        assertEquals(0, i.searchMinutes);
        assertTrue(m.searchAreas(i).isEmpty());
    }

    @Test
    void theSearchWidensEveryFewMinutesWhileThePersonIsMissing() {
        Incident i = lost("Man in a blue coat");
        time = time.plusMinutes(2);
        assertFalse(m.tick().contains("WIDENED"));
        time = time.plusMinutes(1);
        assertTrue(m.tick().contains("WIDENED " + i));
        assertEquals(5, i.searchMinutes);
        assertEquals("[A -> B -> C]", m.searchAreas(i).toString());
    }

    @Test
    void after15MinutesTheCaseIsEscalatedOneLevel() {
        Incident i = lost("Man in a blue coat");
        time = time.plusMinutes(AutoRules.LOST_ESCALATE_MINUTES);
        assertTrue(m.tick().contains("LOST15 " + i));
        assertEquals(Priority.CRITICAL, i.priority);
        time = time.plusMinutes(1);
        assertFalse(m.tick().contains("LOST15"), "only once");
    }

    @Test
    void after30MinutesAuthoritiesAreSuggestedAndAPublicMessageIsDrafted() {
        Incident i = lost("Man in a blue coat");
        time = time.plusMinutes(AutoRules.LOST_ESCALATE_MINUTES);
        m.tick();
        time = time.plusMinutes(AutoRules.LOST_AUTHORITIES_MINUTES - AutoRules.LOST_ESCALATE_MINUTES);
        assertTrue(m.tick().contains("LOST30 " + i));
        assertEquals(1, m.pendingAnnouncements().length);
        assertEquals(i.toString(), m.pendingAnnouncements()[0].ref);
    }

    @Test
    void foundStopsTheLookoutAndExpiresTheDraftAboutTheCase() {
        Incident i = lost("Man in a blue coat");
        time = time.plusMinutes(AutoRules.LOST_ESCALATE_MINUTES);
        m.tick();
        time = time.plusMinutes(AutoRules.LOST_AUTHORITIES_MINUTES - AutoRules.LOST_ESCALATE_MINUTES);
        m.tick();
        Result r = m.found(i.id, "C", "G2");
        assertTrue(r.ok, r.message);
        assertEquals("C", i.foundWhere);
        assertEquals("G2", i.foundBy);
        assertEquals(0, m.pendingAnnouncements().length);
        assertFalse(m.tick().contains("WIDENED"), "a found case is not searched");
    }

    @Test
    void aCaseIsFoundOnlyOnce() {
        Incident i = lost("Man in a blue coat");
        m.found(i.id, "B", null);
        Result again = m.found(i.id, "C", null);
        assertFalse(again.ok);
        assertTrue(again.message.contains("already found at B"), again.message);
    }

    @Test
    void foundNeedsAnOpenLostPersonCaseAndAKnownArea() {
        assertFalse(m.found(424242, "A", null).ok);
        assertTrue(m.reportIncident("MED", "A", "fell", "", null).ok);
        assertFalse(m.found(m.nextIncidentId() - 1, "A", null).ok, "not a lost-person case");
        Incident i = lost("Man in a blue coat");
        assertFalse(m.found(i.id, "NOWHERE", null).ok);
    }

    @Test
    void withNoAreaGivenThePersonWasFoundWhereTheFinderIs() {
        Incident i = lost("Man in a blue coat");
        assertTrue(m.found(i.id, "", "G3").ok);
        assertEquals("D", i.foundWhere);
    }

    @Test
    void anUnaccompaniedPersonOpensACaseAndListsTheOpenOnesToCompare() {
        Incident open = lost("Boy, 6, red shirt");
        Result r = m.foundPerson("C", "Small boy crying", "", "G2");
        assertTrue(r.ok, r.message);
        assertTrue(r.message.contains("Compare with: " + open), r.message);
        Incident found = m.findIncident(m.nextIncidentId() - 1);
        assertNotNull(found.foundAt);
        assertEquals("C", found.foundWhere);
    }

    @Test
    void anUnaccompaniedPersonNeedsAPlaceAndADescription() {
        assertFalse(m.foundPerson("", "Small boy", "", null).ok);
        assertFalse(m.foundPerson("C", " ", "", null).ok);
    }

    @Test
    void theOpenCasesAreListedOldestFirst() {
        Incident a = lost("Man in a blue coat");
        time = time.plusMinutes(1);
        Incident b = lost("Woman in a red coat");
        Incident[] cases = m.lostCases();
        assertEquals(2, cases.length);
        assertSame(a, cases[0]);
        assertSame(b, cases[1]);
    }
}
