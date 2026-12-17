package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Enums.Source;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The automatic save: soon after a change, not only every interval, so a killed process loses seconds. */
class AutosaveTest {
    @TempDir
    Path dir;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Database db;
    Autosave saver;
    final CopyOnWriteArrayList<String> failures = new CopyOnWriteArrayList<>();

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(DatabaseTest.VENUE), true);
        db = new Database(dir.resolve("stored").toString());
    }

    @AfterEach
    void close() {
        // stop(10) waits for a save that is running (stopNow does not), so the database is closed after it
        if (saver != null) saver.stop(10);
        db.close();
    }

    // looks every 50 ms for up to 30 s: a first save makes a new Derby database, which took over 5 s on a GitHub
    // Windows runner (the wait ends as soon as the save is there, so a fast machine waits no longer)
    private static void waitFor(BooleanSupplier ok, String what) throws InterruptedException {
        for (int k = 0; k < 600; k++) {
            if (ok.getAsBoolean()) return;
            Thread.sleep(50);
        }
        fail("timed out waiting for " + what);
    }

    @Test
    void aChangeIsSavedWithinSecondsLongBeforeTheRegularSave() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 1, failures::add).start();
        assertNull(m.lastSaved());
        m.updateOccupancy("HALL", 123, Source.STAFF);
        waitFor(() -> m.lastSaved() != null, "a save after the change");
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(db.load(again));
        assertEquals(123, again.findArea("HALL").occupancy);
        assertTrue(failures.isEmpty(), failures.toString());
    }

    @Test
    void aBurstOfChangesGivesOneSave() throws Exception {
        java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
        Database counting = new Database(dir.resolve("stored").toString()) {
            @Override
            public synchronized void save(CrowdMonitor mon) throws java.sql.SQLException {
                saves.incrementAndGet();
                super.save(mon);
            }
        };
        saver = new Autosave(m, () -> counting, 3600, 1, failures::add).start();
        for (int k = 0; k < 50; k++) m.updateOccupancy("HALL", k, Source.SENSOR);
        waitFor(() -> saves.get() == 1, "one save");
        Thread.sleep(1500);
        assertEquals(1, saves.get(), "nothing changed after it, so no second save");
        m.updateOccupancy("HALL", 99, Source.SENSOR);
        waitFor(() -> saves.get() == 2, "a later change, a later save");
        // the saver first, waiting for a save that is running: closed the other way round, a last save opens the
        // files again, and Windows cannot delete a folder with open files in it
        saver.stop(10);
        saver = null;
        counting.close();
    }

    @Test
    void switchedOffItSavesOnlyAtTheInterval() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 0, failures::add).start();
        m.updateOccupancy("HALL", 50, Source.STAFF);
        Thread.sleep(1500);
        assertNull(m.lastSaved());
    }

    @Test
    void aFailedSaveIsReportedAndTheNextChangeTriesAgain() throws Exception {
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "a file where the database folder should go");
        Database broken = new Database(blocker.resolve("stored").toString());
        Database[] target = {broken};
        saver = new Autosave(m, () -> target[0], 3600, 1, failures::add).start();
        m.updateOccupancy("HALL", 10, Source.STAFF);
        waitFor(() -> !failures.isEmpty(), "the failure is reported");
        target[0] = db; // the disk is back
        m.updateOccupancy("HALL", 20, Source.STAFF);
        waitFor(() -> m.lastSaved() != null, "saved on the next change");
        broken.close();
    }

    @Test
    void withoutADatabaseNothingIsSaved() throws Exception {
        saver = new Autosave(m, () -> null, 3600, 1, failures::add).start();
        m.updateOccupancy("HALL", 10, Source.STAFF);
        Thread.sleep(1500);
        assertNull(m.lastSaved());
        assertTrue(failures.isEmpty());
    }

    @Test
    void stoppingDoesNotWaitForAPlannedSave() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 30, failures::add).start();
        m.updateOccupancy("HALL", 10, Source.STAFF);
        Thread.sleep(200);
        long t0 = System.nanoTime();
        saver.stop(30);
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "stopped at once");
        assertNull(m.lastSaved());
    }
}
