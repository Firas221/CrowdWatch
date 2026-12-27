package crowdwatch.net;

import crowdwatch.util.Log;
import crowdwatch.util.Timers;
import java.net.http.HttpClient;
import java.time.LocalDateTime;
import java.util.function.Consumer;

/**
 * The main server's side of the standby: keeps it in charge only while it may be.
 * <ul>
 * <li>With a witness it renews its lease every check. The lease counts from the moment it was asked for, less a margin,
 * and the server compares that with the time at every single change ({@link StandbyLink#mayUntil}): it has stopped before
 * the witness can grant the venue to the standby, also if a request to the witness is still waiting for its answer.</li>
 * <li>If the witness does not answer, the standby can vouch instead: while it is connected it promises, with every
 * question for changes, not to take over for a while. So this server goes on when one of the other two fails, and stops
 * only when it can reach neither, because then it may be the one that is cut off. An officer can decide to go on even
 * then ({@link StandbyLink#goOnAnyway}).</li>
 * <li>A witness that granted a higher term makes it step down.</li>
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
    private final StandbyLink link;
    private final String key, code, witness, holder;
    private final long checkMillis, leaseMillis, marginNanos;
    private final Consumer<String> log;
    private final HttpClient http;
    private final java.util.concurrent.CountDownLatch down = new java.util.concurrent.CountDownLatch(1);
    private volatile String peer;
    // one renewal and one question to the other server at a time, but neither waits for the other
    private final Object renewing = new Object(), asking = new Object();
    // until when the witness's word counts (System.nanoTime), 0 before the first
    private long leasedUntil;
    private boolean released;
    private volatile boolean said;
    private volatile Thread keeper;
    private java.util.concurrent.ScheduledExecutorService peerTimer, guard;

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
        this.link = api.link();
        this.key = key;
        this.code = code;
        this.witness = witness == null ? null : Standby.trimSlash(witness);
        this.holder = holder;
        this.peer = peer;
        this.checkMillis = checkMillis;
        this.leaseMillis = checkMillis * misses;
        this.marginNanos = Math.min(1000, leaseMillis / 5) * 1_000_000;
        this.log = log;
        this.http = Standby.client(checkMillis);
        if (this.witness != null) api.pause("waiting for the witness");
        this.witnessThere = new Presence(
                4 * leaseMillis,
                "NO WITNESS: the witness does not answer. If this server fails now, the standby may not take over: check the "
                        + "witness's computer and the network",
                "The witness answers again",
                api::tellControlRoom);
        link.watchStandby(4 * leaseMillis);
    }

    // the standby takes over only if the witness answers it
    private final Presence witnessThere;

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
     * One renewal of the lease and one check of the other server.
     *
     * @return "main", "changes paused", "handing over" or "stepped down"
     */
    public String step() {
        if (api.steppedDown()) return "stepped down";
        renew();
        if (!api.steppedDown()) askPeer();
        link.enforce();
        return api.steppedDown() ? "stepped down" : link.role();
    }

    /** Asks the witness for the venue again, or releases it after a handover. @return true if there is nothing to repeat */
    private boolean renew() {
        synchronized (renewing) {
            if (witness == null || api.steppedDown()) return true;
            long timeout = Math.max(500, checkMillis / 2);
            if (api.handingOver()) {
                if (!released) released = lease(true, timeout).code == 200;
                return released;
            }
            long asked = System.nanoTime(); // the witness counts from when it gets the question, which is not earlier
            Standby.Answer a = lease(false, timeout);
            if (a.answered()) witnessThere.here();
            if (a.code == 409 && a.number("term") > api.term()) {
                stepDown("the witness granted the venue to another server with term " + a.number("term"), peer());
                return true;
            }
            boolean granted = a.code == 200;
            if (granted) leasedUntil = asked + leaseMillis * 1_000_000 - marginNanos;
            long until = leasedUntil, promised = link.promisedUntil();
            // the standby's word counts only while the witness says nothing: if it answers no, the venue is another's
            boolean vouched = !a.answered() && promised != 0 && promised - marginNanos - System.nanoTime() > 0;
            if (vouched && (until == 0 || promised - marginNanos - until > 0)) until = promised - marginNanos;
            if (granted || vouched) goOn(granted, until);
            else if (a.answered() && (until == 0 || System.nanoTime() - until >= 0)) {
                link.notAnyway();
                api.pause("the witness gives the venue to another server");
            }
            link.enforce();
            if (api.paused() && !said) {
                said = true;
                say("changes paused: "
                        + (a.answered() ? "the witness gives the venue to another server" : StandbyLink.CUT_OFF)
                        + ", so two servers never both take changes");
            }
            return granted;
        }
    }

    private Standby.Answer lease(boolean release, long timeout) {
        return Standby.lease(http, witness, key, code, holder, api.term(), leaseMillis, release, timeout);
    }

    // somebody vouches for this server: it takes changes until the given time
    private void goOn(boolean granted, long until) {
        boolean was = api.paused();
        link.notAnyway();
        link.mayUntil(until);
        if (was) {
            api.resume();
            say((granted ? "the witness answers" : "the witness does not answer, but the standby is connected")
                    + "; changes allowed again");
        }
        said = false;
    }

    /** Asks the other server for its role and term; one of the two steps down if both are in charge. */
    private void askPeer() {
        synchronized (asking) {
            String p = peer();
            if (p == null || api.steppedDown()) return;
            long timeout = Math.max(1000, checkMillis);
            Standby.Answer h = Standby.send(http, p + "/health", null, null, timeout);
            if (!h.answered() || !"main".equals(h.text("role"))) return;
            long t = h.number("term");
            if (t > api.term()) stepDown("the server at " + p + " is in charge with term " + t, p);
            if (t >= api.term() || api.handingOver()) return;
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
                    timeout);
            if (a.code == 200) say("the server at " + p + " was still in charge with term " + t + "; it stepped down");
        }
    }

    /**
     * Keeps the lease and checks the other server in the background: the lease on a thread of its own, every
     * {@code checkMillis} and every second while the witness does not answer, so that nothing else holds it up.
     */
    public synchronized void start() {
        if (keeper != null) return;
        Thread t = new Thread(this::keepLease, "failover-lease");
        t.setDaemon(true);
        keeper = t;
        t.start();
        peerTimer = Timers.every(
                "failover-peer", checkMillis, checkMillis, java.util.concurrent.TimeUnit.MILLISECONDS, this::lookAround);
        // the venue's own checks, feeds and messages stop with the changes
        guard = Timers.every("failover-guard", 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS, link::enforce);
    }

    // whether both servers are in charge, and whether those are there who are needed for a takeover
    private void lookAround() {
        askPeer();
        if (api.steppedDown()) return;
        link.lookForStandby();
        if (witness != null) witnessThere.look();
    }

    private void keepLease() {
        while (keeper == Thread.currentThread()) {
            boolean ok = false;
            try {
                ok = renew();
            } catch (RuntimeException e) {
                Log.error("the lease could not be renewed", e);
            }
            try {
                Thread.sleep(ok ? checkMillis : Math.min(1000, checkMillis));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Stops the background checks. */
    public synchronized void stop() {
        Thread t = keeper;
        keeper = null;
        if (t != null) t.interrupt();
        if (peerTimer != null) peerTimer.shutdownNow();
        if (guard != null) guard.shutdownNow();
    }

    /** Waits until this server steps down. */
    public void awaitStepDown() throws InterruptedException {
        down.await();
    }
}
