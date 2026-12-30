package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Folders with everything in them: a backup, a standby's copy, a database that moves into its place. */
class FoldersTest {
    @TempDir Path dir;

    private Path tree(Path at) throws IOException {
        Files.createDirectories(at.resolve("seg0/empty"));
        Files.writeString(at.resolve("seg0/c10.dat"), "rows");
        Files.writeString(at.resolve("service.properties"), "x=1");
        return at;
    }

    private static void assertTree(Path at) throws IOException {
        assertEquals("rows", Files.readString(at.resolve("seg0/c10.dat")));
        assertEquals("x=1", Files.readString(at.resolve("service.properties")));
        assertTrue(Files.isDirectory(at.resolve("seg0/empty")));
    }

    @Test
    void aFolderIsCopiedMovedAndDeletedWithAllThatIsInIt() throws IOException {
        Path a = tree(dir.resolve("a")), b = dir.resolve("b"), c = dir.resolve("c");
        Folders.copy(a, b);
        assertTree(a);
        assertTree(b);
        Files.writeString(b.resolve("service.properties"), "older");
        Folders.copy(a, b); // what is there is replaced
        assertTree(b);
        Folders.move(b, c);
        assertTree(c);
        assertFalse(Files.exists(b));
        Folders.delete(c);
        assertFalse(Files.exists(c));
        Folders.delete(c); // nothing there: nothing to do
        Folders.delete(null);
        Path file = Files.writeString(dir.resolve("one"), "file");
        Folders.move(file, dir.resolve("two"));
        assertEquals("file", Files.readString(dir.resolve("two")));
    }

    @Test
    void nothingIsMovedIntoSomethingThatIsThere() throws IOException {
        Path a = tree(dir.resolve("a")), b = tree(dir.resolve("b"));
        Files.writeString(b.resolve("service.properties"), "mine");
        assertThrows(IOException.class, () -> Folders.move(a, b));
        assertEquals("mine", Files.readString(b.resolve("service.properties")));
        assertTree(a);
    }

    @Test
    void aFolderIsMovedToAnotherDiskAsWell() throws IOException {
        Path memory = Path.of("/dev/shm");
        Assumptions.assumeTrue(Files.isWritable(memory) && !Files.getFileStore(memory).equals(Files.getFileStore(dir)));
        Path there = memory.resolve("crowdwatch-" + System.nanoTime());
        try {
            Path a = tree(dir.resolve("a"));
            Folders.move(a, there);
            assertTree(there);
            assertFalse(Files.exists(a));
        } finally {
            Folders.delete(there);
        }
    }
}
