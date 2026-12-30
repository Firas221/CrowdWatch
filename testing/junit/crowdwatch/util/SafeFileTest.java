package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Accounts, keys, leases and audit logs: replaced whole or not at all, and closed to others from the first moment. */
class SafeFileTest {
    @TempDir Path dir;

    private static String rights(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }

    @Test void aFileIsReplacedWhole() throws IOException {
        Path f = dir.resolve("new/folder/accounts.txt");
        SafeFile.write(f, "one\n");
        SafeFile.write(f, "two\n");
        assertEquals("two\n", Files.readString(f));
        Files.writeString(f.resolveSibling("accounts.txt.tmp"), "what a power cut left");
        SafeFile.write(f, new byte[] {'3'});
        assertEquals("3", Files.readString(f));
        try (var all = Files.list(f.getParent())) {
            assertEquals(1, all.count(), "nothing is left over");
        }
    }

    @Test void aKeyThatIsThereIsNeverOverwritten() throws IOException {
        Path f = dir.resolve("data.key");
        SafeFile.writeNew(f, "the key everything is encrypted with");
        assertThrows(FileAlreadyExistsException.class, () -> SafeFile.writeNew(f, "another"));
        assertEquals("the key everything is encrypted with", Files.readString(f));
    }

    @Test void othersOnThisComputerCannotReadIt() throws IOException {
        assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path written = dir.resolve("crowdwatch-data/accounts.txt"), added = dir.resolve("logs/airport.log");
        SafeFile.write(written, "x");
        SafeFile.append(added, "a\n");
        SafeFile.append(added, "b\n");
        assertEquals("a\nb\n", Files.readString(added));
        assertEquals("rw-------", rights(written));
        assertEquals("rw-------", rights(added));
        assertEquals("rwx------", rights(written.getParent()), "the data folder, made on first use");
        assertEquals("rwx------", rights(added.getParent()));

        Path shared = Files.createDirectory(dir.resolve("shared"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwxr-x---"))); // an administrator's decision, for a backup program
        SafeFile.write(shared.resolve("accounts.txt"), "x");
        assertEquals("rwxr-x---", rights(shared));

        Path open = Files.writeString(dir.resolve("open.txt"), "x");
        SafeFile.ownerOnly(open);
        assertEquals("rw-------", rights(open));
    }

    @Test void aLineAfterOneThatWasCutOffBeginsAnew() throws IOException {
        Path log = Files.writeString(dir.resolve("audit.log"), "#1 whole\n#2 cut o"); // as after a power cut
        SafeFile.append(log, "#3 whole\n");
        SafeFile.append(log, "#4 whole\n");
        SafeFile.append(log, "");
        assertEquals("#1 whole\n#2 cut o\n#3 whole\n#4 whole\n", Files.readString(log));
    }

    @Test void onlyTheLinesThatChangeAreRewritten() throws IOException {
        Path a = Files.writeString(dir.resolve("a.log"), "Lina called\nnothing here\nLina again"),
                b = Files.writeString(dir.resolve("b.log"), "nothing here\n"),
                other = Files.writeString(dir.resolve("c.txt"), "Lina called\n");
        FileTime before = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
        Files.setLastModifiedTime(b, before);
        assertEquals(2, SafeFile.rewrite(dir, "*.log", l -> l.replace("Lina", "(erased)")));
        assertEquals("(erased) called\nnothing here\n(erased) again", Files.readString(a));
        assertEquals(before, Files.getLastModifiedTime(b), "a file without the name is not touched");
        assertEquals("Lina called\n", Files.readString(other));

        Files.write(b, new byte[] {'L', 'i', 'n', 'a', '\n', (byte) 0xD8}); // cut off in the middle of a letter
        assertEquals(1, SafeFile.rewrite(dir, "b.log", l -> l.replace("Lina", "(erased)")));
        assertTrue(Files.readString(b).startsWith("(erased)\n"));
        assertEquals(0, SafeFile.rewrite(dir.resolve("no such folder"), "*.log", l -> ""));
    }
}
