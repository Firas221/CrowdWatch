package crowdwatch.core;

import crowdwatch.model.Enums.AlertKind;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Warns in time that the server's HTTPS certificate runs out. From that moment on every browser refuses the server: all
 * phones and consoles would be cut off at once, and nobody would know why.
 */
final class CertificateWatch {
    /** Days before the end that the warnings begin. */
    static final int DAYS = 14;

    private final CrowdMonitor m;
    private volatile LocalDateTime until;
    private LocalDate said;

    CertificateWatch(CrowdMonitor m) {
        this.m = m;
    }

    /** @param end the certificate's last moment, or null without HTTPS */
    void until(LocalDateTime end) {
        until = end;
        said = null;
    }

    /** Tells the control room, once a day (call it with the monitor's lock held). */
    void check(LocalDateTime now) {
        String problem = problem(now);
        if (problem == null || now.toLocalDate().equals(said)) return;
        said = now.toLocalDate();
        m.alert(AlertKind.SYSTEM, "certificate", problem + ". Put a new one in its place and start the server again");
    }

    /** @return what is wrong with the certificate, or null while it is valid for long enough */
    String problem(LocalDateTime now) {
        LocalDateTime end = until;
        if (end == null || now.isBefore(end.minusDays(DAYS))) return null;
        return now.isBefore(end)
                ? "The HTTPS certificate is valid only until " + end.toLocalDate() + ": from then on no phone and no console can connect"
                : "The HTTPS certificate has EXPIRED on " + end.toLocalDate() + ": phones and consoles cannot connect any more";
    }
}
