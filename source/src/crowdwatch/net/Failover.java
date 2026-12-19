package crowdwatch.net;

import java.net.http.HttpClient;
import java.time.LocalDateTime;
import java.util.function.Consumer;

/**
 * The main server's side of the standby: keeps it in charge only while it may be.
 * <ul>
 * <li>With a witness it renews its lease every check. If it cannot renew for the length of the
 * lease less one check, it pauses changes, before the witness could grant the venue to the
 * standby; it resumes as soon as the witness answers again. A witness that granted a higher term
 * makes it step down.</li>
 * <li>It asks the other server (the address set with {@code CROWDWATCH_PEER}, or the one its
 * standby reported) for its role and term. If that one is in charge with a higher term, this one
 * steps down; if it is in charge with a lower term, it is told to step down.</li>
 * <li>After a handover it releases its lease and steps down once the standby is in charge.</li>
 * </ul>
 * A server that stepped down stops taking changes; the program then runs as the standby of the
 * server in charge, which copies the newest data back to this computer.
 */
public final class Failover {
    /** Environment variable and system property with the other server's address, for a main server that restarts after a takeover. */
    public static final String PEER_VARIABLE = "CROWDWATCH_PEER", PEER_PROPERTY = "crowdwatch.peer";

    private final ApiServer api;
    private final String key, code, witness, holder;
    private final long checkMillis, leaseMillis;
    private final Consumer<String> log;
    private final HttpClient http;
    private final java.util.concurrent.CountDownLatch down = new java.util.concurrent.CountDownLatch(1);
    private volatile String peer;
    private long leased;
    private boolean released;
    private java.util.concurrent.ScheduledExecutorService timer;

    /** @return the other server's address from the property or the environment, or null */
    public static String configuredPeer() {
        String p = System.getProperty(PEER_PROPERTY);
        if (p == null || p.isBlank()) p = System.getenv(PEER_VARIABLE);
        return p == null || p.isBlank() ? null : Standby.trimSlash(p.trim());
    }

    /**
     * @param api         the main server (with its standby key and term set)
     * @param key         the standby key
     * @param code        the venue code
     * @param witness     the witness's address, or null
     * @param holder      this computer's name at the witness ({@link Standby#holder})
     * @param peer        the other server's address, or null until a standby reports it
     * @param checkMillis time between checks
     * @param misses      checks a lease lasts
     * @param log         where messages go
     */
    public Failover(
            ApiServer api,
            String key,
            String code,
            String witness,
            String holder,
            String peer,
            long checkMillis,
            int misses,
            Consumer<String> log) {
        this.api = api;
        this.key = key;
        this.code = code;
        this.witness = witness == null ? null : Standby.trimSlash(witness);
        this.holder = holder;
        this.peer = peer;
        this.checkMillis = checkMillis;
        this.leaseMillis = checkMillis * misses;
        this.log = log;
        this.http = Standby.client(checkMillis);
        if (this.witness != null) api.pause("waiting for the witness");
    }

    /** @return the server this one handed over or stepped down to, or the configured other server */
    public String peer() {
        return api.standbyPeer() != null ? api.standbyPeer() : peer;
    }

    private void say(String s) {
        log.accept(LocalDateTime.now().withNano(0) + "  FAILOVER: " + s);
    }

    private String stepDown(String why, String to) {
        api.stepDown(why, to);
        say("stepped down - " + why);
        down.countDown();
        return "stepped down";
    }

    /**
     * One check of the peer and the witness.
     *
     * @return "main", "changes paused", "handing over" or "stepped down"
     */
    public synchronized String step() {
        if (api.steppedDown()) return "stepped down";
        String p = peer();
        if (p != null) {
            Standby.Answer h = Standby.send(http, p + "/health", null, null, Math.max(1000, checkMillis));
            if (h.answered() && "main".equals(h.text("role"))) {
                long t = h.number("term");
                if (t > api.term()) return stepDown("the server at " + p + " is in charge with term " + t, p);
                if (t < api.term() && !api.handingOver()) {
                    Standby.Answer a = Standby.send(
                            http,
                            p + "/api/standby/stepdown",
                            key,
                            Standby.form(
                                    "term",
                                    Long.toString(api.term()),
                                    "port",
                                    Integer.toString(api.port()),
                                    "https",
                                    api.secure() ? "1" : "0"),
                            Math.max(1000, checkMillis));
                    if (a.code == 200)
                        say("the server at " + p + " was still in charge with term " + t + "; it stepped down");
                }
            }
        }
        if (api.handingOver()) {
            if (witness != null && !released)
                released = Standby.lease(http, witness, key, code, holder, api.term(), leaseMillis, true).code == 200;
            return "handing over";
        }
        if (witness == null) return api.paused() ? "changes paused" : "main";
        Standby.Answer a = Standby.lease(http, witness, key, code, holder, api.term(), leaseMillis, false);
        long now = System.currentTimeMillis();
        if (a.code == 200) {
            leased = now;
            if (api.paused()) {
                api.resume();
                say("the witness answers; changes allowed again");
            }
            return "main";
        }
        if (a.code == 409 && a.number("term") > api.term())
            return stepDown("the witness granted the venue to another server with term " + a.number("term"), p);
        if (!api.paused() && (leased == 0 || now - leased >= leaseMillis - checkMillis)) {
            api.pause(a.answered() ? "the witness gives the venue to another server" : "cut off from the witness");
            say("changes paused: "
                    + (a.answered() ? "the witness gives the venue to another server" : "cut off from the witness")
                    + ", so two servers never both take changes");
        }
        return api.paused() ? "changes paused" : "main";
    }

    /** Checks every {@code checkMillis} in the background. */
    public synchronized void start() {
        if (timer != null) return;
        timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "failover");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(
                () -> {
                    try {
                        step();
                    } catch (RuntimeException e) {
                        say("check failed: " + e.getMessage());
                    }
                },
                checkMillis,
                checkMillis,
                java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** Stops the background checks. */
    public synchronized void stop() {
        if (timer != null) timer.shutdownNow();
        timer = null;
    }

    /** Waits until this server steps down. */
    public void awaitStepDown() throws InterruptedException {
        down.await();
    }
}
