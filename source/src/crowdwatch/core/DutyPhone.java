package crowdwatch.core;

import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/** Which alerts the duty officer's phone was told ({@link Notifier} tells it), and what the control room must know about it. */
final class DutyPhone {
    private final CrowdMonitor m;
    // every alert up to this number is settled; -1: nothing is known yet
    private volatile long mark = -1;
    // why urgent alerts do not arrive, and when the control room was last told
    private volatile String problem;
    private LocalDateTime said;

    DutyPhone(CrowdMonitor m) {
        this.m = m;
    }

    long mark() {
        return mark;
    }

    void mark(long number) {
        mark = number;
    }

    /** @return why urgent alerts do not arrive, or null while they do */
    String problem() {
        return problem;
    }

    /** No urgent alert waits any more. */
    void quiet() {
        problem = null;
    }

    /** Urgent alerts could not be sent: tells the consoles, at most every 10 minutes. */
    void failed(int n, String why) {
        try (var lockHeld = m.write()) {
            boolean first = problem == null;
            problem = n + " urgent alert(s) could not be sent to the duty officer's phone: " + why;
            if (!first && WallTime.between(said, m.now()).toMinutes() < Storage.REMIND_MINUTES) return;
            said = m.now();
            m.alert(
                    AlertKind.DELIVERY,
                    "officer",
                    n + " urgent alert(s) could NOT be sent to the duty officer's phone (" + why
                            + "): call the officer yourself. They are sent again until it works or an officer checks in");
            m.changed();
        }
    }

    /** Urgent alerts were sent because nobody dealt with them. */
    void sent(int n) {
        try (var lockHeld = m.write()) {
            problem = null;
            m.alert(
                    AlertKind.NOTIFY,
                    "officer",
                    n + " urgent alert(s) sent to the duty officer's phone: no officer dealt with them at a console in time");
            m.changed();
        }
    }
}
