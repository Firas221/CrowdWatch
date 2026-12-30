package crowdwatch.util;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.UnaryOperator;

/**
 * Small files that must never be half written or read by others: accounts, keys, leases, audit logs.
 * <p>
 * A file is replaced by writing a new one next to it, forcing it to the disk and then giving it the old one's name, so a
 * crash or a power cut leaves the old file or the new one, never a part. Files are made readable by their owner only
 * from the first moment, not made and then closed to others.
 */
public final class SafeFile {
    /** @return true if there is no room any more on the disk where this file or folder is, or will be */
    public static boolean noRoom(Path at) {
        File f = at.toAbsolutePath().toFile();
        while (f != null && !f.isDirectory()) f = f.getParentFile();
        return f != null && f.getTotalSpace() > 0 && f.getUsableSpace() < 1L << 20;
    }

    private SafeFile() {}

    /** Replaces a file's content. */
    public static void write(Path file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8), true);
    }

    /** Replaces a file's content. */
    public static void write(Path file, byte[] content) throws IOException {
        write(file, content, true);
    }

    /** Makes a file that must not be there yet, such as a key: an existing one is never overwritten. */
    public static void writeNew(Path file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8), false);
    }

    private static void write(Path file, byte[] content, boolean replace) throws IOException {
        Path to = file.toAbsolutePath();
        privateFolder(to.getParent());
        Path tmp = to.resolveSibling(to.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        create(tmp);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.wrap(content);
            while (b.hasRemaining()) ch.write(b);
            ch.force(true);
        }
        if (!replace) Files.move(tmp, to);
        else
            try {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
            }
        // the new name is only sure to survive a power cut once the folder is on the disk (not possible on Windows)
        try (FileChannel folder = FileChannel.open(to.getParent(), StandardOpenOption.READ)) {
            folder.force(true);
        } catch (IOException ignored) {
        }
    }

    /**
     * Adds a line to the end of a file, making it first if it is new. It is written whole or not at all: what a full disk
     * took of it is cut off again. If the file ends in the middle of a line, as after a power cut, this one begins anew.
     */
    public static void append(Path file, String text) throws IOException {
        if (!Files.exists(file)) {
            privateFolder(file.toAbsolutePath().getParent());
            try {
                create(file);
            } catch (FileAlreadyExistsException e) {
                // another thread was quicker
            }
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long end = ch.size();
            ByteBuffer last = ByteBuffer.allocate(1);
            boolean cut = end > 0 && !text.isEmpty() && ch.read(last, end - 1) == 1 && last.get(0) != '\n';
            ByteBuffer b = ByteBuffer.wrap(((cut ? "\n" : "") + text).getBytes(StandardCharsets.UTF_8));
            try {
                for (long at = end; b.hasRemaining(); ) at += ch.write(b, at);
            } catch (IOException e) {
                try {
                    ch.truncate(end);
                } catch (IOException more) {
                    e.addSuppressed(more);
                }
                throw e;
            }
        }
    }

    // an empty file only its owner can read and write, where the file system can say so
    private static void create(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(file);
            ownerOnly(file);
        }
    }

    /** Makes a folder, and those above it that are missing, that only its owner can open; an existing one stays as it is. */
    public static void privateFolder(Path folder) throws IOException {
        if (Files.isDirectory(folder)) return;
        try {
            Files.createDirectories(
                    folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException e) {
            Files.createDirectories(folder);
        }
    }

    /** Makes a file readable and writable by its owner only, where the file system supports it. */
    public static void ownerOnly(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            File f = file.toFile();
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        }
    }

    /**
     * Changes lines in the text files of a folder.
     *
     * @param glob which files, for example "*.log"
     * @return how many lines were changed
     */
    public static int rewrite(Path folder, String glob, UnaryOperator<String> change) throws IOException {
        if (!Files.isDirectory(folder)) return 0;
        int changed = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, glob)) {
            for (Path f : files) {
                // not readString: a file cut off in the middle of a letter, as after a power cut, must be read as well
                String[] lines = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).split("\n", -1);
                int before = changed;
                for (int k = 0; k < lines.length; k++) {
                    String now = change.apply(lines[k]);
                    if (now.equals(lines[k])) continue;
                    lines[k] = now;
                    changed++;
                }
                if (changed > before) write(f, String.join("\n", lines));
            }
        }
        return changed;
    }
}
