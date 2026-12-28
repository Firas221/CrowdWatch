package crowdwatch.net;

import crowdwatch.util.Log;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The accounts file and its last good copy ({@code accounts.txt} and {@code accounts.txt.copy}).
 * <p>
 * A server without users asks nobody to sign in. An accounts file that is empty, cut off or gone must therefore never
 * look like "no users yet": each file ends with a checksum of its content, and if it does not fit, the copy is used, or
 * the program does not start.
 */
final class AccountsFile {
    private static final String END = "end|";
    // the first words tell that a checksum must follow, so a file that lost its end is not taken for an older one
    private static final String SEALED = "# CrowdWatch accounts with a checksum";
    private static final String HEAD = SEALED + " in the last line (passwords as hashes only). Do not edit by hand.\n";

    private final Path file, copy;
    // what was wrong with the file when it was read, for the consoles, or null
    private volatile String problem;
    // the file as this program last read or wrote it: {modified, size}, to notice when another program changes it
    private volatile String seen;

    AccountsFile(Path file) {
        this.file = file;
        this.copy = file.resolveSibling(file.getFileName() + ".copy");
    }

    /**
     * Takes the content in, all of it or, if a line makes no sense, nothing (IllegalArgumentException). A file of an
     * earlier version is not sealed with a checksum: then nothing tells whether it was cut off.
     */
    interface Reader {
        void read(String[] lines, boolean sealed);
    }

    /**
     * Reads the file, or its copy if the file is damaged or gone.
     *
     * @return false if there are no accounts yet
     * @throws IOException if there were accounts and neither can be used
     */
    boolean read(Reader into) throws IOException {
        seen = stamp();
        if (!Files.exists(file) && !Files.exists(copy)) return false;
        String why = tryRead(file, into);
        if (why == null) return true;
        String whyCopy = tryRead(copy, into);
        if (whyCopy != null)
            throw new IOException("the accounts file " + file.toAbsolutePath() + " " + why + " and its copy " + whyCopy
                    + ". Nobody could sign in, and without users anyone could: CrowdWatch does not start. Put back "
                    + file.getFileName() + " from a backup. To begin without users delete both files");
        problem = "The accounts file " + why + ". Its last good copy is used: check the users and their roles";
        Log.warn(problem + " (" + file.toAbsolutePath() + ")");
        if (Files.exists(file))
            Files.move(file, file.resolveSibling(file.getFileName() + ".damaged"), StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    /** @return what is wrong with the file, or null if its content was taken in */
    private static String tryRead(Path f, Reader into) {
        try {
            if (!Files.exists(f)) return "is missing";
            String text = Files.readString(f, StandardCharsets.UTF_8);
            int end = text.lastIndexOf(END);
            boolean sealed = end >= 0 && (end == 0 || text.charAt(end - 1) == '\n');
            // files of versions before 2.5 have no checksum
            if (!sealed && text.startsWith(SEALED)) return "is damaged (its end is missing)";
            if (sealed && !text.substring(end + END.length()).trim().equals(checksum(text.substring(0, end))))
                return "is damaged (its content does not match its checksum)";
            into.read(text.split("\\r?\\n"), sealed);
            return null;
        } catch (IllegalArgumentException e) {
            return "is damaged (" + e.getMessage() + ")";
        } catch (IOException e) {
            return "cannot be read (" + e + ")";
        }
    }

    /** Writes the file and then its copy, each replaced in one step. */
    void write(String lines) throws IOException {
        String body = HEAD + lines, text = body + END + checksum(body) + "\n";
        SafeFile.write(file, text);
        seen = stamp();
        SafeFile.write(copy, text);
    }

    /** @return true if there is no room any more on the disk with the file */
    boolean noRoom() {
        return SafeFile.noRoom(file);
    }

    /** @return true if another program (--user on the command line) wrote the file since this one last read or wrote it */
    boolean changedOutside() {
        return Files.exists(file) && !stamp().equals(seen);
    }

    /** Reads what the other program wrote. @return false if it cannot be used: then this program's own state stays */
    boolean readAgain(Reader into) {
        String now = stamp(), why = tryRead(file, into);
        seen = now;
        if (why != null) Log.warn("the accounts file was changed by another program and " + why + ": the change is ignored");
        return why == null;
    }

    private String stamp() {
        try {
            return Files.getLastModifiedTime(file).toMillis() + " " + Files.size(file);
        } catch (IOException e) {
            return "none";
        }
    }

    /** @return what was wrong when the file was read, or null */
    String problem() {
        return problem;
    }

    private static String checksum(String s) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
