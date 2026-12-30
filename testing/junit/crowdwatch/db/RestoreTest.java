package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Bringing back a backup is for the day the database is damaged. */
class RestoreTest {
    @TempDir Path dir;
    private final LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);

    // it said "stop the server first" whatever was wrong, so a damaged database could not be replaced
    @Test
    void aDamagedDatabaseIsReplacedButNotOneThatIsInUse() throws Exception {
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(DatabaseTest.VENUE), true);
        m.reportIncident("MED", "HALL", "in the backup", "", null);
        Database db = new Database(dir.resolve("stored").toString());
        db.save(m);
        LinkedList<String> days = Restore.dates(dir.toFile(), "stored");
        for (int k = 0; k < 500 && days.isEmpty(); k++, days = Restore.dates(dir.toFile(), "stored")) Thread.sleep(20);
        String day = days.getLast();

        // damaged, but a server has it open: it must not be taken away from under the server
        Files.delete(dir.resolve("stored").resolve("service.properties"));
        IllegalStateException used =
                assertThrows(IllegalStateException.class, () -> Restore.run(dir.toFile(), "stored", day));
        assertTrue(used.getMessage().startsWith("stop the server first"), used.getMessage());

        db.close();
        assertThrows(java.sql.SQLException.class, db::check, "it cannot be opened any more");
        // the same as Windows shows it: no dbex.lck, but a db.lck that cannot be deleted while the database is open
        Path stored = dir.resolve("stored"), lock = stored.resolve("db.lck");
        Files.deleteIfExists(stored.resolve("dbex.lck"));
        Files.deleteIfExists(lock);
        Files.createDirectories(lock.resolve("held"));
        assertThrows(IllegalStateException.class, () -> Restore.run(dir.toFile(), "stored", day));
        Files.delete(lock.resolve("held"));
        Files.delete(lock);
        Files.writeString(lock, "left over from a crash");
        String done = Restore.run(dir.toFile(), "stored", day);
        assertTrue(done.startsWith("Restored Stored from the backup of " + day + ": 1 incident(s) in progress"), done);
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(db.load(again));
        assertEquals("in the backup", again.incidentTree().inOrder().getLast().details);
        db.close();
    }
}
