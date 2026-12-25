package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import java.time.LocalDateTime;

/** The monitor's alerts, newest first, numbered in order; only the newest {@link CrowdMonitor#MAX_ALERTS} are kept. */
final class AlertLog {
    private final LinkedList<Alert> alerts = new LinkedList<>();
    // the number of the newest alert so far (numbers keep counting up across venue reloads)
    private long number;

    LinkedList<Alert> list() {
        return alerts;
    }

    /** @return the number of the newest alert so far */
    long newest() {
        return number;
    }

    void clear() {
        alerts.clear();
    }

    /** Adds a loaded alert at the back; new alerts are numbered after the highest loaded one. */
    void restore(Alert a) {
        alerts.addLast(a);
        number = Math.max(number, a.number);
    }

    /** @return a new alert, now at the front; the oldest is dropped if the log is full */
    Alert add(LocalDateTime time, AlertKind kind, String ref, String text) {
        Alert a = new Alert(++number, time, kind, ref, text);
        alerts.addFirst(a);
        if (alerts.size() > CrowdMonitor.MAX_ALERTS) alerts.removeLast();
        return a;
    }
}
