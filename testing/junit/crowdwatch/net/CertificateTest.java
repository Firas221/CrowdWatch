package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Alert;
import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The day the HTTPS certificate ends, every phone and console is refused at once: the control room hears it before. */
class CertificateTest {
    private LocalDateTime now = LocalDateTime.of(2026, 12, 16, 10, 0);

    private static List<String> said(CrowdMonitor m) {
        List<String> out = new ArrayList<>();
        for (Alert a : m.alerts()) if (a.text.startsWith("The HTTPS certificate")) out.add(a.text);
        return out;
    }

    @Test
    void theControlRoomIsWarnedOnceADayFromTwoWeeksBefore() {
        CrowdMonitor m = new CrowdMonitor(() -> now);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        m.tick();
        m.certificateUntil(now.plusDays(15));
        m.tick();
        assertEquals(List.of(), said(m));
        assertNull(m.certificateProblem());
        now = now.plusDays(2);
        for (int k = 0; k < 5; k++, now = now.plusMinutes(1)) m.tick();
        assertEquals(1, said(m).size(), said(m).toString());
        assertEquals("The HTTPS certificate is valid only until 2026-12-31: from then on no phone and no console can connect. "
                + "Put a new one in its place and start the server again", said(m).get(0));
        now = now.plusDays(1);
        m.tick();
        assertEquals(2, said(m).size());
        now = LocalDateTime.of(2027, 1, 1, 0, 0);
        m.tick();
        assertTrue(m.certificateProblem().startsWith("The HTTPS certificate has EXPIRED on 2026-12-31"), m.certificateProblem());
        m.certificateUntil(null);
        assertNull(m.certificateProblem());
    }

    @Test
    void theEndOfACertificateIsRead(@TempDir Path dir) throws Exception {
        File ks = dir.resolve("server.p12").toFile();
        Tls.selfSigned(ks, "a-long-password".toCharArray(), "localhost");
        long days = Duration.between(LocalDateTime.now(), Tls.validUntil(ks, "a-long-password".toCharArray())).toDays();
        assertTrue(days >= 823 && days <= 825, days + " days");
        assertThrows(java.io.IOException.class, () -> Tls.validUntil(ks, "another".toCharArray()));
    }
}
