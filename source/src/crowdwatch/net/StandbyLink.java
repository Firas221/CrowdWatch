package crowdwatch.net;

import com.sun.net.httpserver.HttpExchange;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.AVLTree;
import crowdwatch.util.Json;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * One server's side of the standby link: the standby key, the term this server is in charge with, whether it
 * takes changes (main, paused, handing over, stepped down), the change counter a standby waits on, the thread that
 * saves soon after each change so the change reaches the standby, and the four standby requests (copy, changes,
 * handover, stepdown). Kept apart from {@link ApiServer}, which hands these requests here.
 */
final class StandbyLink {
    /** Milliseconds from a change to the save that sends it to the standby (property crowdwatch.standbySaveMillis, 0 to 5000; default 200). */
    static final long SAVE_MILLIS = Math.min(5000, Math.max(0, Long.getLong("crowdwatch.standbySaveMillis", 200)));
    // most characters of journal entries in one answer to the standby
    private static final long ENTRY_CHARS = 4L << 20;
    private static final String JSON = "application/json";

    private final CrowdMonitor m;
    private final ApiServer server;
    private volatile byte[] key;
    private volatile java.nio.file.Path accounts;
    private volatile java.time.LocalDateTime since, copied, called;
    // this server's term, why changes are paused (null: taking changes), whether it hands over or stepped
    // down, and the other server
    private volatile long term = 1;
    private volatile String pausedBy, peer;
    private volatile boolean handingOver, steppedDown;
    // Until when this server may take changes (System.nanoTime, 0: no limit): it is asked at every change, so nothing is
    // accepted a moment too late, whatever the timer that renews it is waiting for.
    private volatile long mayUntil;
    // somebody at a console decided to go on without the witness and the standby
    private volatile boolean anyway;
    // whether the venue's own checks and messages were last told to run
    private Boolean told;
    // The standby vouches for this server: it repeats the number of our last answer to it and promises not to take over
    // for so long after it got that answer. So the promise runs at least from when we sent it.
    private final java.util.Map<Long, Long> answers = new java.util.LinkedHashMap<>();
    private long answerNumber = System.nanoTime() & 0xffffffffL;
    private volatile long promisedUntil;
    private final java.util.concurrent.atomic.AtomicLong changes = new java.util.concurrent.atomic.AtomicLong();
    private final Object changeSignal = new Object();
    // saves soon after each change while a standby follows, so the change reaches it as it happens
    private volatile Thread saver;

    StandbyLink(CrowdMonitor m, ApiServer server) {
        this.m = m;
        this.server = server;
    }

    /** @return true once a standby key is set */
    boolean on() {
        return key != null;
    }

    /** @return when the standby key was set, and when the standby last fetched a copy (null if never) */
    java.time.LocalDateTime since() {
        return since;
    }

    java.time.LocalDateTime copied() {
        return copied;
    }

    /** @return why changes are refused, e.g. "changes paused: maintenance" */
    String why() {
        String by = pausedBy != null ? pausedBy : over() ? CUT_OFF : null;
        return role() + (by != null && !handingOver ? ": " + by : "");
    }

    /** Why changes are paused when neither the witness nor the standby could be reached in time. */
    static final String CUT_OFF = "cut off from the witness and the standby";

    /** Changes may be taken until this moment (System.nanoTime), which moves on as long as somebody vouches for it. */
    void mayUntil(long nanos) {
        mayUntil = nanos == 0 ? 1 : nanos;
        enforce();
    }

    private boolean over() {
        long until = mayUntil;
        return until != 0 && !anyway && System.nanoTime() - until >= 0;
    }

    /** @return until when the standby promised not to take over (System.nanoTime), 0 if it never did */
    long promisedUntil() {
        return promisedUntil;
    }

    /** Stops or starts the venue's own checks, feeds and messages if whether changes are taken is different now. */
    synchronized void enforce() {
        if (told == null || told != paused()) sync();
    }

    /**
     * An officer decides to take changes although neither the witness nor the standby can be reached: people need help
     * now. Whoever decides that must know that the other server is not in charge.
     *
     * @return null if done, otherwise why not
     */
    String goOnAnyway() {
        if (steppedDown || handingOver) return "another server is in charge" + (peer == null ? "" : ": use " + peer);
        if (!paused()) return "this server is taking changes already";
        anyway = true;
        resume();
        return null;
    }

    /** The witness or the standby can be reached again: their word counts from now on. */
    void notAnyway() {
        anyway = false;
    }

    /** Stops the saving thread (the server stops). */
    void stopSaving() {
        Thread t = saver;
        saver = null;
        if (t != null) {
            synchronized (changeSignal) {
                changeSignal.notifyAll();
            }
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Lets a standby server fetch copies of the venue with this key and wait for changes; this
     * server is in charge with the given term (see {@link Failover}).
     */
    void set(String key, java.nio.file.Path accountsFile, long term) {
        boolean first = this.key == null;
        this.key = key == null || key.isBlank() ? null : key.getBytes(StandardCharsets.UTF_8);
        this.accounts = accountsFile;
        this.since = m.now();
        this.term = Math.max(1, term);
        if (first && this.key != null)
            m.addListener(new crowdwatch.core.MonitorListener() {
                @Override
                public void onChange() {
                    changed();
                }

                @Override
                public void onAlert(crowdwatch.model.Alert a) {
                    changed();
                }
            });
    }

    // once the server runs with a standby key and a database: keep a journal and save soon after each change
    synchronized void follow(crowdwatch.db.Database db) {
        if (key == null || db == null || saver != null) return;
        db.keepJournal().onAppend(() -> {
            synchronized (changeSignal) {
                changeSignal.notifyAll();
            }
        });
        Thread t = new Thread(() -> saveChanges(db), "standby-save");
        t.setDaemon(true);
        saver = t;
        t.start();
    }

    private void saveChanges(crowdwatch.db.Database db) {
        Thread self = Thread.currentThread();
        long saved = changes.get();
        String seen = accountsStamp();
        try {
            while (saver == self) {
                synchronized (changeSignal) {
                    if (changes.get() == saved && saver == self) changeSignal.wait(5000);
                }
                if (saver != self) return;
                if (changes.get() != saved) {
                    Thread.sleep(SAVE_MILLIS);
                    long at = changes.get();
                    boolean done;
                    try {
                        done = server.store(db);
                    } catch (Exception e) { // the database has told the control room
                        done = false;
                    }
                    if (done) saved = at;
                    else Thread.sleep(1000);
                }
                String now = accountsStamp();
                if (!now.equals(seen) && db.journal() != null) {
                    try {
                        db.journal().append(crowdwatch.db.Journal.accounts(java.nio.file.Files.readAllBytes(accounts)));
                        seen = now;
                    } catch (IOException e) {
                        seen = now;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // when and how big the accounts file is, "" if there is none
    private String accountsStamp() {
        java.nio.file.Path f = accounts;
        try {
            return f == null || !java.nio.file.Files.exists(f)
                    ? ""
                    : java.nio.file.Files.getLastModifiedTime(f).toMillis() + ":" + java.nio.file.Files.size(f);
        } catch (IOException e) {
            return "";
        }
    }

    // whether the standby is still there; null until the server watches for it
    private volatile Presence standby;

    /** From now on the control room is told when no standby has called for so long. */
    void watchStandby(long silentMillis) {
        standby = new Presence(
                silentMillis,
                "NO STANDBY: the standby server does not call. If this server fails now, nobody takes over: check the standby's "
                        + "computer, its window and the network",
                "The standby server follows this one again",
                m::systemAlert);
    }

    /** Looks whether the standby is still there; called every few seconds while this server is in charge. */
    void lookForStandby() {
        Presence p = standby;
        if (p == null || paused()) return;
        if (copying.get() > 0) p.here();
        else p.look();
    }

    // what the standby says is wrong with it, or null
    private volatile String trouble;

    /** @return what the standby says is wrong with it, or null */
    String trouble() {
        return trouble;
    }

    // the control room hears that the standby could not take over, and not only the window of the other computer
    private void trouble(String theirs) {
        String now = theirs == null || theirs.isBlank() ? null : theirs.length() > 250 ? theirs.substring(0, 250) : theirs;
        if (java.util.Objects.equals(now, trouble)) return;
        trouble = now;
        m.systemAlert(now == null ? "The standby server is ready again" : "THE STANDBY IS NOT READY: " + now);
    }

    /** @return when the standby called for the last time, null if it has not yet */
    java.time.LocalDateTime called() {
        return copying.get() > 0 ? m.now() : called;
    }

    // copies that are on their way to the standby: it does not call while it fetches one
    private final java.util.concurrent.atomic.AtomicInteger copying = new java.util.concurrent.atomic.AtomicInteger();

    // the newest journal entry the standby has on its own disk (-1: it follows no journal of ours), and whether it was too
    // slow to be waited for; both guarded by the signal
    private final Object keptSignal = new Object();
    private long kept = -1;
    private boolean slow;

    // the standby asks for the entries from this number on, so it has written those before to its disk
    private void standbyHas(long upTo) {
        synchronized (keptSignal) {
            kept = upTo;
            slow = false;
            keptSignal.notifyAll();
        }
    }

    /**
     * Waits until the standby that follows this server has everything that is saved so far on its own disk. A standby that
     * does not say so in time is not waited for again until it has asked once more: help must not wait for a computer that
     * may be switched off.
     *
     * @return true if it has everything, false if there is none or it is too slow
     */
    boolean awaitStandby(long millis) {
        crowdwatch.db.Database db = server.database();
        crowdwatch.db.Journal j = db == null ? null : db.journal();
        if (key == null || j == null) return false;
        long wanted = j.last(), until = System.nanoTime() + nanos(millis);
        synchronized (keptSignal) {
            while (kept >= 0 && !slow && kept < wanted) {
                long left = (until - System.nanoTime()) / 1_000_000;
                if (left <= 0) {
                    slow = true;
                    break;
                }
                try {
                    keptSignal.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return kept >= wanted;
        }
    }

    static long nanos(long millis) {
        return millis * 1_000_000;
    }

    void changed() {
        changes.incrementAndGet();
        synchronized (changeSignal) {
            changeSignal.notifyAll();
        }
    }

    /** @return the term this server is in charge with */
    long term() {
        return term;
    }

    /** @return true while changes are refused (paused, handing over or stepped down) */
    boolean paused() {
        return pausedBy != null || handingOver || steppedDown || over();
    }

    /** @return true after a handover was asked for */
    boolean handingOver() {
        return handingOver;
    }

    /** @return true after this server stepped down */
    boolean steppedDown() {
        return steppedDown;
    }

    /** @return the address of the standby or of the server this one stepped down to, or null */
    String peer() {
        return peer;
    }

    /** Refuses changes until {@link #resume()}; signing in and reading go on. */
    void pause(String why) {
        pausedBy = why;
        sync();
    }

    /** Takes changes again after {@link #pause(String)}. */
    void resume() {
        pausedBy = null;
        sync();
    }

    /** Refuses changes for good: another server is in charge. */
    void stepDown(String why, String to) {
        pausedBy = why;
        if (to != null) peer = to;
        steppedDown = true;
        sync();
        changed();
    }

    // the venue's own checks, feeds and outgoing messages run only while this server takes changes
    private synchronized void sync() {
        told = paused();
        if (told) m.standBy(role());
        else m.takeCharge();
    }

    // "main", "changes paused", "handing over" or "stepped down"
    String role() {
        return steppedDown
                ? "stepped down"
                : handingOver ? "handing over" : pausedBy != null || over() ? "changes paused" : "main";
    }

    /**
     * The standby's requests, all with the standby key: GET copy, GET changes (the long poll),
     * POST handover and POST stepdown. 404 if no standby key is set, 401 for a wrong key.
     */
    void endpoint(HttpExchange ex, String endpoint, AVLTree<String, String> q) throws IOException {
        byte[] k = key;
        if (k == null || server.database() == null || server.dataFolder() == null) {
            ApiServer.send(ex, 404, JSON, ApiServer.err("no standby is set up on this server"));
            return;
        }
        String given = ApiServer.header(ex, Standby.HEADER);
        if (!ApiServer.sameKey(new String(k, StandardCharsets.UTF_8), given)) {
            ApiServer.send(ex, 401, JSON, ApiServer.err("missing or wrong standby key"));
            return;
        }
        String caller = ex.getRemoteAddress().getAddress().getHostAddress();
        called = m.now();
        if (standby != null) standby.here();
        switch (endpoint) {
            case "GET /api/standby/copy" -> copy(ex);
            case "GET /api/standby/changes" -> changes(ex, q, caller);
            case "POST /api/standby/handover" -> handover(ex);
            case "POST /api/standby/stepdown" -> stepDownRequest(ex, q, caller);
            default -> ApiServer.send(ex, 404, JSON, ApiServer.err("unknown standby request"));
        }
    }

    /** @return the address of the standby that called, from its port and https flag; null without a valid port */
    private static String peerAddress(AVLTree<String, String> q, String caller, long port) {
        return port > 0 && port < 65536
                ? ("1".equals(q.search("https")) ? "https://" : "http://") + host(caller) + ":" + port
                : null;
    }

    // what is wrong with the keys the standby was started with, or null
    private volatile String keysProblem;

    /** @return what is wrong with the keys the standby was started with, or null */
    String keysProblem() {
        return keysProblem;
    }

    /** Warns now, and not in the middle of an emergency, that the standby would turn people away after a takeover, or nobody. */
    private void compareKeys(String theirs) {
        String[] has = theirs == null ? new String[0] : theirs.split("\\.");
        if (has.length != 3) return;
        String[] need = server.keysMark(new String(key, java.nio.charset.StandardCharsets.UTF_8)).split("\\.");
        String missing = need[0].equals("none") || need[0].equals(has[0]) ? "" : "control key";
        if (!need[1].equals("none") && !need[1].equals(has[1])) missing += (missing.isEmpty() ? "" : ", ") + "scout key";
        boolean asksNobody = has[0].equals("none") && !server.hasUsers(), open = has[2].equals("open");
        String problem;
        if (asksNobody && open)
            problem = need[0].equals("none") && need[2].equals("open")
                    ? "" // as this server
                    : "The standby was started with --open and without the control key: after a takeover anybody on the network "
                            + "could control it. ";
        else
            problem = (missing.isEmpty()
                            ? ""
                            : "The standby was not started with the same keys as this server (" + missing
                                    + "): after a takeover whoever uses them would be refused. ")
                    + (asksNobody
                            ? "Without users and a control key nobody could reach the standby from another computer. "
                            : "");
        problem = problem.isEmpty() ? null : problem + "Start the standby again with the same keys as this server";
        if (problem != null && !problem.equals(keysProblem)) m.systemAlert(problem);
        keysProblem = problem;
    }

    /**
     * The standby asks for the changes after the ones it has, and waits up to 30 s for one (long poll).
     * The answer carries the change counter, the term and role, and the journal entries it has not seen.
     */
    private void changes(HttpExchange ex, AVLTree<String, String> q, String caller) throws IOException {
        long since = parseLong(q.search("since"), -1),
                wait = Math.min(30_000, Math.max(0, parseLong(q.search("wait"), 0)));
        String asked = peerAddress(q, caller, parseLong(q.search("port"), 0));
        if (asked != null && !steppedDown) peer = asked;
        compareKeys(q.search("keys"));
        trouble(q.search("trouble"));
        promise(parseLong(q.search("answer"), -1), parseLong(q.search("promise"), 0));
        crowdwatch.db.Journal j = server.database().journal();
        String epoch = q.search("epoch");
        long from = parseLong(q.search("from"), -1);
        boolean follows = j != null && epoch != null && from >= 1;
        standbyHas(follows && j.epoch.equals(epoch) ? from - 1 : -1);
        long until = System.currentTimeMillis() + wait;
        synchronized (changeSignal) {
            for (long left = wait;
                    (follows ? !j.ready(epoch, from) : changes.get() <= since)
                            && !handingOver
                            && !steppedDown
                            && left > 0;
                    left = until - System.currentTimeMillis())
                try {
                    changeSignal.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
        }
        Json out = new Json()
                .object()
                .put("changes", changes.get())
                .put("term", term)
                .put("role", role())
                .put("handover", handingOver);
        if (j != null) out.put("epoch", j.epoch);
        if (follows) putEntries(out, j.from(epoch, from, ENTRY_CHARS));
        ApiServer.send(ex, 200, JSON, out.put("answer", number()).end().toString());
    }

    // the standby has our answer with this number, so its promise counts at least from when we gave that answer
    private void promise(long answer, long millis) {
        synchronized (answers) {
            Long at = answers.get(answer);
            if (at == null || millis <= 0) return;
            long until = at + Math.min(millis, Witness.MAX_LEASE_MILLIS) * 1_000_000;
            if (promisedUntil == 0 || until - promisedUntil > 0) promisedUntil = until;
        }
    }

    private long number() {
        synchronized (answers) {
            answers.put(++answerNumber, System.nanoTime());
            if (answers.size() > 50) answers.remove(answers.keySet().iterator().next());
            return answerNumber;
        }
    }

    /** Adds journal entries (Base64) to a changes answer, or "gone" when they are no longer kept. */
    private static void putEntries(Json out, crowdwatch.ds.LinkedList<crowdwatch.db.Journal.Entry> es) {
        if (es == null) {
            out.put("gone", true);
            return;
        }
        if (es.isEmpty()) return;
        out.put("next", es.getFirst().seq()).array("entries");
        for (crowdwatch.db.Journal.Entry e : es)
            out.value(java.util.Base64.getEncoder().encodeToString(e.text().getBytes(StandardCharsets.UTF_8)));
        out.end();
    }

    /** Hands over to the connected standby: pauses changes and saves, so the standby has everything. */
    private void handover(HttpExchange ex) throws IOException {
        if (steppedDown) {
            ApiServer.send(ex, 409, JSON, ApiServer.err("this server already stepped down"));
            return;
        }
        if (peer == null) {
            ApiServer.send(ex, 409, JSON, ApiServer.err("no standby is connected to take over"));
            return;
        }
        handingOver = true;
        sync();
        try {
            server.database().save(m);
        } catch (Exception e) {
            handingOver = false;
            sync();
            ApiServer.send(
                    ex,
                    503,
                    JSON,
                    ApiServer.err("save failed, not handing over: " + crowdwatch.db.Database.explain(e)));
            return;
        }
        changed();
        ApiServer.send(
                ex,
                200,
                JSON,
                ApiServer.answer(
                        true, "changes paused; the standby at " + peer + " takes over with term " + (term + 1)));
    }

    /** A server with a higher term is in charge: this one steps down and remembers where that server is. */
    private void stepDownRequest(HttpExchange ex, AVLTree<String, String> q, String caller) throws IOException {
        long t = parseLong(q.search("term"), 0);
        if (t <= term) {
            ApiServer.send(ex, 409, JSON, ApiServer.err("this server's term is " + term));
            return;
        }
        String to = peerAddress(q, caller, parseLong(q.search("port"), 0));
        stepDown("the server at " + (to == null ? caller : to) + " is in charge with term " + t, to);
        ApiServer.send(ex, 200, JSON, "{\"ok\":true,\"message\":\"stepped down\"}");
    }

    private static long parseLong(String s, long otherwise) {
        try {
            return s == null ? otherwise : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    private static String host(String address) {
        return address.contains(":") ? "[" + address + "]" : address;
    }

    /**
     * GET /api/standby/copy: saves the venue and sends a copy of its database and accounts as a zip,
     * only to a caller with the standby key. 404 if no standby key is set, 401 for a wrong key, 503
     * if the copy could not be made.
     */
    private void copy(HttpExchange ex) throws IOException {
        crowdwatch.db.Database db = server.database();
        java.nio.file.Path tmp = null;
        copying.incrementAndGet();
        try {
            long at = changes.get();
            try {
                tmp = StandbyCopy.make(db, m, server.dataFolder());
            } catch (Exception e) {
                ApiServer.send(
                        ex,
                        503,
                        "application/json",
                        ApiServer.err("copy failed: " + crowdwatch.db.Database.explain(e)));
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "application/zip");
            ex.getResponseHeaders().set(Standby.TERM_HEADER, Long.toString(term));
            ex.getResponseHeaders().set(Standby.CHANGES_HEADER, Long.toString(at));
            ApiServer.answerAllTheSame();
            ex.sendResponseHeaders(200, 0);
            OutputStream o = ex.getResponseBody();
            try {
                StandbyCopy.write(tmp, db, accounts, o);
            } catch (RuntimeException e) {
                throw new IOException(e);
            }
            crowdwatch.util.Folders.delete(tmp);
            tmp = null;
            copied = m.now();
            o.close();
        } finally {
            copying.decrementAndGet();
            crowdwatch.util.Folders.delete(tmp);
            ex.close();
        }
    }
}
