package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What happens when the disk or the files fail: a save that cannot write, a backup copy that cannot be made, a
 * restore from a broken backup, a standby replay that fails halfway. In each case nothing is lost and the
 * reason is clear.
 */
class StorageFailureTest {
    @TempDir
    Path dir;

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
        System.clearProperty(Database.COPY_PROPERTY);
    }

    private CrowdMonitor restarted(Database from) throws Exception {
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(from.load(again));
        return again;
    }

    // a full disk, a share that was gone for a moment: Derby then opens the database only for reading, and kept it so
    // however much room there was again, until the program was started again - without everything since
    @Test
    void savingGoesOnByItselfWhenTheDiskCanBeWrittenAgain() throws Exception {
        db.save(m);
        db.close();
        java.io.File[] logs = dir.resolve("stored/log").toFile().listFiles(f -> f.getName().startsWith("log"));
        for (java.io.File f : logs) assertTrue(f.setWritable(false, false));
        org.junit.jupiter.api.Assumptions.assumeFalse(logs[0].canWrite(), "an administrator can write everything");
        m.reportIncident("MED", "HALL", "While nothing could be saved", "", null);
        assertThrows(SQLException.class, () -> db.save(m));
        assertNotNull(m.saveProblem());
        for (java.io.File f : logs) assertTrue(f.setWritable(true, true));
        db.save(m);
        assertNull(m.saveProblem());
        db.close();
        assertEquals("While nothing could be saved", restarted(db).incidentTree().inOrder().getLast().details);
    }

    @Test
    void aSaveThatCannotWriteKeepsItsRecordsForTheNextSave() throws Exception {
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "a file where the database folder should go");
        Database broken = new Database(blocker.resolve("stored").toString());
        m.messageUnit("M1", "Go to the gate", "Olga", 0);
        try {
            Exception e = assertThrows(Exception.class, () -> broken.save(m));
            assertTrue(e instanceof SQLException || e instanceof IllegalStateException, e.toString());
        } finally {
            broken.close();
        }
        assertNull(m.lastSaved(), "a failed save is not noted as saved");

        db.save(m); // the message was handed back, so this save still writes it
        assertEquals(1, restarted(db).records.allMessages().size());
        assertEquals(time, m.lastSaved());
    }

    @Test
    void theReasonForAnErrorLooksThroughTheCauses() {
        SQLException top = new SQLException("Failed to start database");
        top.setNextException(new SQLException("Another instance of Derby may have already booted the database"));
        RuntimeException wrapped = new RuntimeException("load failed", top);
        assertTrue(Database.explain(wrapped).startsWith("the database is already in use by another CrowdWatch"));
        assertEquals("disk full", Database.explain(new SQLException("disk full")));
        assertEquals("null", Database.explain(new RuntimeException((String) null)));
    }

    @Test
    void aBackupCopyThatCannotBeWrittenIsReportedAndTheSaveStillSucceeds() throws Exception {
        Path notAFolder = dir.resolve("copy-target");
        Files.writeString(notAFolder, "a file, not a folder");
        System.setProperty(Database.COPY_PROPERTY, notAFolder.toString());
        db.save(m);
        assertNotNull(m.lastSaved());
        assertTrue(db.awaitBackupCopy(20_000));
        assertTrue(db.lastBackupCopy().startsWith("FAILED: "), db.lastBackupCopy());
        assertTrue(m.alerts().getFirst().text.startsWith("The backup could not be copied to the second folder: "));
        assertTrue(m.backupProblem().startsWith("backup not copied"), m.backupProblem());
        assertTrue(Files.isDirectory(dir.resolve("backups").resolve("stored")), "the backup on this computer was made");
    }

    @Test
    void aBackupCopyToASecondFolderIsMade() throws Exception {
        Path second = dir.resolve("second");
        System.setProperty(Database.COPY_PROPERTY, second.toString());
        db.save(m);
        assertTrue(db.awaitBackupCopy(20_000));
        assertTrue(db.lastBackupCopy().startsWith(second.toString()), db.lastBackupCopy());
        assertEquals(1, Restore.dates(dir.toFile(), "stored").size());
        assertNull(m.backupProblem());
    }

    @Test
    void aSaveThatFailsIsAnAlertAtOnceAndAgainWhileItLasts() throws Exception {
        db.save(m);
        time = time.plusMinutes(1);
        m.messageUnit("M1", "Changes something", "Olga", 0);
        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "a file where the database folder should go");
        Database broken = new Database(blocker.resolve("stored").toString());
        assertThrows(Exception.class, () -> broken.save(m));
        assertTrue(m.alerts().getFirst().text.startsWith("NOT SAVED: "), m.alerts().getFirst().text);
        assertTrue(m.alerts().getFirst().text.contains("Everything since 10:00"), m.alerts().getFirst().text);
        assertTrue(m.saveProblem().startsWith("Not saved since 10:00"), m.saveProblem());
        int alerts = m.alerts().size();

        time = time.plusMinutes(9);
        assertThrows(Exception.class, () -> broken.save(m));
        assertEquals(alerts, m.alerts().size(), "not at every try");
        time = time.plusMinutes(1);
        assertThrows(Exception.class, () -> broken.save(m));
        assertEquals(alerts + 1, m.alerts().size(), "but again after ten minutes");

        db.save(m);
        assertEquals("Saving works again (it had failed for 10 min)", m.alerts().getFirst().text);
        assertNull(m.saveProblem());
        broken.close();
    }

    @Test
    void savesThatHangAreNoticedByTheirSilence() throws Exception {
        db.save(m);
        time = time.plusMinutes(20);
        m.tick();
        assertNull(m.saveProblem(), "nothing saves by itself here, so silence is no problem");
        m.expectSaves(60);
        db.save(m);
        time = time.plusMinutes(4);
        m.tick();
        assertNull(m.saveProblem());
        time = time.plusMinutes(1);
        m.tick();
        assertTrue(m.alerts().getFirst().text.startsWith("NOT SAVED: no save has finished for 5 min"));
        db.save(m);
        assertNull(m.saveProblem());
        m.expectSaves(0);
    }

    @Test
    void aBackupThatFailsIsAnAlertAndTheSaveStillSucceeds() throws Exception {
        Files.writeString(dir.resolve("backups"), "a file where the backups should go");
        db.save(m);
        assertEquals(time, m.lastSaved());
        assertTrue(m.alerts().getFirst().text.startsWith("Today's backup FAILED: "), m.alerts().getFirst().text);
        assertTrue(m.backupProblem().startsWith("backup failed: "), m.backupProblem());
        assertNull(m.lastBackup());

        Files.delete(dir.resolve("backups"));
        db.save(m);
        assertNull(m.lastBackup(), "it is tried again after an hour, not at every save");
        Database restarted = new Database(dir.resolve("stored").toString()); // knows nothing of the failure
        restarted.save(m);
        assertEquals("The daily backup works again (it had failed for 0 min)", m.alerts().getFirst().text);
        assertNotNull(m.lastBackup());
    }

    @Test
    void halfABackupIsNotTakenForAWholeOne() throws Exception {
        Path day = dir.resolve("backups").resolve("stored").resolve(java.time.LocalDate.now().toString());
        Files.createDirectories(day.resolve("stored"));
        Files.writeString(day.resolve("stored").resolve("service.properties"), "the disk was full here");
        db.save(m);
        assertTrue(Files.exists(day.resolve(Restore.KEY_CHECK_FILE)));
        assertTrue(Files.isDirectory(day.resolve("stored").resolve("seg0")), "made again, complete");
        assertFalse(Files.exists(day.resolveSibling(day.getFileName() + ".part")));
    }

    @Test
    void aBrokenBackupIsNotRestoredAndTheCurrentDataIsPutBack() throws Exception {
        m.messageUnit("M1", "Kept through the failed restore", "Olga", 0);
        db.save(m);
        db.close(); // as after stopping the server
        Path day =
                dir.resolve("backups").resolve("stored").resolve("2026-01-01").resolve("stored");
        Files.createDirectories(day);
        Files.writeString(day.resolve("service.properties"), "not a Derby database");

        IllegalStateException e =
                assertThrows(IllegalStateException.class, () -> Restore.run(dir.toFile(), "stored", "2026-01-01"));
        assertTrue(
                e.getMessage().startsWith("the backup of 2026-01-01 could not be restored, nothing was changed"),
                e.getMessage());
        db = new Database(dir.resolve("stored").toString());
        assertEquals(
                "Kept through the failed restore",
                restarted(db).records.allMessages().get(0).text);
    }

    @Test
    void aRestoreFromADayWithoutABackupListsTheDaysThereAre() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Restore.run(dir.toFile(), "stored", "1999-01-01"));
        assertEquals("no backup of stored from 1999-01-01; backups: ", e.getMessage());
    }

    @Test
    void aReplayedEntryThatFailsHalfwayChangesNothing() throws Exception {
        db.save(m); // makes the tables
        StringBuilder entry = new StringBuilder();
        LinkedList<Object[]> row = new LinkedList<>();
        row.addLast(new Object[] {Timestamp.valueOf(time), "olga", "OPERATOR", "test", "first half", 1, 7L});
        Journal.statement(
                entry,
                "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq) VALUES (?,?,?,?,?,?,?)",
                row);
        Journal.statement(entry, "INSERT INTO no_such_table VALUES (1)", null);
        LinkedList<String> entries = new LinkedList<>();
        entries.addLast(entry.toString());
        assertThrows(SQLException.class, () -> db.replay(entries));
        assertEquals(0, db.audit().read(10).length, "the first statement was rolled back");
    }

    // a standby that takes over runs many entries at once; one that cannot be run must not take others with it
    @Test
    void journalEntriesAreRunUpToTheFirstThatCannotBe() throws Exception {
        LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
        LinkedList<String> entries = new LinkedList<>();
        for (int k = 0; k < 1203; k++) {
            StringBuilder entry = new StringBuilder();
            LinkedList<Object[]> row = new LinkedList<>();
            row.addLast(new Object[] {Timestamp.valueOf(time.plusSeconds(k)), "olga", "OPERATOR", "test", "entry " + k, 1, (long) k});
            Journal.statement(
                    entry,
                    "INSERT INTO audit (happened_at, username, role, action, summary, ok, seq) VALUES (?,?,?,?,?,?,?)",
                    row);
            if (k == 707) Journal.statement(entry, "INSERT INTO no_such_table VALUES (1)", null);
            entries.addLast(entry.toString());
        }
        Database.Unreplayed e = assertThrows(Database.Unreplayed.class, () -> db.replay(entries));
        assertEquals(707, e.before);
        assertTrue(e.getMessage().contains("NO_SUCH_TABLE"), e.getMessage());
        String[] rows = db.audit().read(5000);
        assertEquals(707, rows.length, "all before it, none after it, and none twice");
        assertTrue(rows[0].endsWith("entry 706"), rows[0]);
        assertEquals(0, db.replay(new LinkedList<>()));
    }

    @Test
    void aJournalEntryThatIsNotOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Journal.statements("hello\n"));
    }

    @Test
    void theJournalDropsItsOldestEntriesPastItsLimitAndAStandbyThenNeedsANewCopy() {
        Journal j = new Journal();
        String big = "x".repeat((int) (Journal.LIMIT / 3) + 1);
        j.append(big);
        j.append(big);
        j.append(big);
        assertEquals(3, j.last());
        assertNull(j.from(j.epoch, 1, Long.MAX_VALUE), "entry 1 is gone");
        assertEquals(2, j.from(j.epoch, 2, Long.MAX_VALUE).size(), "entries 2 and 3 are kept");
        assertEquals(1, j.from(j.epoch, 2, 10).size(), "at least one entry, even past maxChars");
        assertNull(j.from("another epoch", 2, 10));
        assertTrue(j.ready("another epoch", 99));
    }
}
