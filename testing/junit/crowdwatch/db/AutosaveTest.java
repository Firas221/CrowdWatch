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

/** The automatic save: at once for whoever waits for it, soon after any other change, and every interval. */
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
            void saveNow(CrowdMonitor mon) throws java.sql.SQLException {
                saves.incrementAndGet();
                super.saveNow(mon);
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
    void whoWaitsIsToldWhenItIsInTheDatabase() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 0, failures::add).start();
        assertFalse(saver.upToDate());
        m.updateOccupancy("HALL", 77, Source.STAFF);
        assertTrue(saver.saved(30_000));
        assertTrue(saver.upToDate());
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(db.load(again));
        assertEquals(77, again.findArea("HALL").occupancy);
        m.updateOccupancy("HALL", 78, Source.STAFF);
        assertFalse(saver.upToDate(), "that one is not saved yet");
    }

    @Test
    void manyWhoWaitAreServedByFewSaves() throws Exception {
        java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
        db = new Database(dir.resolve("stored").toString()) {
            @Override
            void saveNow(CrowdMonitor mon) throws java.sql.SQLException {
                saves.incrementAndGet();
                super.saveNow(mon);
            }
        };
        saver = new Autosave(m, () -> db, 3600, 0, failures::add).start();
        assertTrue(saver.saved(30_000)); // the first one makes the database
        saves.set(0);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService phones = java.util.concurrent.Executors.newFixedThreadPool(60);
        java.util.List<java.util.concurrent.Future<Integer>> all = new java.util.ArrayList<>();
        for (int k = 0; k < 60; k++) {
            String help = "help " + k;
            all.add(phones.submit(() -> {
                go.await();
                int id;
                try (var lockHeld = m.write()) {
                    id = m.nextIncidentId();
                    m.sos("HALL", null, help);
                }
                return saver.saved(30_000) ? id : -1;
            }));
        }
        go.countDown();
        CrowdMonitor again = new CrowdMonitor(() -> time);
        for (var f : all) assertTrue(f.get() > 0);
        assertTrue(db.load(again));
        for (var f : all) assertNotNull(again.findIncident(f.get()), "whoever was told that it is saved finds it");
        phones.shutdown();
        assertTrue(saves.get() < 30, saves + " saves for 60 people");
    }

    // a disk that hangs must not hold up help: the first waits a little, those after it not at all
    // on a busy computer the save began a moment after the wait for it: then the next one waited for it as well
    @Test
    void aSaveThatHangsIsNotWaitedForByEverybodyAlsoIfItBeganLate() throws Exception {
        java.util.concurrent.CountDownLatch hangs = new java.util.concurrent.CountDownLatch(1);
        Database stuck = hanging(hangs);
        saver = new Autosave(
                        m,
                        () -> {
                            if (Thread.currentThread().getName().equals("autosave")) pause(200);
                            return stuck;
                        },
                        3600,
                        0,
                        failures::add)
                .start();
        assertFalse(saver.saved(600));
        long t0 = System.nanoTime();
        assertFalse(saver.saved(600));
        long next = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(next < 300, "the next one waited " + next + " ms");
        hangs.countDown();
        assertTrue(waited(() -> saver.saved(20_000)), "and it works again");
        saver.stop(10);
        saver = null;
        stuck.close();
    }

    // the copy for the standby waits up to 30 seconds: that a phone gave up after 1.5 says nothing about it
    @Test
    void whoeverHasMoreTimeStillWaitsForASaveThatIsOnlySlow() throws Exception {
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        Database late = hanging(slow);
        saver = new Autosave(m, () -> late, 3600, 0, failures::add).start();
        assertFalse(saver.saved(200));
        assertFalse(saver.saved(200), "whoever has no more time than that one does not wait at all");
        Thread disk = new Thread(() -> {
            pause(700);
            slow.countDown();
        });
        disk.start();
        assertTrue(saver.saved(30_000));
        disk.join();
        saver.stop(10);
        saver = null;
        late.close();
    }

    private static void pause(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // a database on a disk that hangs until the latch opens
    private Database hanging(java.util.concurrent.CountDownLatch hangs) {
        return new Database(dir.resolve("stored").toString()) {
            @Override
            void saveNow(CrowdMonitor mon) throws java.sql.SQLException {
                try {
                    hangs.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.saveNow(mon);
            }
        };
    }

    @Test
    void aSaveThatHangsIsNotWaitedForByEverybody() throws Exception {
        java.util.concurrent.CountDownLatch hangs = new java.util.concurrent.CountDownLatch(1);
        Database stuck = hanging(hangs);
        saver = new Autosave(m, () -> stuck, 3600, 0, failures::add).start();
        long t0 = System.nanoTime();
        assertFalse(saver.saved(300));
        long first = System.nanoTime() - t0;
        assertTrue(first >= 300_000_000L && first < 5_000_000_000L, "waited " + first / 1_000_000 + " ms");
        t0 = System.nanoTime();
        for (int k = 0; k < 20; k++) assertFalse(saver.saved(300));
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "twenty others hardly waited");
        hangs.countDown();
        assertTrue(waited(() -> saver.saved(20_000)), "and it works again");
        saver.stop(10);
        saver = null;
        stuck.close();
    }

    private static boolean waited(BooleanSupplier ok) throws InterruptedException {
        for (int k = 0; k < 100; k++, Thread.sleep(50)) if (ok.getAsBoolean()) return true;
        return false;
    }

    @Test
    void whoWaitsIsToldWhenItFails() throws Exception {
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "a file where the database folder should go");
        Database broken = new Database(blocker.resolve("stored").toString());
        saver = new Autosave(m, () -> broken, 3600, 0, failures::add).start();
        m.updateOccupancy("HALL", 10, Source.STAFF);
        long t0 = System.nanoTime();
        assertFalse(saver.saved(20_000));
        assertTrue(System.nanoTime() - t0 < 15_000_000_000L, "at once, not after the longest time");
        assertNotNull(m.saveProblem());
        assertFalse(saver.upToDate());
        saver.stop(10);
        assertFalse(saver.saved(20_000), "after the end nothing is saved, and nobody waits for it");
        broken.close();
    }

    @Test
    void anAlertIsSavedAtOnce() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 3600, failures::add).start(); // a change waits for an hour
        m.updateOccupancy("HALL", 1, Source.STAFF);
        Thread.sleep(300);
        assertNull(m.lastSaved());
        m.systemAlert("the fire panel was reset");
        waitFor(() -> m.lastSaved() != null, "a save after the alert");
        saver.now();
        waitFor(saver::upToDate, "a save on demand");
    }

    // the first save of a day made the day's backup, which takes seconds after months of use, and an SOS waited for it
    @Test
    void theDaysBackupHoldsUpNobody() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 0, failures::add).start();
        synchronized (db.backups) { // a backup that takes long
            assertTrue(saver.saved(30_000));
            m.updateOccupancy("HALL", 12, Source.STAFF);
            assertTrue(saver.saved(5_000), "saves go on meanwhile");
        }
        Path day = dir.resolve("backups/stored").resolve(java.time.LocalDate.now().toString());
        waitFor(() -> Files.exists(day.resolve(Restore.KEY_CHECK_FILE)), "the backup is made all the same");
    }

    // it was made on a thread of its own, and could open the database again after it was closed: a server that had stepped
    // down could not move the folder any more
    @Test
    void aBackupThatHasJustBegunDoesNotOpenAClosedDatabaseAgain() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 0, failures::add).start();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        Thread slow = new Thread(() -> {
            synchronized (db.backups) { // the backup has begun, and does not get on
                held.countDown();
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        slow.start();
        held.await();
        assertTrue(saver.saved(30_000));
        saver.stop(10);
        db.close();
        slow.join();
        Thread.sleep(300);
        assertFalse(Files.exists(db.folder().toPath().resolve("db.lck")), "closed, and it stays closed");
    }

    @Test
    void inADrillNobodyWaits() {
        saver = new Autosave(m, () -> null, 3600, 1, failures::add).start();
        assertTrue(saver.saved(0));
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
