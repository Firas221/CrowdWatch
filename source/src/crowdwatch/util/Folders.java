package crowdwatch.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/** Whole folders: copied, moved and deleted. */
public final class Folders {
    private Folders() {}

    /** Copies a folder with everything in it, or a single file; what is there already is replaced. */
    public static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> all = Files.walk(from)) {
            for (Path p : (Iterable<Path>) all::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Deletes a folder with everything in it; what cannot be deleted stays. */
    public static void delete(Path folder) {
        if (folder == null || !Files.exists(folder)) return;
        try (Stream<Path> all = Files.walk(folder)) {
            Path[] paths = all.toArray(Path[]::new);
            for (int k = paths.length - 1; k >= 0; k--)
                try {
                    Files.deleteIfExists(paths[k]);
                } catch (IOException stays) { // open in another program, for example
                }
        } catch (IOException e) { // it cannot be read
        }
    }

    /**
     * Moves a folder or a file to a place where nothing is. If it cannot be renamed, because that is another disk or a virus
     * scanner is looking into it, it is copied; what is left of the old one then does not matter.
     */
    public static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to);
        } catch (IOException e) {
            if (Files.exists(to)) throw e;
            copy(from, to);
            delete(from);
        }
    }
}
