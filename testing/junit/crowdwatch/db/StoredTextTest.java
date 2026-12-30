package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Records;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Incident;
import crowdwatch.util.WallTime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What people type is saved whatever it is, is never readable in the database, and can never stop it from working. */
class StoredTextTest {
    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Database db;

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(DatabaseTest.VENUE), true);
        db = new Database(dir.resolve("stored").toString());
    }

    @AfterEach
    void close() {
        db.close();
    }

    private CrowdMonitor restarted() throws Exception {
        db.close();
        db = new Database(dir.resolve("stored").toString());
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(db.load(again));
        return again;
    }

    private static String repeat(String s, int chars) {
        return s.repeat(chars / s.length() + 1).substring(0, chars);
    }

    // 400 Hindi characters did not fit the column: every later save failed and everything since was lost
    @ParameterizedTest
    @CsvSource({"Hindi, मेरा बच्चा खो गया है", "Chinese, 我的孩子走丢了", "Arabic, ابني ضائع", "Latin, my son is lost", "emoji, 😀🚑"})
    void theLongestTextIsSavedInAnyScript(String script, String words) throws Exception {
        String details = repeat(words, 400).trim(), contact = repeat(words, 120).trim(), message = repeat(words, 500).trim();
        assertTrue(m.reportIncident("MED", "HALL", details, contact, null).ok);
        int id = m.nextIncidentId() - 1;
        assertTrue(m.messageFromUnit("M1", message, id, null).ok);
        assertTrue(m.reportIncident("MED", "GATE", "reported after it", "", null).ok);
        db.save(m);
        CrowdMonitor again = restarted();
        assertEquals(details, again.findIncident(id).details, script);
        assertEquals(contact, again.findIncident(id).contact, script);
        assertEquals(message, again.records.allMessages().get(0).text, script);
        assertEquals("reported after it", again.findIncident(id + 1).details);

        // and once more when it goes to the archive
        again.resolve(id, repeat(words, 300).trim());
        time = time.plusMinutes(31);
        again.tick();
        db.save(again);
        assertEquals(details, db.archive().search(words.substring(0, 4)).get(0)[4]);
    }

    // names in a venue file have no limit
    @Test
    void namesThatAreLongerThanTheirColumnDoNotStopTheSaves() throws Exception {
        CrowdMonitor long1 = new CrowdMonitor(() -> time);
        long1.setAutomation(false);
        long1.loadVenue(
                VenueProfile.parse(DatabaseTest.VENUE
                        .replace("venue: Stored", "venue: " + "Stored ".repeat(30))
                        .replace("| Medic |", "| " + "Medic ".repeat(30) + "|")),
                true);
        long1.reportIncident("MED", "HALL", "saved all the same", "", null);
        db.save(long1);
        CrowdMonitor again = restarted();
        assertTrue(again.findUnit("M1").name.startsWith("Medic Medic") && again.findUnit("M1").name.length() == 80);
        assertEquals("saved all the same", again.incidentTree().inOrder().getLast().details);
    }

    // a visitor could send this from the public page: the server then refused to start again
    @Test
    void aTextThatLooksEncryptedIsStoredLikeAnyOther() throws Exception {
        assertTrue(m.reportIncident("MED", "HALL", "enc1:", "enc1:hello", null).ok);
        db.save(m);
        Incident i = restarted().findIncident(m.nextIncidentId() - 1);
        assertEquals("enc1:", i.details);
        assertEquals("enc1:hello", i.contact);
    }

    @Test
    void oneTextThatCannotBeReadDoesNotKeepTheVenueFromStarting() throws Exception {
        m.reportIncident("MED", "HALL", "readable", "+966 500 000 001", null);
        db.save(m);
        sql("UPDATE incidents SET contact = 'enc1:hello'");
        CrowdMonitor again = restarted();
        Incident i = again.findIncident(m.nextIncidentId() - 1);
        assertEquals("readable", i.details);
        assertEquals(StoredTexts.UNREADABLE, i.contact);
        assertTrue(again.alerts().getFirst().text.startsWith("1 stored text(s) could not be read"));
    }

    @Test
    void aWrongDataKeyIsStillRefused() throws Exception {
        m.reportIncident("MED", "HALL", "readable", "", null);
        db.save(m);
        db.close();
        Files.delete(dir.resolve("data.key"));
        db = new Database(dir.resolve("stored").toString());
        Exception e = assertThrows(IllegalStateException.class, () -> db.load(new CrowdMonitor(() -> time)));
        assertTrue(e.getMessage().contains("different key"), e.getMessage());

        // also for a database from before the key check was stored with it
        Files.deleteIfExists(dir.resolve("data.key"));
        sql("DELETE FROM state WHERE name = 'data_key'");
        db = new Database(dir.resolve("stored").toString());
        e = assertThrows(IllegalStateException.class, () -> db.load(new CrowdMonitor(() -> time)));
        assertTrue(e.getMessage().contains("different key"), e.getMessage());
    }

    @Test
    void alertsHistoriesAndMessagesAreNotReadableInTheDatabase() throws Exception {
        assertTrue(m.foundPerson("GATE", "Girl, 5, yellow coat", "", "M1").ok);
        int id = m.nextIncidentId() - 1;
        m.messageFromUnit("M1", "Layla is with me", id, null);
        m.sos("HALL", "M1", "man with a knife");
        db.save(m);
        m.resolve(id, "handed to her father Sami Haddad");
        time = time.plusMinutes(31);
        m.tick();
        db.save(m);
        for (String table : new String[] {"alerts", "history", "history_archive", "messages"})
            for (String text : column(table)) assertTrue(text.isEmpty() || text.startsWith("enc1:"), table + ": " + text);
    }

    @Test
    void linesArchivedByAnEarlierVersionAreEncryptedWithTheNextSave() throws Exception {
        db.save(m);
        sql("INSERT INTO history_archive VALUES ('I', '900', 0, CURRENT_TIMESTAMP, 'Resolved after 5 min: Sami Haddad')");
        CrowdMonitor again = restarted();
        db.save(again);
        assertTrue(column("history_archive").get(0).startsWith("enc1:"));
        assertEquals("Resolved after 5 min: Sami Haddad", db.archive().searchLines("haddad").get(0)[2]);
    }

    @Test
    void afterTheRetentionTimeNotesTypedInAHistoryGoToo() throws Exception {
        m.reportIncident("MED", "HALL", "Fainted, Sami Haddad", "", null);
        int id = m.nextIncidentId() - 1;
        m.resolve(id, "taken home by his brother Omar Haddad");
        time = time.plusMinutes(31);
        m.tick();
        db.save(m);
        assertEquals(1, db.archive().searchLines("Omar Haddad").size());
        time = time.plusDays(31);
        db.save(m);
        assertTrue(db.archive().search("Haddad").isEmpty());
        assertTrue(db.archive().searchLines("Haddad").isEmpty());
        assertEquals(1, db.archive().searchLines("Resolved after 0 min: (note erased)").size(), "the rest stays");
    }

    @Test
    void theHourThatHappensTwiceIsKeptTwiceForReplay() throws Exception {
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"));
            Instant t = Instant.parse("2026-10-25T00:30:00Z"); // 02:30, the first time
            for (int k = 0; k < 2; k++) {
                time = WallTime.local(t.plusSeconds(k * 3600L).atZone(ZoneId.of("Europe/Berlin")));
                m.updateOccupancy("HALL", 10 + k, crowdwatch.model.Enums.Source.OFFICIAL);
                m.tick();
            }
            db.save(m);
            LinkedList<Records.Frame> f = db.archive().frames(time.minusHours(1), time.plusHours(1));
            assertEquals(2, f.size());
            assertEquals(60, WallTime.between(f.get(0).minute, f.get(1).minute).toMinutes(), "an hour apart, in order");
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void encryptedTextsAreCutToTheirColumnAtAWholeCharacter() {
        FieldCipher c = new FieldCipher(new byte[32]);
        String longText = "é😀好a".repeat(100);
        String stored = c.encrypt(longText, 200), back = c.decrypt(stored);
        assertTrue(stored.length() <= 200);
        assertTrue(longText.startsWith(back) && back.length() > 40);
        assertFalse(back.getBytes(StandardCharsets.UTF_8).length == 0 || Character.isHighSurrogate(back.charAt(back.length() - 1)));
        for (int n : new int[] {0, 1, 2, 3, 120, 400, 500})
            assertTrue(c.encrypt("好".repeat(n)).length() <= FieldCipher.size(n), "size for " + n);
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection("jdbc:derby:" + dir.resolve("stored"));
    }

    private void sql(String s) throws Exception {
        try (Connection c = connect();
                Statement st = c.createStatement()) {
            st.executeUpdate(s);
        }
    }

    private LinkedList<String> column(String table) throws Exception {
        LinkedList<String> out = new LinkedList<>();
        try (Connection c = connect();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT text FROM " + table)) {
            while (rs.next()) out.addLast(rs.getString(1));
        }
        assertFalse(out.isEmpty(), table);
        return out;
    }
}
