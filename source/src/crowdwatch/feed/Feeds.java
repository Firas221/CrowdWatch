package crowdwatch.feed;

import java.nio.file.Path;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import java.util.Locale;

/** Makes and starts the sensor connections named in a venue file's {@code feed:} lines. */
public final class Feeds {
    private Feeds() {}

    /**
     * @param line the text after "feed:", e.g. {@code folder counts 10} (a path with spaces is fine; a number at the end is the
     *             interval in seconds), {@code poll https://host/counts 15 COUNTER_TOKEN}
     *             or {@code tcp 5020 10.0.0.7 10.0.0.8}
     * @return the feed (not started)
     * @throws IllegalArgumentException if the line is not understood
     */
    public static CrowdFeed fromLine(String line) {
        String[] f = line.trim().split("\\s+");
        switch (f[0].toLowerCase(Locale.ROOT)) {
            case "folder": {
                boolean seconds = f.length > 2 && f[f.length - 1].matches("\\d+");
                String path = line.trim().replaceFirst("\\S+\\s+", "");
                return seconds
                        ? new FolderFeed(Path.of(path.replaceFirst("\\s+\\d+$", "")), Integer.parseInt(f[f.length - 1]))
                        : new FolderFeed(Path.of(path), 10);
            }
            case "poll": {
                String token = f.length > 3 ? System.getenv(f[3]) : null;
                return new PollFeed(java.net.URI.create(f[1]), f.length > 2 ? Integer.parseInt(f[2]) : 15, token);
            }
            case "tcp": {
                String[] allowed = new String[Math.max(0, f.length - 2)];
                System.arraycopy(f, 2, allowed, 0, allowed.length);
                return new TcpFeed(Integer.parseInt(f[1]), allowed);
            }
            default:
                throw new IllegalArgumentException("unknown feed " + f[0]);
        }
    }

    /**
     * Starts every feed of a venue.
     *
     * @param report receives one line per feed started or refused (may be null)
     * @return the running feeds, to stop them later
     */
    public static LinkedList<CrowdFeed> start(
            CrowdMonitor m, LinkedList<String> lines, java.util.function.Consumer<String> report) {
        LinkedList<CrowdFeed> out = new LinkedList<>();
        for (String l : lines) {
            try {
                CrowdFeed f = fromLine(l);
                f.start(m);
                out.addLast(f);
                if (report != null) report.accept("Sensor feed started: " + f.name());
            } catch (RuntimeException e) {
                if (report != null) report.accept("Sensor feed not started (" + l + "): " + e.getMessage());
                m.systemAlert("The sensor connection '" + l + "' could not be started (" + e.getMessage()
                        + "): its counts do not come in. Ask the units to count, and look at the feed: line of the venue file");
            }
        }
        return out;
    }

    /**
     * Shuts a feed's timer down and waits up to 5 s for a run already under way to finish, so the
     * feed changes nothing and holds no file open once its stop() returns (Windows cannot delete a
     * folder with an open file in it). Call it outside the feed's own lock, which a run may take.
     * A thread holding the monitor's lock does not wait (as on a venue switch): a run waits for that
     * lock, so waiting for the run would only stall.
     */
    static void shutDown(java.util.concurrent.ExecutorService timer, CrowdMonitor m) {
        if (timer == null) return;
        timer.shutdownNow();
        if (m != null && m.heldByThisThread()) return;
        try {
            timer.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops every feed in the list. */
    public static void stopAll(LinkedList<CrowdFeed> feeds) {
        if (feeds != null) for (CrowdFeed f : feeds) f.stop();
    }
}
