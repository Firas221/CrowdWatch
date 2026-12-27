package crowdwatch.db;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.util.Folders;
import crowdwatch.util.Log;
import crowdwatch.util.SafeFile;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.LocalDate;

/**
 * The daily backups of a venue's database. After the first save of a day Derby copies the whole database, while it
 * stays in use, to backups/&lt;venue&gt;/&lt;date&gt;/ next to the database folder, with the users file and a check of
 * the data key, so {@link Restore} can bring back both. If a second folder is set (another disk, a network share) the
 * backup is then copied there, on its own thread: a share that hangs must not hold up the saves.
 * <p>
 * A backup is written under another name and gets its date only once it is complete, so half a backup is never taken for
 * a whole one. A failure is told to every console ({@link CrowdMonitor#noteBackup}) and tried again after
 * {@link #RETRY_MINUTES} minutes. Only the newest {@link Database#BACKUP_DAYS} days are kept.
 */
final class Backups {
    /** Minutes until a backup or copy that failed is tried again. */
    static final int RETRY_MINUTES = Math.max(1, Integer.getInteger("crowdwatch.backupRetryMinutes", 60));
    // the name of a finished backup: its day
    private static final String DAY = "\\d{4}-\\d{2}-\\d{2}";

    /** Something done once a day: when it was last done, and when it last failed. */
    private static final class Daily {
        volatile LocalDate done;
        // System.nanoTime() of the last failure, null if the last try worked
        volatile Long failed;

        boolean due(LocalDate today) {
            return !today.equals(done)
                    && (failed == null || System.nanoTime() - failed >= RETRY_MINUTES * 60_000_000_000L);
        }
    }

    private final Database db;
    private final File root;
    private final Daily backup = new Daily(), copy = new Daily();
    private volatile Thread copying;
    // where the newest backup was copied to, or why it was not; null if no second folder is set
    private volatile String lastCopy;

    Backups(Database db) {
        this.db = db;
        this.root = new File(db.folder().getParentFile(), "backups" + File.separator + db.folderName());
    }

    String lastCopy() {
        return lastCopy;
    }

    /** Like {@link #afterSave}, but nobody waits for it: a backup that is due is made on a thread of its own. */
    void later(CrowdMonitor m) {
        LocalDate today = LocalDate.now();
        Thread t = making;
        boolean copies = Database.backupCopyFolder() != null;
        if (closing || t != null && t.isAlive() || !backup.due(today) && !(copies && copy.due(today))) return;
        t = new Thread(
                () -> {
                    if (!closing) afterSave(m);
                },
                "backup");
        t.setDaemon(true);
        making = t;
        t.start();
    }

    // makes the day's backup while the saves go on
    private volatile Thread making;
    // true while the database is being closed
    private volatile boolean closing;

    /**
     * Closes the database when no backup is being made any more, and lets none begin meanwhile: it would open the database
     * again. A server that has stepped down could then not move the folder, on Windows, when it has to take over once more.
     */
    void whileNoneIsMade(Runnable close) {
        closing = true;
        try {
            Thread t = making;
            if (t != null && t != Thread.currentThread()) t.join(java.util.concurrent.TimeUnit.MINUTES.toMillis(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            close.run();
            closing = false;
        }
    }

    /** After a save: makes today's backup unless it is there, and copies it to the second folder. Never stops the save. */
    synchronized void afterSave(CrowdMonitor m) {
        LocalDate today = LocalDate.now();
        File day = new File(root, today.toString());
        if (backup.due(today)) {
            try {
                if (!complete(day)) make(day);
                prune(root);
                backup.done = today;
                backup.failed = null;
                m.noteBackup(day.getPath(), null);
            } catch (SQLException | IOException | RuntimeException e) {
                backup.failed = System.nanoTime();
                Log.error("the daily backup failed", e);
                m.noteBackup(null, Database.explain(e));
            }
        }
        if (today.equals(backup.done)) copyOn(m, today, day);
    }

    // the key check is written after the database, so a backup that has one is whole
    private boolean complete(File day) {
        return new File(day, db.folderName()).isDirectory() && new File(day, Restore.KEY_CHECK_FILE).isFile();
    }

    private void make(File day) throws SQLException, IOException {
        File part = new File(root, day.getName() + ".part");
        Folders.delete(part.toPath());
        Files.createDirectories(part.toPath());
        db.copyTo(part);
        Path users = db.accountsFile();
        if (Files.exists(users)) {
            Path to = part.toPath().resolve(users.getFileName());
            Files.copy(users, to, StandardCopyOption.REPLACE_EXISTING);
            SafeFile.ownerOnly(to);
        }
        Files.writeString(new File(part, Restore.KEY_CHECK_FILE).toPath(), db.keyCheck());
        Folders.delete(day.toPath()); // half a backup an earlier version left
        Files.move(part.toPath(), day.toPath());
    }

    private void copyOn(CrowdMonitor m, LocalDate today, File day) {
        File second = Database.backupCopyFolder();
        if (second == null || !copy.due(today) || (copying != null && copying.isAlive())) return;
        File to = new File(second, db.folderName() + File.separator + today);
        Thread t = new Thread(
                () -> {
                    try {
                        File part = new File(to.getPath() + ".part");
                        Folders.delete(part.toPath());
                        Files.createDirectories(part.toPath());
                        Folders.copy(day.toPath(), part.toPath());
                        Folders.delete(to.toPath());
                        Files.move(part.toPath(), to.toPath());
                        prune(to.getParentFile());
                        lastCopy = to.getPath();
                        copy.done = today;
                        copy.failed = null;
                        m.noteBackupCopy(null);
                    } catch (IOException | RuntimeException e) {
                        copy.failed = System.nanoTime();
                        lastCopy = "FAILED: " + e.getMessage();
                        Log.error("the backup was not copied to " + second, e);
                        m.noteBackupCopy(String.valueOf(e.getMessage()));
                    }
                },
                "backup-copy");
        t.setDaemon(true);
        copying = t;
        t.start();
    }

    /** Waits until a copy to the second folder that is running is done. @return false if it still runs */
    boolean awaitCopy(long millis) {
        Thread t = copying;
        if (t == null) return true;
        try {
            t.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !t.isAlive();
    }

    /** @return true if a folder is a finished backup, by its name */
    static boolean isDay(File f) {
        return f.isDirectory() && f.getName().matches(DAY);
    }

    // keeps the newest BACKUP_DAYS days in a backup folder
    private static void prune(File parent) {
        File[] old = parent.listFiles(Backups::isDay);
        if (old == null || old.length <= Database.BACKUP_DAYS) return;
        java.util.Arrays.sort(old);
        for (int k = 0; k < old.length - Database.BACKUP_DAYS; k++) Folders.delete(old[k].toPath());
    }

    /** @return the finished backups in a folder, by day */
    static File[] days(File parent) {
        File[] all = parent.listFiles(Backups::isDay);
        return all == null ? new File[0] : all;
    }
}
