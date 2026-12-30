package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.ds.LinkedList;
import crowdwatch.gui.App;
import crowdwatch.net.Accounts.Entry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An audit entry is never left out because the disk was full or the database could not be reached for a while: a missing
 * entry looks for ever as if somebody had taken it away.
 */
class AuditTrailTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 16, 10, 0);
    @TempDir Path dir;
    private final List<String> told = Collections.synchronizedList(new ArrayList<>());

    /** Keeps entries, or refuses them as a full disk does. */
    private static final class Disk implements Accounts.Sink {
        final List<Entry> kept = Collections.synchronizedList(new ArrayList<>());
        volatile boolean full, interrupts;
        volatile int tries;

        @Override
        public void write(Entry e) {
            tries++;
            if (interrupts) Thread.currentThread().interrupt();
            if (full) throw new IllegalStateException(new java.io.IOException("No space left on device"));
            kept.add(e);
        }

        String numbers() {
            StringBuilder sb = new StringBuilder();
            synchronized (kept) {
                for (Entry e : kept) sb.append(e.seq).append(' ');
            }
            return sb.toString().trim();
        }
    }

    private static void record(AuditTrail t, int n) {
        for (int k = 0; k < n; k++) t.record(AT, "olga", "OPERATOR", "resolve", "I1001", true);
    }

    @Test
    void entriesWaitForADiskThatIsFullAndAreWrittenInTheirOrder() throws Exception {
        AuditTrail t = new AuditTrail(50, told::add);
        Disk good = new Disk(), bad = new Disk();
        t.addSink(bad, new LinkedList<>());
        t.addSink(good, new LinkedList<>());
        record(t, 2);
        bad.full = true;
        record(t, 3);
        assertEquals("0 1 2 3 4", good.numbers(), "the other copy goes on");
        assertEquals("0 1", bad.numbers());
        assertEquals(1, told.size());
        assertTrue(told.get(0).startsWith("The audit log cannot be written (No space left on device). What is done is kept"), told.get(0));
        Thread.sleep(200);
        assertEquals(1, told.size(), "said once, however often it is tried");
        bad.full = false;
        for (int k = 0; k < 100 && told.size() < 2; k++) Thread.sleep(20); // by itself: nobody does anything meanwhile
        assertEquals("0 1 2 3 4", bad.numbers());
        assertEquals("The audit log is complete again: 3 entries were added late", told.get(1));
        record(t, 1);
        assertEquals("0 1 2 3 4 5", bad.numbers());
    }

    // Derby interrupts whoever is in it when it closes itself after an error such as a full disk. The thread that tries again
    // ended with that: nothing more was written until the server was started again. And whoever answers a phone lost its connection
    @Test
    void aDatabaseThatInterruptsWhoeverIsInItStopsNobody() throws Exception {
        AuditTrail t = new AuditTrail(50, told::add);
        Disk db = new Disk();
        t.addSink(db, new LinkedList<>());
        t.addSink(Accounts.dailyFile(dir), new LinkedList<>());
        db.full = db.interrupts = true;
        record(t, 2);
        assertFalse(Thread.interrupted(), "whoever did something goes on as always");
        assertEquals(2, Files.readAllLines(dir.resolve("audit-2026-12-16.log")).size(), "the daily file has it at once");
        for (int k = 0; k < 100 && db.tries < 4; k++) Thread.sleep(20);
        db.full = false;
        for (int k = 0; k < 100 && told.size() < 2; k++) Thread.sleep(20);
        assertEquals("0 1", db.numbers());
        assertEquals("The audit log is complete again: 2 entries were added late", told.get(1));
    }

    @Test
    void whoWorksIsNotHeldUpByADiskThatFails() {
        AuditTrail t = new AuditTrail(60_000, told::add);
        Disk bad = new Disk();
        bad.full = true;
        t.addSink(bad, new LinkedList<>());
        record(t, 500);
        assertEquals(1, bad.tries, "tried again now and then, not with every request");
        bad.full = false;
        assertTrue(t.writeWaiting(), "and once more before the program stops");
        assertEquals(500, bad.kept.size());
    }

    @Test
    void aGapIsNamedIfItLastsTooLong() {
        AuditTrail t = new AuditTrail(60_000, told::add);
        Disk bad = new Disk();
        bad.full = true;
        t.addSink(bad, new LinkedList<>());
        record(t, Accounts.AUDIT_WAITING + 7);
        bad.full = false;
        t.writeWaiting();
        assertEquals(Accounts.AUDIT_WAITING, bad.kept.size());
        assertEquals("The audit log can be written again, but it has a gap: 7 entries could not be kept", told.get(1));
    }

    // the database could not be written until the program stopped, or was put back from last night's backup
    @Test
    void theDatabaseGetsWhatOnlyTheDailyFilesHoldAtTheNextStart() throws Exception {
        String code = "gap" + UUID.randomUUID().toString().substring(0, 8);
        Database db = new Database(dir.resolve(code).toString());
        try {
            Accounts first = App.openAccounts(db, code);
            for (int k = 0; k < 3; k++) first.record(AT, "olga", "OPERATOR", "resolve", "in both " + k, true);
            Accounts filesOnly = new Accounts(null);
            filesOnly.continueChain(db.audit().key(), 2, db.audit().head()[1]);
            filesOnly.addSink(Accounts.dailyFile(App.auditFolder(code)));
            for (int k = 0; k < 4; k++) filesOnly.record(AT.plusDays(k / 2), "olga", "OPERATOR", "resolve", "file only " + k, true);

            Accounts next = App.openAccounts(db, code);
            next.record(AT.plusDays(3), "olga", "OPERATOR", "resolve", "after the start", true);
            assertEquals(8, db.audit().chain().size());
            assertEquals("Audit log intact: 16 linked entries checked.", next.checkAudit().toString());
            assertEquals("file only 3", db.audit().chain().get(6).summary);
        } finally {
            db.close();
        }
    }

    @Test
    void whatSomebodyWroteIntoAFileIsNotTakenIntoTheDatabase() throws Exception {
        byte[] key = "the venue's key".getBytes();
        Accounts a = new Accounts(null);
        a.continueChain(key, -1, null);
        a.addSink(Accounts.dailyFile(dir));
        for (int k = 0; k < 5; k++) a.record(AT, "olga", "OPERATOR", "resolve", "entry " + k, true);
        Path f = dir.resolve("audit-2026-12-16.log");
        assertEquals(5, AuditChain.after(dir, key, -1, null, 100).size());
        assertEquals(0, AuditChain.after(dir, key, -1, null, 4).size(), "more than can be kept in memory");
        assertEquals(2, AuditChain.after(dir, key, 2, AuditChain.readFiles(dir).get(2).hash, 100).size());
        Files.writeString(f, Files.readString(f).replace("entry 3", "entry X"));
        assertEquals(3, AuditChain.after(dir, key, -1, null, 100).size(), "nothing after the one that was changed");
        assertEquals(0, AuditChain.after(dir, "another".getBytes(), -1, null, 100).size());
    }

    // half a letter at the end, as a power cut leaves it, kept the server from starting
    @Test
    void aDamagedLineDoesNotKeepTheServerFromStarting() throws Exception {
        String code = "cut" + UUID.randomUUID().toString().substring(0, 8);
        Accounts first = App.openAccounts(null, code);
        first.record(AT, "olga", "OPERATOR", "resolve", "whole", true);
        Path f = App.auditFolder(code).resolve("audit-2026-12-16.log");
        Files.write(f, new byte[] {'#', '1', '\t', (byte) 0xD8}, StandardOpenOption.APPEND);
        Accounts next = App.openAccounts(null, code);
        next.record(AT, "olga", "OPERATOR", "resolve", "after it", true);
        assertEquals(1, next.chainHead());
        assertEquals("Audit log intact: 2 linked entries checked.", next.checkAudit().toString());
    }
}
