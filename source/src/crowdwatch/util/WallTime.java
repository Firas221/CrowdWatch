package crowdwatch.util;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;

/**
 * Real time between two readings of the venue's clock.
 * <p>
 * CrowdWatch keeps local times, because that is what people read on a wall, in a report and in a venue file. A local
 * clock jumps twice a year in most countries, so the plain difference of two local times is an hour wrong across the
 * change: in autumn a task nobody answered got its reminder an hour late, in spring every sensor looked an hour
 * silent. Every timer therefore measures with {@link #between}, which counts the time that really went by.
 * <p>
 * In autumn one hour happens twice, and 02:30 alone does not say which one is meant. {@link #now()} marks the second
 * one: its times are whole microseconds, plus one nanosecond in the repeated hour. The mark survives the database
 * (which keeps nanoseconds) and shows nowhere, as times are printed without them. A time without the mark, from a
 * test or an older version, counts as the first of the two.
 */
public final class WallTime {
    private WallTime() {}

    /** @return the local time now, marked if it is in the second pass of the hour that is repeated in autumn */
    public static LocalDateTime now() {
        return local(ZonedDateTime.now());
    }

    /** @return the local time of a moment, marked if it is in the second pass of a repeated hour */
    public static LocalDateTime local(ZonedDateTime moment) {
        LocalDateTime t = moment.toLocalDateTime().truncatedTo(ChronoUnit.MICROS);
        boolean second = !moment.getOffset().equals(moment.withEarlierOffsetAtOverlap().getOffset());
        return second ? t.plusNanos(1) : t;
    }

    /** @return the minute a time is in, with the mark of the repeated hour kept, so the two passes stay apart */
    public static LocalDateTime minute(LocalDateTime t) {
        LocalDateTime m = t.truncatedTo(ChronoUnit.MINUTES);
        return marked(t) ? m.plusNanos(1) : m;
    }

    /** @return the time that really passed from one reading of the clock to another (negative if {@code to} is earlier) */
    public static Duration between(LocalDateTime from, LocalDateTime to) {
        Calm c = calm();
        // no clock change near either time: the plain difference is right, and quick
        if (c.holds(from) && c.holds(to)) return Duration.between(from, to);
        return between(from, to, c.zone);
    }

    static Duration between(LocalDateTime from, LocalDateTime to, ZoneId zone) {
        return Duration.between(at(from, zone), at(to, zone));
    }

    /** @return the reading of the clock a real length of time after another reading */
    public static LocalDateTime plus(LocalDateTime from, Duration length) {
        Calm c = calm();
        LocalDateTime plain = from.plus(length);
        return c.holds(from) && c.holds(plain) ? plain : plus(from, length, c.zone);
    }

    static LocalDateTime plus(LocalDateTime from, Duration length, ZoneId zone) {
        return local(at(from, zone).plus(length));
    }

    /** @return true if {@code a} is really later than {@code b} */
    public static boolean after(LocalDateTime a, LocalDateTime b) {
        return compare(a, b) > 0;
    }

    /** Orders times as they happened: negative if {@code a} came first, 0 if they are the same moment. */
    public static int compare(LocalDateTime a, LocalDateTime b) {
        return between(b, a).compareTo(Duration.ZERO);
    }

    /** @return seconds since 1970, for authenticator codes */
    public static long epochSecond(LocalDateTime t) {
        return epochSecond(t, ZoneId.systemDefault());
    }

    static long epochSecond(LocalDateTime t, ZoneId zone) {
        return at(t, zone).toEpochSecond();
    }

    private static boolean marked(LocalDateTime t) {
        return t.getNano() % 1000 == 1;
    }

    // a time in the hour that is skipped in spring counts from the new offset, as the clock then shows
    private static ZonedDateTime at(LocalDateTime t, ZoneId zone) {
        ZonedDateTime z = t.atZone(zone);
        return marked(t) ? z.withLaterOffsetAtOverlap() : z;
    }

    /** Local times between two clock changes of a zone, where the plain difference of two times is right. */
    private record Calm(ZoneId zone, LocalDateTime from, LocalDateTime to) {
        boolean holds(LocalDateTime t) {
            return !t.isBefore(from) && t.isBefore(to);
        }
    }

    // the calm stretch around now, worked out again when it is over or the computer's time zone was changed
    private static volatile Calm current;

    private static Calm calm() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(zone);
        Calm c = current;
        if (c == null || !c.zone.equals(zone) || !c.holds(now)) current = c = calmAround(now.atZone(zone));
        return c;
    }

    private static Calm calmAround(ZonedDateTime now) {
        ZoneRules r = now.getZone().getRules();
        ZoneOffsetTransition before = r.previousTransition(now.toInstant().plusSeconds(1)),
                after = r.nextTransition(now.toInstant());
        // a day's distance from both changes, so that no time in a skipped or repeated hour is in the stretch
        return new Calm(
                now.getZone(),
                before == null ? LocalDateTime.MIN : before.getDateTimeAfter().plusDays(1),
                after == null ? LocalDateTime.MAX : after.getDateTimeBefore().minusDays(1));
    }
}
