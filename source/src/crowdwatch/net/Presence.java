package crowdwatch.net;

import java.util.function.Consumer;

/**
 * Watches over a computer this server counts on, the standby or the witness. The control room is told when it has been
 * silent for some time, again every hour while it stays away, and when it is back: otherwise nobody notices that it is gone
 * before the main server fails and nothing takes over.
 */
final class Presence {
    private static final long AGAIN = 3600 * 1_000_000_000L;

    private final long silence;
    private final String gone, back;
    private final Consumer<String> tell;
    // System.nanoTime() of the last sign of life, and of the last time the control room was told that there is none
    private long heard = System.nanoTime(), told;
    private boolean missing;

    /**
     * @param silentMillis so long it may be silent
     * @param gone         what the control room is told when it is gone
     * @param back         what it is told when it is back
     * @param tell         where that goes
     */
    Presence(long silentMillis, String gone, String back, Consumer<String> tell) {
        this.silence = silentMillis * 1_000_000;
        this.gone = gone;
        this.back = back;
        this.tell = tell;
    }

    /** It gave a sign of life. */
    void here() {
        boolean was;
        synchronized (this) {
            heard = System.nanoTime();
            was = missing;
            missing = false;
        }
        if (was) tell.accept(back);
    }

    /** Looks whether it is still there; called every few seconds. */
    void look() {
        synchronized (this) {
            long now = System.nanoTime();
            if (now - heard < silence || missing && now - told < AGAIN) return;
            missing = true;
            told = now;
        }
        tell.accept(gone);
    }

    /** @return true if it has been silent for too long */
    synchronized boolean missing() {
        return missing;
    }
}
