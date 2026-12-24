package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.Http;
import crowdwatch.util.Json;
import crowdwatch.util.Timers;
import crowdwatch.util.WallTime;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends urgent alerts that nobody at a console dealt with to a web address (the venue's
 * {@code notify:} line), from where an SMS, WhatsApp or e-mail service passes them to the duty
 * officer's phone. "Dealt with" means an officer checked in, or made any decision (which counts
 * as a check-in), after the alert.
 * <p>
 * An alert that the service did not take is sent again, first every 15 seconds and then more slowly,
 * until it is taken or an officer deals with it. Meanwhile the consoles say that the officer's phone
 * was not reached. Which alerts are still open is saved with the venue, so a restart or a standby
 * server that takes over goes on with them.
 * <p>
 * The message is posted as JSON: {@code {"venue","kind","ref","text","time","minutes"}}. If the
 * environment variable {@value #TOKEN_VARIABLE} is set it is sent as a bearer token, so the
 * gateway can check the sender.
 */
public final class Notifier implements MonitorListener {
    /** Environment variable with a token for the gateway (optional). */
    public static final String TOKEN_VARIABLE = "CROWDWATCH_NOTIFY_TOKEN";
    // alert kinds that must reach a person
    private static final AlertKind[] URGENT = {
        AlertKind.SOS,
        AlertKind.ALARM,
        AlertKind.PROPOSAL,
        AlertKind.SUPERVISION,
        AlertKind.NO_ACK,
        AlertKind.LOST,
        AlertKind.HEAT,
        AlertKind.EVACUATION
    };
    /** Seconds between two checks. */
    static final int PERIOD_SECONDS = 15;
    // the longest time for one request, answer included
    private static final Duration LIMIT = Duration.ofSeconds(10);
    // alerts sent side by side in one check; more than that wait for the next
    private static final int AT_ONCE = 20;
    // alerts kept while the service is down: the newest
    private static final int MAX_WAITING = 500;
    // seconds until an alert that was refused is sent again (0: at the next check), the last one from then on
    private static final int[] AGAIN = {0, 0, 30, 60, 120, 300};
    // without a saved mark (a database of an earlier version), older alerts are not dug out
    private static final int RECENT_MINUTES = 30;

    /** An urgent alert that has not reached the phone, how often it was tried, and when it may be tried again. */
    private static final class Waiting {
        final Alert alert;
        int tries;
        LocalDateTime next;

        Waiting(Alert alert) {
            this.alert = alert;
        }
    }

    private final CrowdMonitor m;
    private final URI url;
    private final int minutes;
    private final String token;
    private final HttpClient http = Http.client(Duration.ofSeconds(5));
    private final LinkedList<Waiting> pending = new LinkedList<>();
    // the newest alert this notifier has seen, urgent or not
    private long seen;
    private ScheduledExecutorService timer;
    private volatile int sent, failed;

    /**
     * @param url     the gateway's web address
     * @param minutes how long an urgent alert may wait for an officer before it is sent
     */
    public Notifier(CrowdMonitor m, String url, int minutes) {
        this.m = m;
        this.url = URI.create(url);
        this.minutes = Math.max(1, minutes);
        String t = System.getenv(TOKEN_VARIABLE);
        this.token = t == null || t.isBlank() ? null : t.trim();
    }

    /** Takes up what is still open since the last run, starts listening, and checks every {@link #PERIOD_SECONDS} s. */
    public synchronized void start() {
        if (timer != null) return;
        takeUp();
        timer = Timers.every("notifier", PERIOD_SECONDS, PERIOD_SECONDS, TimeUnit.SECONDS, () -> check(m.now()));
    }

    /** Urgent alerts loaded from the database that nobody was told about yet. */
    private void takeUp() {
        try (CrowdMonitor.Hold lockHeld = m.write()) {
            long mark = m.dutyPhone.mark();
            for (Alert a : m.alerts()) { // newest first
                seen = Math.max(seen, a.number);
                boolean open = mark >= 0
                        ? a.number > mark
                        : WallTime.between(a.time, m.now()).toMinutes() <= RECENT_MINUTES;
                if (open && urgent(a)) pending.addFirst(new Waiting(a));
            }
            m.addListener(this);
        }
    }

    /** Stops checking; what is still open is saved with the venue. */
    public synchronized void stop() {
        m.removeListener(this);
        if (timer != null) timer.shutdownNow();
        timer = null;
    }

    private static boolean urgent(Alert a) {
        for (AlertKind k : URGENT) if (k == a.kind) return true;
        return false;
    }

    @Override
    public void onAlert(Alert a) {
        synchronized (pending) {
            if (a.number <= seen) return; // taken up at the start already
            seen = a.number;
            if (!urgent(a)) return;
            pending.addLast(new Waiting(a));
            if (pending.size() > MAX_WAITING) pending.removeFirst();
        }
    }

    /**
     * Sends every waiting urgent alert that is older than the limit and that no officer dealt
     * with, side by side; drops the ones an officer dealt with.
     *
     * @return the number sent now
     */
    public int check(LocalDateTime now) {
        if (m.standingBy() != null) return 0;
        LinkedList<Waiting> due = due(now);
        LinkedList<CompletableFuture<HttpResponse<Void>>> requests = new LinkedList<>();
        for (Waiting w : due) requests.addLast(http.sendAsync(request(w.alert, now), HttpResponse.BodyHandlers.discarding()));
        long end = System.nanoTime() + LIMIT.toNanos();
        int n = 0;
        String why = null;
        for (Waiting w : due) {
            String problem = answer(requests.removeFirst(), Duration.ofNanos(Math.max(0, end - System.nanoTime())));
            synchronized (pending) {
                if (problem == null) {
                    pending.remove(w);
                    n++;
                    sent++;
                } else {
                    why = problem;
                    failed++;
                    w.next = WallTime.plus(now, Duration.ofSeconds(AGAIN[Math.min(++w.tries, AGAIN.length - 1)]));
                }
            }
        }
        if (n > 0) m.dutyPhone.sent(n);
        int open = waiting();
        if (why != null) m.dutyPhone.failed(due.size() - n, why);
        else if (open == 0) m.dutyPhone.quiet();
        mark();
        return n;
    }

    /** @return the alerts to send now; the ones an officer dealt with are dropped */
    private LinkedList<Waiting> due(LocalDateTime now) {
        LocalDateTime checkIn = m.officerCheckInTime();
        LinkedList<Waiting> out = new LinkedList<>();
        synchronized (pending) {
            for (Waiting w : pending.toArray(new Waiting[0])) {
                if (checkIn != null && WallTime.after(checkIn, w.alert.time)) pending.remove(w);
                else if (WallTime.between(w.alert.time, now).toMinutes() >= minutes
                        && (w.next == null || !WallTime.after(w.next, now))
                        && out.size() < AT_ONCE) out.addLast(w);
            }
        }
        return out;
    }

    private HttpRequest request(Alert a, LocalDateTime now) {
        String json = new Json()
                .object()
                .put("venue", m.venueName())
                .put("kind", a.kind.name())
                .put("ref", a.ref)
                .put("text", a.text)
                .put("time", a.time.withNano(0).toString())
                .put("minutes", WallTime.between(a.time, now).toMinutes())
                .end()
                .toString();
        HttpRequest.Builder b = HttpRequest.newBuilder(url)
                .timeout(LIMIT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return b.build();
    }

    /** @return why the service did not take the alert, or null if it did */
    private static String answer(CompletableFuture<HttpResponse<Void>> request, Duration limit) {
        try {
            int code = Http.finish(request, limit).statusCode();
            return code >= 200 && code < 300 ? null : "the phone service answered " + code;
        } catch (IOException e) {
            return Http.why(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "stopped";
        }
    }

    /** Tells the monitor up to which alert everything is settled, so that a restart knows what is still open. */
    private void mark() {
        synchronized (pending) {
            long oldest = seen + 1;
            for (Waiting w : pending) oldest = Math.min(oldest, w.alert.number);
            m.dutyPhone.mark(oldest - 1);
        }
    }

    /** @return {sent, failed tries} so far */
    public int[] counts() {
        return new int[] {sent, failed};
    }

    /** @return the alerts still waiting */
    public int waiting() {
        synchronized (pending) {
            return pending.size();
        }
    }
}
