package crowdwatch.db;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.LocalDateTime;
import crowdwatch.core.Clock;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.Folders;

/**
 * Brings a venue back from one of its daily backups: the database and the users file.
 * <p>
 * The server must be stopped first. The current database and users file are moved aside to
 * restore/before-restore-&lt;time&gt;/ in the data folder, never deleted, and are put back if the
 * backup cannot be loaded or was made with another data key.
 */
public final class Restore {
    static final String KEY_CHECK_FILE = "key-check.txt";

    private Restore() {}

    /**
     * @param data the data folder (crowdwatch-data)
     * @param code the venue code
     * @return the dates with a backup, oldest first, from this computer and the second backup folder
     */
    public static LinkedList<String> dates(File data, String code) {
        AVLTree<String, File> found = found(data, code);
        LinkedList<String> out = new LinkedList<>();
        for (String d : found.keysInOrder()) out.addLast(d);
        return out;
    }

    // date -> backup folder holding the database folder; this computer's copy wins over the second folder
    private static AVLTree<String, File> found(File data, String code) {
        String name = Database.safeName(code);
        AVLTree<String, File> found = new AVLTree<>();
        File second = Database.backupCopyFolder();
        for (File base : new File[] {
            second == null ? null : new File(second, name), new File(data, "backups" + File.separator + name)
        }) {
            if (base != null)
                for (File d : Backups.days(base)) if (new File(d, name).isDirectory()) found.insert(d.getName(), d);
        }
        return found;
    }

    /**
     * Restores the backup of one day.
     *
     * @return what was restored, for the console
     * @throws IllegalArgumentException if there is no backup of that day
     * @throws IllegalStateException    if the venue is in use, the data key differs or the backup cannot be loaded
     */
    public static String run(File data, String code, String date) throws IOException {
        String name = Database.safeName(code);
        File day = found(data, code).search(date);
        if (day == null)
            throw new IllegalArgumentException("no backup of " + name + " from " + date + "; backups: "
                    + String.join(", ", dates(data, code).toArray(new String[0])));
        Path db = data.toPath().resolve(name), users = data.toPath().resolve("accounts.txt");
        Database target = new Database(db.toString());
        if (Files.exists(db)) notInUse(db, target);
        Path check = day.toPath().resolve(KEY_CHECK_FILE);
        boolean keyChecked = Files.exists(check);
        if (keyChecked
                && !target.keyMatches(
                        Files.readString(check, StandardCharsets.UTF_8).trim()))
            throw new IllegalStateException(
                    "this computer's data key is not the one the backup was made with: put that data.key in " + data
                            + " or set " + FieldCipher.KEY_VARIABLE);
        Path aside = data.toPath()
                .resolve("restore")
                .resolve("before-restore-"
                        + LocalDateTime.now().withNano(0).toString().replace(':', '-'));
        try {
            moveAside(db, users, aside, name);
        } catch (IOException e) { // everything stays as it was
            if (!Files.exists(db) && Files.exists(aside.resolve(name))) Files.move(aside.resolve(name), db);
            throw new IllegalStateException(
                    "the files of " + name + " cannot be moved (" + e + "): stop every program that uses them. Nothing was changed", e);
        }
        Path backupUsers = day.toPath().resolve("accounts.txt");
        CrowdMonitor m = new CrowdMonitor(Clock.SYSTEM);
        try {
            Folders.copy(day.toPath().resolve(name), db);
            if (Files.exists(backupUsers)) {
                Files.copy(backupUsers, users);
                crowdwatch.util.SafeFile.ownerOnly(users);
            }
            Database restored = new Database(db.toString());
            try {
                if (!restored.load(m)) throw new IllegalStateException("the backup holds no saved venue");
            } finally {
                restored.close();
            }
        } catch (SQLException | IOException | RuntimeException e) {
            putBack(db, users, aside, name);
            throw new IllegalStateException(
                    "the backup of " + date + " could not be restored, nothing was changed: "
                            + (e instanceof SQLException ? Database.explain(e) : e.getMessage()),
                    e);
        }
        return "Restored " + m.venueName() + " from the backup of " + date + ": "
                + m.incidentTree().size() + " incident(s) in progress, "
                + (Files.exists(backupUsers)
                        ? "users file restored"
                        : "no users file in this backup (made by an older version)")
                + (keyChecked ? "" : ", data key not checked (older backup)")
                + (Files.exists(aside) ? ". The data from before the restore is in " + aside : ".");
    }

    // refuses to restore while a server has the venue's database open, but not because it is damaged: then it is needed
    private static void notInUse(Path db, Database target) {
        String used = "stop the server first: it has the database of this venue open";
        if (locked(db)) throw new IllegalStateException(used);
        try {
            target.check();
        } catch (SQLException | RuntimeException e) {
            if (Database.inUse(e)) throw new IllegalStateException(used);
        } finally {
            target.close();
        }
    }

    /**
     * How Derby itself marks a database as open, whatever is wrong with its other files. Where an open file can be deleted
     * (Linux, macOS) it keeps a lock on dbex.lck. On Windows there is no such file: it keeps db.lck open, and that cannot be
     * deleted then; one that can is left over from a crash.
     */
    private static boolean locked(Path db) {
        Path lock = db.resolve("dbex.lck"), open = db.resolve("db.lck");
        if (!Files.exists(lock)) {
            try {
                Files.deleteIfExists(open);
                return false;
            } catch (IOException held) {
                return true;
            }
        }
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE);
                FileLock mine = ch.tryLock()) {
            return mine == null;
        } catch (OverlappingFileLockException here) {
            return true; // open in this program
        } catch (IOException e) {
            return false; // the check below decides
        }
    }

    // keeps the current database and users file in the aside folder, so a failed restore can put them back
    private static void moveAside(Path db, Path users, Path aside, String name) throws IOException {
        if (Files.exists(db)) {
            Files.createDirectories(aside);
            Files.move(db, aside.resolve(name));
        }
        if (Files.exists(users)) {
            Files.createDirectories(aside);
            Files.move(users, aside.resolve("accounts.txt"));
        }
    }

    private static void putBack(Path db, Path users, Path aside, String name) {
        try {
            if (Files.exists(db)) Folders.delete(db);
            Files.deleteIfExists(users);
            if (Files.exists(aside.resolve(name))) Files.move(aside.resolve(name), db);
            if (Files.exists(aside.resolve("accounts.txt"))) Files.move(aside.resolve("accounts.txt"), users);
            Files.deleteIfExists(aside);
        } catch (IOException ignored) {
        }
    }
}
