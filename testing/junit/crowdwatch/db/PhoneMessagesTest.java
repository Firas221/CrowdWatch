package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.UnitChannel;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The messages on the units' phones survive a restart and a takeover. They were kept in memory only: a scout who waited before a
 * fire was told "GO ON", the server was restarted before the phone had asked, and nobody ever read it.
 */
class PhoneMessagesTest {
    private static final String VENUE = """
        venue: Kept
        code: kept
        ack: 2
        exit: GATE
        area: GATE | Gate | Outside | EXIT | 1000
        area: HALL | Hall | Inside | HALL | 100
        area: BAR | Bar | Inside | HALL | 100
        link: GATE HALL 1
        link: HALL BAR 1
        category: MED | Medical | CRITICAL | first-aid
        category: LOST | Lost person | HIGH | lost-person | personal
        unit: M1 | Medic | GATE | first-aid
        unit: S1 | Steward | HALL | lost-person
        """;

    @TempDir
    Path dir;

    // not a whole second: a phone knows a message by its time
    private LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0, 0, 123_456_789);
    private CrowdMonitor m;
    private Database db;

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        db = new Database(dir.resolve("kept").toString());
    }

    @AfterEach
    void close() {
        db.close();
    }

    private void restart() throws Exception {
        db.save(m);
        db.close();
        db = new Database(dir.resolve("kept").toString());
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
    }

    private List<String> list(String unit) {
        List<String> l = new ArrayList<>();
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) {
            UnitMessage x = in.get(k);
            l.add(x.number + " " + x.time + " " + x.kind + " " + x.incidentId + " " + x.sign + " " + x.text);
        }
        return l;
    }

    private String last(String unit) {
        return m.findUnit(unit).inbox.last().text;
    }

    private void minutes(int n) {
        for (int k = 0; k < 4 * n; k++) {
            time = time.plusSeconds(15);
            m.tick();
        }
    }

    @Test
    void everyListIsTheSameAfterwards() throws Exception {
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        m.broadcast("the lift is out of order", "Ann");
        m.messageUnit("S1", "come to the desk", "Ann", 0);
        m.updateOccupancy("BAR", 95, Source.STAFF);
        m.evacuate("Outside", "Ann");
        List<String> medic = list("M1"), steward = list("S1");
        assertTrue(medic.size() >= 3 && steward.size() >= 4, medic + " " + steward);
        restart();
        assertEquals(medic, list("M1"));
        assertEquals(steward, list("S1"));
        assertFalse(m.evacuate("Outside", "Ann").message.contains("new orders sent"), "they know their orders");
        for (int k = 0; k < 25; k++) m.messageUnit("S1", "number " + k, "Ann", 0);
        steward = list("S1");
        assertEquals(20, steward.size());
        restart();
        restart();
        assertEquals(steward, list("S1"));
        assertEquals(medic, list("M1"));
        try (Connection c = db.open(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT text FROM inbox WHERE unit_id = 'S1'")) {
            int rows = 0;
            for (; rs.next(); rows++) assertTrue(rs.getString(1).startsWith(FieldCipher.PREFIX), "encrypted: it may name somebody");
            assertEquals(20, rows);
        }
    }

    // that was the last word, and after the restart everybody was told once more what they had to do
    @Test
    void whenAPartOfTheEvacuationIsOverTheOrderFromBeforeStillHolds() throws Exception {
        m.moveUnit("S1", "BAR", null);
        m.evacuate("BAR", "Ann");
        m.evacuate("HALL", "Ann");
        assertTrue(m.endEvacuation("Ann", "HALL").ok);
        assertEquals("Evacuation of HALL ended by Ann, but the evacuation of BAR GOES ON.", last("S1"));
        List<String> medic = list("M1"), steward = list("S1");
        restart();
        assertEquals(steward, list("S1"));
        assertEquals(medic, list("M1"));
    }

    @Test
    void aMessageChangesOneRowAndNotTheWholeList() throws Exception {
        for (int k = 0; k < 30; k++) m.messageUnit("S1", "number " + k, "Ann", 0);
        db.save(m);
        db.save(m);
        assertEquals(0, db.lastWritten());
        m.broadcast("x", "Ann");
        db.save(m);
        assertTrue(db.lastWritten() < 12, db.lastWritten() + " rows"); // two lists, the alert, the officer, one that fell out
    }

    @Test
    void thatSomebodyMayGoOnIsNotForgotten() throws Exception {
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        m.acknowledge("M1");
        m.block("BAR", null, "smoke", true, "Ann");
        Incident i = m.findIncident(1001);
        assertNotNull(m.stopped(i));
        assertEquals("", m.goesOn(i));
        m.unblock("BAR", null, "Ann");
        assertEquals("GO ON: ", m.goesOn(i));
        assertTrue(last("M1").startsWith("GO ON: TASK I1001"), last("M1"));
        restart();
        i = m.findIncident(1001);
        assertEquals("GO ON: ", m.goesOn(i));
        assertTrue(last("M1").startsWith("GO ON: TASK I1001"), last("M1"));
        minutes(3); // the reminder says it too
        assertTrue(last("M1").startsWith("REMINDER - not acknowledged: GO ON: TASK I1001"), last("M1"));
        assertTrue(m.acknowledge("M1").ok);
        assertEquals("", m.goesOn(i));
        restart();
        assertEquals("", m.goesOn(m.findIncident(1001)));
    }

    @Test
    void norThatAPersonHasDecidedIt() throws Exception {
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        m.block("BAR", null, "smoke", true, "Ann");
        assertTrue(m.decideStopped(1001, true).ok);
        restart();
        Incident i = m.findIncident(1001);
        assertEquals("GO IN: ", m.goesOn(i));
        m.unblock("BAR", null, "Ann");
        m.block("BAR", null, "smoke again", true, "Ann");
        assertEquals("GO IN: ", m.goesOn(i), "whom a person has sent is not stopped");
        assertTrue(m.confirmOnScene(1001).ok);
        assertEquals("", m.goesOn(i));
    }

    @Test
    void aRadioThatIsConnectedAfterwardsGetsWhatStillHolds() throws Exception {
        m.moveUnit("S1", "BAR", null);
        m.moveUnit("M1", "HALL", null);
        m.block("BAR", null, "smoke", true, "Ann");
        restart();
        List<String> sent = new CopyOnWriteArrayList<>();
        m.addChannel(new UnitChannel() {
            @Override
            public String name() {
                return "radio";
            }

            @Override
            public void deliver(Unit unit, UnitMessage message) {
                sent.add(unit.id + " " + message.kind + " " + message.text);
            }
        });
        assertTrue(m.awaitListeners(5000));
        assertEquals(2, sent.size(), sent.toString());
        assertTrue(sent.stream().anyMatch(x -> x.startsWith("S1 HOLD GET OUT of BAR ")), sent.toString());
        assertTrue(sent.stream().anyMatch(x -> x.startsWith("M1 HOLD LET NOBODY INTO BAR ")), sent.toString());
    }

    @Test
    void aDayLaterNobodyNeedsThemButWhatHoldsIsToldAgain() throws Exception {
        m.messageUnit("S1", "come to the desk", "Ann", 0);
        m.moveUnit("S1", "BAR", null);
        m.block("BAR", null, "smoke", true, "Ann");
        time = time.plusHours(25);
        restart();
        assertEquals(1, m.findUnit("S1").inbox.size());
        assertTrue(last("S1").startsWith("GET OUT of BAR "), last("S1"));
        assertEquals(time, m.findUnit("S1").inbox.last().time);
        restart();
        assertEquals(1, m.findUnit("S1").inbox.size(), "once");
    }

    @Test
    void whatIsErasedIsErasedThereAsWell() throws Exception {
        m.reportIncident("LOST", "HALL", "Omar, 7 years, red shirt", "0501234567", null);
        assertTrue(list("S1").toString().contains("Omar"));
        restart();
        assertTrue(list("S1").toString().contains("Omar"));
        boolean found = false;
        for (String[] x : m.findText("red shirt")) found |= x[0].equals("phone of S1");
        assertTrue(found, "a request about personal data names the phones");
        m.resolve(1001, "with his mother");
        restart();
        assertFalse(list("S1").toString().contains("Omar"), list("S1").toString());
        assertFalse(list("M1").toString().contains("Omar"), list("M1").toString());
    }

    @Test
    void aDatabaseOfAnEarlierVersionHasNoneAndTheOrdersThatHoldAreThere() throws Exception {
        m.evacuate("Inside", "Ann");
        m.moveUnit("M1", "HALL", null);
        db.save(m);
        try (Connection c = db.open(); Statement s = c.createStatement()) {
            s.executeUpdate("DROP TABLE inbox");
        }
        db.close();
        db = new Database(dir.resolve("kept").toString());
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        assertEquals(1, m.findUnit("S1").inbox.size());
        assertEquals(MessageKind.EVACUATE, m.findUnit("S1").inbox.last().kind);
        assertTrue(last("S1").startsWith("EVACUATE Inside: guide everyone from HALL to exit GATE"), last("S1"));
    }

    @Test
    void theLongestOrderFits() throws Exception {
        String why = "\u0627\u0628".repeat(60);
        for (String a : new String[] {"BAR", "HALL"}) m.block(a, null, why, true, "Ann");
        m.block("GATE", "HALL", why, true, "Ann");
        m.block("HALL", "BAR", why, true, "Ann");
        m.evacuate("Inside", "Ann");
        List<String> steward = list("S1");
        assertTrue(last("S1").length() > 700, last("S1").length() + "");
        restart();
        assertEquals(steward, list("S1"));
    }
}
