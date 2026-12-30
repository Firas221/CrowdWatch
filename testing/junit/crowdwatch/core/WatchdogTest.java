package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A server whose computer fell asleep took no SOS, and nobody heard of that. */
class WatchdogTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 2, 0);
    long millis = 1_000_000;
    CrowdMonitor m;
    Watchdog w;

    @BeforeEach
    void start() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(
                VenueProfile.parse("venue: V\ncode: v\narea: H | Hall | S | HALL | 100\nunit: U1 | One | H\nunit: U2 | Two | H\n"),
                true);
        w = new Watchdog(m, () -> millis);
    }

    private void after(int seconds) {
        time = time.plusSeconds(seconds);
        millis += seconds * 1000L;
        w.check();
    }

    private Alert slept() {
        for (Alert a : m.alerts()) if (a.text.contains("SLEPT")) return a;
        return null;
    }

    @Test
    void theControlRoomHearsThatTheComputerSlept() {
        w.check();
        for (int k = 0; k < 10; k++) after(15);
        after(90);
        assertNull(slept(), "a computer with much to do is late now and then");
        after(35 * 60);
        Alert a = slept();
        assertNotNull(a);
        assertEquals(AlertKind.DELIVERY, a.kind, "one of those that sound");
        assertTrue(a.text.startsWith("THE SERVER'S COMPUTER SLEPT for 35 min, since 16/12 02:04 (or its clock was put forward):"), a.text);
        int n = m.alerts().size();
        after(15);
        assertEquals(n, m.alerts().size(), "once");
    }

    @Test
    void aFirstCheckLongAfterTheStartIsNoSleep() {
        after(10 * 60);
        assertNull(slept());
    }

    // when it wakes up, no phone has asked for half an hour: that says nothing about the phones
    @Test
    void afterThatThePhonesGetTimeToComeBack() {
        w.check();
        for (int k = 0; k < 8; k++) {
            m.devicePoll("U1");
            m.devicePoll("U2");
            after(15);
        }
        after(35 * 60);
        assertEquals(0, m.silentPhones());
        m.devicePoll("U1");
        after(15);
        assertEquals(0, m.silentPhones());
        for (int k = 0; k < 4; k++) {
            m.devicePoll("U1");
            after(15);
        }
        assertEquals(1, m.silentPhones(), "U2 did not come back");
    }

    @Test
    void theClockOfTheWatchIsNotTheVenuesClock() {
        w.check();
        time = time.plusHours(1); // summer time begins
        millis += 15_000;
        w.check();
        assertNull(slept());
    }
}
