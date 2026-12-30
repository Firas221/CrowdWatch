package crowdwatch.net;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Watchdog;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import crowdwatch.util.Json;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * GET /health, for monitoring tools: "ok", "degraded" or "fail" (HTTP 503). It fails when the program cannot be relied
 * on: no venue, the monitor does not answer, the automatic checks have stopped, or nothing is being saved. The status
 * needs no key; the reasons, which say something about the venue, are only for callers who may see it.
 */
final class Health {
    // how long the monitor may take to answer before that itself is the finding (the tests do not wait as long)
    int patienceMillis = 3000;
    // seconds without an automatic check (one is due every 15 s) after which they count as stopped
    int noCheckSeconds = 5 * Watchdog.PERIOD_SECONDS;
    /** Minutes without a finished save after which nothing is being saved. */
    static final int NOT_SAVED_MINUTES = 5;
    /** A standby calls every few seconds; one that has not called for so long is a problem. */
    static final int STANDBY_SILENT_SECONDS = 90;

    private final CrowdMonitor m;
    private final ApiServer server;
    private final StandbyLink link;

    Health(CrowdMonitor m, ApiServer server, StandbyLink link) {
        this.m = m;
        this.server = server;
        this.link = link;
    }

    /** What was found. */
    record Report(boolean fail, String json) {}

    private boolean fail;
    private LinkedList<String> problems;

    synchronized Report check(boolean details) {
        fail = false;
        problems = new LinkedList<>();
        LocalDateTime saved = null, now = null;
        try (CrowdMonitor.Hold lockHeld = m.tryRead(patienceMillis)) {
            if (lockHeld == null) failed("the program does not answer: something holds it up");
            else {
                saved = m.lastSaved();
                now = m.now();
                if (m.venue() == null) failed("no venue loaded");
                else {
                    program(saved, now);
                    venue();
                }
            }
        }
        if (link.on()) standby(now == null ? WallTime.now() : now);
        if (server.paused()) problems.addLast(link.why());
        Json out = new Json()
                .object()
                .put("status", fail ? "fail" : problems.isEmpty() ? "ok" : "degraded");
        if (details) out.array("problems").values(problems).end();
        out.put("time", now == null ? null : now.withNano(0).toString());
        if (details) out.put("lastSaved", saved == null ? null : saved.withNano(0).toString());
        if (link.on())
            out.put("standbyCopied", link.copied() == null ? null : link.copied().withNano(0).toString())
                    .put("role", link.role())
                    .put("term", link.term());
        return new Report(fail, out.end().toString());
    }

    private void failed(String why) {
        fail = true;
        problems.addLast(why);
    }

    /** Faults of the program and its surroundings. */
    private void program(LocalDateTime saved, LocalDateTime now) {
        long quiet = m.secondsSinceTick();
        if (quiet > noCheckSeconds) failed("the automatic checks have not run for " + quiet + " s");
        long minutes = saved == null ? 0 : WallTime.between(saved, now).toMinutes();
        if (minutes >= NOT_SAVED_MINUTES) failed("not saved for " + minutes + " min");
        else if (m.saveProblem() != null) problems.addLast("the last save failed");
        if (m.backupProblem() != null) problems.addLast(m.backupProblem());
        if (m.phoneProblem() != null) problems.addLast(m.phoneProblem());
        if (m.certificateProblem() != null) problems.addLast(m.certificateProblem());
        int faults = server.recentFaults();
        if (faults > 0) problems.addLast(faults + " request(s) failed in the last hour, see the log");
    }

    /** What the control room has to deal with. */
    private void venue() {
        if (m.officerOverdue()) problems.addLast("officer check-in overdue");
        int stale = server.staleCount(), unreachable = 0;
        if (stale > 0) problems.addLast(stale + " area(s) with stale or suspect sensor data");
        for (Unit u : m.unitTree().inOrder()) if (u.status == UnitStatus.UNREACHABLE) unreachable++;
        if (unreachable > 0) problems.addLast(unreachable + " unit(s) unreachable");
        if (m.evacuationZone() != null) problems.addLast("evacuation in progress");
    }

    private void standby(LocalDateTime now) {
        long quiet = WallTime.between(link.called() != null ? link.called() : link.since(), now).getSeconds();
        if (quiet > STANDBY_SILENT_SECONDS)
            problems.addLast("the standby server has not called for " + quiet / 60 + " min");
        else if (link.copied() == null && WallTime.between(link.since(), now).getSeconds() > STANDBY_SILENT_SECONDS)
            problems.addLast("the standby server has no copy yet");
        if (link.trouble() != null) problems.addLast("the standby server is not ready: " + link.trouble());
        if (link.keysProblem() != null) problems.addLast("the standby was not started with the same keys");
    }
}
