package crowdwatch.core;

import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Source of the current time. The monitor asks the clock instead of calling
 * LocalDateTime.now() directly, so the tests can use a fixed clock and get the same
 * results on every run (for example for the trend warning).
 * <p>
 * It is a local time, as people read it. Measure how long something took with {@link WallTime#between}, never with the
 * plain difference of two times, which is an hour wrong when the clocks change.
 */
public interface Clock {
    /** @return the current date and time */
    LocalDateTime now();

    // the real system clock, used by the application
    Clock SYSTEM = WallTime::now;
}
