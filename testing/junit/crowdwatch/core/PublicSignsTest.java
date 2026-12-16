package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Messages for the public screens and PA: drafted, approved or rejected by an officer, or expired. */
class PublicSignsTest {
    static final String VENUE = """
        venue: Signs
        code: signs
        area: HALL | Hall | Ground | HALL | 200
        area: GATE | Gate | Ground | ENTRANCE | 100
        link: HALL GATE 2
        exit: GATE
        category: MED | Medical | CRITICAL | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String extra) {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE + extra), true);
    }

    @BeforeEach
    void loadWithSigns() {
        load("");
    }

    /** An evacuation drafts a message telling people to leave the zone. */
    private AutoRules.Announcement drafted() {
        assertTrue(m.evacuate("HALL", "Olga").ok);
        AutoRules.Announcement[] p = m.pendingAnnouncements();
        assertEquals(1, p.length);
        return p[0];
    }

    @Test
    void anEvacuationDraftsAMessageThatWaitsForAnOfficer() {
        AutoRules.Announcement a = drafted();
        assertEquals("PROPOSED", a.status);
        assertEquals("HALL", a.ref);
        assertTrue(a.text.contains("please leave HALL"), a.text);
    }

    @Test
    void withSignsOffNothingIsDrafted() {
        load("signs: off\n");
        assertTrue(m.evacuate("HALL", "Olga").ok);
        assertEquals(0, m.pendingAnnouncements().length);
    }

    @Test
    void approvingSendsTheMessageInTheOfficersName() {
        AutoRules.Announcement a = drafted();
        assertTrue(m.decideAnnouncement(a.id, true, "Omar").ok);
        assertEquals("SENT", a.status);
        assertEquals("Omar", a.decidedBy);
        assertEquals(0, m.pendingAnnouncements().length);
    }

    @Test
    void rejectingKeepsItFromThePublic() {
        AutoRules.Announcement a = drafted();
        assertTrue(m.decideAnnouncement(a.id, false, "Omar").ok);
        assertEquals("REJECTED", a.status);
    }

    @Test
    void aMessageIsDecidedOnlyOnce() {
        AutoRules.Announcement a = drafted();
        m.decideAnnouncement(a.id, false, "Omar");
        Result again = m.decideAnnouncement(a.id, true, "Omar");
        assertFalse(again.ok);
        assertTrue(again.message.contains("already REJECTED"), again.message);
    }

    @Test
    void anUnknownMessageNumberIsRefused() {
        assertFalse(m.decideAnnouncement(999, true, "Omar").ok);
    }

    @Test
    void aDecisionNeedsAnOfficersName() {
        AutoRules.Announcement a = drafted();
        assertFalse(m.decideAnnouncement(a.id, true, "").ok);
        assertEquals("PROPOSED", a.status);
    }

    @Test
    void aDraftNobodyDecidesOnExpiresAfterFifteenMinutes() {
        AutoRules.Announcement a = drafted();
        time = time.plusMinutes(AutoRules.ANNOUNCEMENT_MINUTES - 1);
        m.tick();
        assertEquals("PROPOSED", a.status);
        time = time.plusMinutes(1);
        m.tick();
        assertEquals("EXPIRED", a.status);
    }

    @Test
    void thereIsNoSecondDraftAboutTheSameThingWhileOneWaits() {
        drafted();
        m.endEvacuation("Olga");
        assertTrue(m.evacuate("HALL", "Olga").ok);
        assertEquals(1, m.pendingAnnouncements().length);
    }

    @Test
    void anOfficersOwnMessageIsSentAtOnce() {
        assertTrue(m.announce("  Gate 3 is closed  ", "Omar").ok);
        AutoRules.Announcement a = m.announcements().get(0);
        assertEquals("SENT", a.status);
        assertEquals("Gate 3 is closed", a.text);
        assertEquals("officer", a.ref);
    }

    @Test
    void anOfficersMessageNeedsTextOfAtMost300Characters() {
        assertFalse(m.announce(" ", "Omar").ok);
        assertFalse(m.announce("x".repeat(301), "Omar").ok);
        assertTrue(m.announce("x".repeat(300), "Omar").ok);
    }
}
