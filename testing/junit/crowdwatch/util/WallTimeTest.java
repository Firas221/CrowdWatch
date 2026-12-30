package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real time between local times across the two clock changes of a year (Berlin: 25 October 2026, 28 March 2027). */
class WallTimeTest {
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private final TimeZone before = TimeZone.getDefault();

    @BeforeEach
    void inBerlin() {
        TimeZone.setDefault(TimeZone.getTimeZone(BERLIN));
    }

    @AfterEach
    void back() {
        TimeZone.setDefault(before);
    }

    // the local time of a moment, as the program's clock gives it
    private static LocalDateTime clock(String instant) {
        return WallTime.local(Instant.parse(instant).atZone(BERLIN));
    }

    @Test
    void anOrdinaryDayIsThePlainDifference() {
        LocalDateTime a = LocalDateTime.of(2026, 12, 23, 9, 0), b = LocalDateTime.of(2026, 12, 23, 11, 30);
        assertEquals(Duration.ofMinutes(150), WallTime.between(a, b));
        assertEquals(Duration.ofMinutes(-150), WallTime.between(b, a));
        assertEquals(b, WallTime.plus(a, Duration.ofMinutes(150)));
    }

    @Test
    void whenTheClocksGoBackTheRepeatedHourCounts() {
        LocalDateTime first = clock("2026-10-25T00:59:00Z"), second = clock("2026-10-25T01:01:00Z");
        assertEquals("02:59", first.toLocalTime().toString());
        assertEquals(2, second.getHour(), "the clock reads two o'clock again");
        assertTrue(second.isBefore(first), "and so earlier than two minutes ago");
        assertEquals(Duration.ofMinutes(2), WallTime.between(first, second).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertTrue(WallTime.after(second, first));
        assertTrue(WallTime.compare(first, second) < 0);
    }

    @Test
    void theSameReadingInBothPassesIsAnHourApart() {
        LocalDateTime first = clock("2026-10-25T00:30:00Z"), second = clock("2026-10-25T01:30:00Z");
        assertNotEquals(first, second);
        assertEquals(first.withNano(0), second.withNano(0), "people read the same time");
        assertEquals(60, WallTime.between(first, second).toMinutes());
        assertNotEquals(WallTime.minute(first), WallTime.minute(second), "their minutes stay apart");
        assertEquals(3600, WallTime.epochSecond(second) - WallTime.epochSecond(first));
        assertEquals(Instant.parse("2026-10-25T01:30:00Z").getEpochSecond(), WallTime.epochSecond(second));
    }

    @Test
    void whenTheClocksGoForwardTheSkippedHourDoesNotCount() {
        LocalDateTime a = clock("2027-03-28T00:59:00Z"), b = clock("2027-03-28T01:01:00Z");
        assertEquals("01:59", a.toLocalTime().toString());
        assertEquals("03:01", b.toLocalTime().toString());
        assertEquals(2, WallTime.between(a, b).toMinutes());
    }

    @Test
    void addingRealTimeAcrossAChangeReadsTheClockAfterIt() {
        assertEquals(clock("2027-03-28T01:30:00Z"), WallTime.plus(clock("2027-03-28T00:30:00Z"), Duration.ofHours(1)));
        assertEquals(clock("2026-10-25T01:30:00Z"), WallTime.plus(clock("2026-10-25T00:30:00Z"), Duration.ofHours(1)));
    }

    @Test
    void theClockIsInWholeMicrosecondsAndUnmarkedOutsideTheRepeatedHour() {
        assertEquals(0, WallTime.local(Instant.parse("2026-07-01T10:00:00.123456789Z").atZone(BERLIN)).getNano() % 1000);
        LocalDateTime now = WallTime.now();
        assertFalse(now.getNano() % 1000 > 1);
    }

    @Test
    void aTimeZoneChangedWhileRunningIsFollowed() {
        LocalDateTime a = LocalDateTime.of(2026, 10, 25, 1, 30), b = LocalDateTime.of(2026, 10, 25, 3, 30);
        assertEquals(180, WallTime.between(a, b).toMinutes(), "Berlin repeats an hour in between");
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Riyadh"));
        assertEquals(120, WallTime.between(a, b).toMinutes(), "Riyadh never changes its clocks");
    }
}
