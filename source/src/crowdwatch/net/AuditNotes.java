package crowdwatch.net;

import crowdwatch.ds.LinkedList;
import java.time.LocalDateTime;

/** Audit entries collected while the lock of the accounts is held, written once it is released. */
final class AuditNotes {
    private final Accounts accounts;
    private final LinkedList<Runnable> list = new LinkedList<>();

    AuditNotes(Accounts accounts) {
        this.accounts = accounts;
    }

    void add(LocalDateTime at, String user, String role, String action, String summary, boolean ok) {
        list.addLast(() -> accounts.record(at, user, role, action, summary, ok));
    }

    void add(LocalDateTime at, Accounts.User u, String action, String summary, boolean ok) {
        add(at, u.name, u.role.name(), action, summary, ok);
    }

    void write() {
        while (!list.isEmpty()) list.removeFirst().run();
    }
}
