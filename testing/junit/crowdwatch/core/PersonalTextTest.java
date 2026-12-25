package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import crowdwatch.model.Alert;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A person's data goes from every text that repeats it, and nobody else's texts are damaged. */
class PersonalTextTest {
    private static final String VENUE = """
        venue: People
        code: people
        area: HALL | Hall | Ground | HALL | 200
        area: GATE | Gate | Ground | ENTRANCE | 100
        link: HALL GATE 2
        exit: GATE
        category: LOST | Lost child | HIGH | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | HALL | first-aid,lost-person
        unit: S1 | Steward | GATE | lost-person
        """;

    private LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    private CrowdMonitor m;

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private int report(String category, String details, String contact) {
        assertTrue(m.reportIncident(category, "HALL", details, contact, null).ok);
        return m.nextIncidentId() - 1;
    }

    // everything the monitor would show or save, as one text
    private String everything() {
        StringBuilder sb = new StringBuilder();
        for (Alert a : m.alerts()) sb.append(a).append('\n');
        for (Incident i : m.incidentTree().inOrder()) {
            sb.append(i.details).append('|').append(i.contact).append('\n');
            for (HistoryEntry e : i.history) sb.append(e).append('\n');
        }
        for (Unit u : m.unitTree().inOrder()) {
            for (HistoryEntry e : u.history) sb.append(e).append('\n');
            for (int k = 0; k < u.inbox.size(); k++) sb.append(u.inbox.get(k)).append('\n');
        }
        for (AutoRules.Announcement a : m.announcements()) sb.append(a.text).append('\n');
        for (Records.Message x : m.records.allMessages()) sb.append(x.text).append('\n');
        for (String[] r : m.handovers()) sb.append(r[1]).append('\n');
        return sb.toString();
    }

    @Test
    void closingALostPersonCaseErasesTheDescriptionEverywhere() {
        int lost = report("LOST", "Layla Hassan, 5, yellow coat", "+966 501 234 567");
        assertTrue(m.foundPerson("GATE", "Boy, 6, blue shirt", "+966 509 999 999", "S1").ok);
        time = time.plusMinutes(31);
        m.tick();
        m.tick(); // drafts a public message with the description
        assertTrue(everything().contains("Attention please: we are looking for Layla Hassan"));
        m.resolve(lost, "reunited");
        assertFalse(everything().contains("Layla Hassan"), everything());
        assertFalse(everything().contains("501 234 567"));
        assertTrue(everything().contains("Boy, 6, blue shirt"), "the other person's case is untouched");
    }

    @Test
    void erasingOnRequestCoversMessagesPhotosAndNotes() {
        int id = report("MED", "Fainted, Sami Haddad", "+966 501 234 567");
        m.messageFromUnit("M1", "Sami Haddad is awake", id, "photo-1.jpg");
        m.messageUnit("M1", "Tell the family of Sami Haddad", "Olga", 0);
        m.resolve(id, "went home with Omar Haddad");
        assertTrue(m.erasePersonal(id, "boss"));
        m.eraseText("Sami Haddad", "boss"); // the message that was not about the incident
        String all = everything();
        assertFalse(all.contains("Haddad"), all);
        assertFalse(all.contains("501 234 567"), all);
        assertNull(m.records.message(1).photo);
        assertTrue(all.contains("Personal data erased on request by boss"));
        assertTrue(all.contains("Resolved after 0 min: (note erased)"));
    }

    @Test
    void plainWordsAreErasedOnlyInTheirOwnIncident() {
        int first = report("MED", "lost child", ""), second = report("MED", "lost child", "");
        assertTrue(m.reportIncident("LOST", "HALL", "another lost child", "", null).ok);
        m.erasePersonal(first, "boss");
        assertEquals(PersonalText.ERASED, m.findIncident(first).details);
        assertEquals("lost child", m.findIncident(second).details);
        assertTrue(everything().contains("Lost child reported at HALL"), "the name of the category stays");
        assertTrue(everything().contains("another lost child"));
    }

    // "the control room" given as the contact: every order lost these words when the case was closed
    @Test
    void wordsThatNameNobodyStayInTheServersOwnSentences() {
        String order = "Assist if you can and tell the control room.";
        for (String nobody : new String[] {"the control room", "Control room", "our main control room", "the information desk", "none", "No contact"})
            assertEquals(order, new PersonalText(7, "-").add(nobody).erase(order), nobody);
        String somebody = "Mrs Haddad in the control room";
        assertEquals("call -", new PersonalText(7, "-").add(somebody).erase("call " + somebody));
        assertEquals("(see I1001) called", new PersonalText(1001, "(see I1001)").add("0791234567").erase("0791234567 called"));
    }

    @Test
    void aTextIsFoundAndErasedWhateverItsCase() {
        int id = report("MED", "Call SAMI HADDAD's brother", "sami.haddad@example.com");
        m.sos("GATE", null, "sami haddad fell");
        assertEquals(1, m.findText("Sami Haddad").size() > 0 ? 1 : 0);
        assertTrue(m.eraseText("sami haddad", "boss") >= 2);
        assertEquals("Call (erased on request)'s brother", m.findIncident(id).details);
        assertTrue(m.findText("Sami Haddad").isEmpty());
        assertEquals(0, m.eraseText("sami haddad", "boss"), "nothing is left");
    }

    @Test
    void logsGetTheNumberOfTheIncidentInsteadOfTheDescription() {
        int id = report("LOST", "Layla Hassan, 5, yellow coat", "+966 501 234 567");
        assertEquals(
                "Compare with I" + id + " ((see I" + id + "), last seen HALL), call (see I" + id + ")",
                m.hidePersonal("Compare with I" + id + " (Layla Hassan, 5, yellow coat, last seen HALL), call +966 501 234 567"));
        assertEquals("nobody named", m.hidePersonal("nobody named"));
        assertNull(m.hidePersonal(null));
    }

    @Test
    void onlyTypedNotesAreTakenOffAHistoryLine() {
        assertEquals("Resolved after 3 min: (note erased)", PersonalText.withoutNote("Resolved after 3 min: Omar came"));
        assertEquals(
                "Resolved after 3 min: (note erased); personal data erased",
                PersonalText.withoutNote("Resolved after 3 min: Omar came; personal data erased"));
        assertEquals("Reassigned A1 -> A2: (note erased)", PersonalText.withoutNote("Reassigned A1 -> A2: knows Omar"));
        assertEquals(
                "Reviewed by Olga - false alarm: (note erased)",
                PersonalText.withoutNote("Reviewed by Olga - false alarm: Omar was filming"));
        for (String kept : new String[] {
            "Resolved after 3 min",
            "Resolved after 5 min: Closed automatically: HALL below HIGH for 10 min",
            "Assigned to A1",
            "Escalated HIGH -> CRITICAL: child or vulnerable person"
        }) assertEquals(kept, PersonalText.withoutNote(kept));
    }
}
