package crowdwatch.util;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.function.UnaryOperator;

/**
 * The server's console output also goes to a daily log file, crowdwatch-data/logs/&lt;venue&gt;-&lt;date&gt;.log;
 * a new file starts at midnight and files older than {@link #KEEP_DAYS} days are deleted, so the
 * logs never fill the disk.
 * <p>
 * The files are kept, so nothing about a person belongs in them: what a radio operator must read out is printed with
 * {@link #console()} for the screen, and without the details with {@link #files()} for the file.
 */
public final class LogFiles extends OutputStream {
    /** Days of log files kept. */
    public static final int KEEP_DAYS = 30;

    private final Path folder;
    private final String prefix;
    // where the output went before, or null for a stream that only writes the file
    private final OutputStream console;
    private LocalDate day;
    private OutputStream file;

    // the streams of the last tee: standard output, standard error, the file alone; and the console behind them
    private static LogFiles[] open = {};
    private static PrintStream screen, files;

    private LogFiles(Path folder, String prefix, OutputStream console) {
        this.folder = folder;
        this.prefix = prefix;
        this.console = console;
    }

    /** Sends System.out (and System.err) to the console and to the daily files. */
    public static synchronized void tee(Path folder, String prefix) {
        screen = System.out;
        open = new LogFiles[] {
            new LogFiles(folder, prefix, System.out),
            new LogFiles(folder, prefix, System.err),
            new LogFiles(folder, prefix, null)
        };
        files = print(open[2]);
        System.setOut(print(open[0]));
        System.setErr(print(open[1]));
    }

    private static PrintStream print(OutputStream o) {
        return new PrintStream(o, true, StandardCharsets.UTF_8);
    }

    /** @return the screen alone, without the log files (standard output if there are none) */
    public static synchronized PrintStream console() {
        return screen == null ? System.out : screen;
    }

    /** @return the log files alone, without the screen; null if there are none */
    public static synchronized PrintStream files() {
        return files;
    }

    /**
     * Changes lines of the log files in a folder, also of today's, which is closed meanwhile.
     *
     * @return how many lines were changed
     */
    public static synchronized int rewrite(Path folder, UnaryOperator<String> change) throws IOException {
        return rewrite(folder, change, 0);
    }

    // holds every open stream while the files are changed, so no line is written to a file that is being replaced
    private static int rewrite(Path folder, UnaryOperator<String> change, int k) throws IOException {
        if (k == open.length) return SafeFile.rewrite(folder, "*.log", change);
        synchronized (open[k]) {
            if (open[k].file != null) open[k].file.close();
            open[k].file = null;
            open[k].day = null;
            return rewrite(folder, change, k + 1);
        }
    }

    private synchronized OutputStream current() throws IOException {
        LocalDate today = LocalDate.now();
        if (today.equals(day)) return file;
        if (file != null) file.close();
        Path f = folder.resolve(prefix + "-" + today + ".log");
        SafeFile.append(f, ""); // makes it readable by its owner only
        file = Files.newOutputStream(f, StandardOpenOption.APPEND);
        day = today;
        deleteOld(today);
        return file;
    }

    private void deleteOld(LocalDate today) throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder, prefix + "-*.log")) {
            for (Path p : ds) {
                String d = p.getFileName().toString().substring(prefix.length() + 1).replace(".log", "");
                try {
                    if (LocalDate.parse(d).isBefore(today.minusDays(KEEP_DAYS))) Files.deleteIfExists(p);
                } catch (DateTimeParseException notOurs) {
                    // another venue whose name starts the same
                }
            }
        }
    }

    @Override
    public synchronized void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
        if (console != null) console.write(b, off, len);
        try {
            current().write(b, off, len);
        } catch (IOException fileOnly) {
            // the console has it; saying so would only fail again
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        if (console != null) console.flush();
        if (file != null) file.flush();
    }
}
