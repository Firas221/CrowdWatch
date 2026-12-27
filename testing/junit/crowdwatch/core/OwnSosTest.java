package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whoever calls for help is never sent to themselves. The control room read "assigned to A" or "A sent as backup", believed
 * that somebody was on the way to A, and nobody was.
 */
class OwnSosTest {
    static final String VENUE = """
        venue: Hall
        code: hall
        ack: 2
        exit: GATE
        area: HALL | Hall | Ground | HALL | 200
        area: SIDE | Side room | Ground | HALL | 200
        area: GATE | Gate | Ground | ENTRANCE | 100
        link: HALL SIDE 2
        link: SIDE GATE 2
        category: MED | Medical | CRITICAL | first-aid
        category: INFO | Question | LOW
        unit: A | Anna | HALL | first-aid
        unit: B | Ben | GATE | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    final Set<String> phonesOff = new HashSet<>();

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        m.officerCheckIn("Khalid");
        minutes(1);
    }

    private void minutes(int n) {
        for (int k = 0; k < 4 * n; k++) {
            time = time.plusSeconds(15);
            for (Unit u : m.unitTree().inOrder()) if (!phonesOff.contains(u.id)) m.devicePoll(u.id);
            m.tick();
        }
    }

    private Incident sosFromA() {
        m.sos(null, "A", "a man with a knife");
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private int orders(String unit) {
        int n = 0;
        var inbox = m.findUnit(unit).inbox;
        for (int k = 0; k < inbox.size(); k++) {
            MessageKind kind = inbox.get(k).kind;
            if (kind == MessageKind.SOS || kind == MessageKind.TASK || kind == MessageKind.BACKUP) n++;
        }
        return n;
    }

    @Test
    void theOtherOneIsSentAlsoWhenTheCallerStandsThere() {
        assertEquals("B", sosFromA().unitId);
        assertEquals(0, orders("A"));
    }

    @Test
    void whenThePhoneOfTheOtherIsSilentTheCallerIsNotTheBackup() {
        phonesOff.add("B");
        minutes(1);
        Incident i = sosFromA();
        assertEquals("B", i.unitId);
        String told = m.alerts().getFirst().text;
        assertTrue(told.contains("CALL B BY RADIO NOW"), told);
        assertFalse(told.contains("sent as backup"), "nobody else is there: " + told);
        assertEquals(0, orders("A"));
    }

    @Test
    void withNobodyElseItStaysOpenUntilSomebodyComes() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        Incident i = sosFromA();
        assertTrue(m.alerts().getFirst().text.contains("NO UNIT AVAILABLE"), m.alerts().getFirst().text);
        minutes(12); // the regular checks, and the stand-in after 10 min
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null); // A gets it, and closes it
        m.resolve(m.nextIncidentId() - 1, "told");
        minutes(1);
        assertEquals(IncidentStatus.WAITING, i.status, "the control room must see that nobody goes");
        assertNull(i.unitId);
        assertTrue(m.choices(i).isEmpty(), "nobody to choose");
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        minutes(1);
        assertEquals("B", i.unitId, "the first who is there");
    }

    @Test
    void whenTheOtherDoesNotAnswerTheCallerDoesNotGetIt() {
        Incident i = sosFromA();
        minutes(5); // a reminder after two minutes, unreachable after two more
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("B").status);
        assertNull(i.unitId);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertEquals(0, orders("A"));
        int told = 0;
        for (var a : m.alerts()) if (a.kind == AlertKind.NO_ACK && a.text.contains("no other unit free")) told++;
        assertEquals(1, told, "and the control room hears it");
    }

    @Test
    void afterARestartItIsStillNotSentToTheCaller(@TempDir Path dir) throws Exception {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        int id = sosFromA().id;
        Database db = new Database(dir.resolve("hall").toString());
        db.save(m);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        db.close();
        minutes(2);
        assertNull(m.findIncident(id).unitId);
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        assertEquals("B", m.findIncident(id).unitId);
    }

    @Test
    void whoOnlyHasASimilarNameIsSent() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.addUnit("A1", "Another", "HALL");
        m.addUnit("A2", "One more", "SIDE");
        m.sos(null, "A1", "help");
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("A", i.unitId, "A is not A1");
        m.sos("HALL", null, "SOS from unit A2: read out on the radio"); // typed by the control room, not pressed by A2
        i = m.findIncident(m.nextIncidentId() - 1);
        assertNotNull(i.unitId);
    }

    @Test
    void aPersonMayStillDecideIt() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        Incident i = sosFromA();
        assertTrue(m.reassign(i.id, "A", "Anna is with the woman who fell").ok);
        assertEquals("A", i.unitId);
    }
}
