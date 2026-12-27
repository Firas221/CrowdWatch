package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import java.util.Locale;

/**
 * The codes of the scouts' phones: each opens only what belongs to one unit, and a new code cancels the one before, so a
 * lost phone is shut out at once. Guarded by the lock of the {@link Accounts}; whoever calls {@link #has} holds it.
 */
final class DeviceCodes {
    private final Accounts accounts;

    DeviceCodes(Accounts accounts) {
        this.accounts = accounts;
    }

    // SHA-256 of the device code -> unit id (the codes themselves are never stored)
    AVLTree<String, String> units = new AVLTree<>();
    boolean unsaved;

    /**
     * Issues a new device code for a unit; the unit's previous code stops working.
     *
     * @return the code: 10 letters and digits, easy to type on a phone
     */
    String issue(String unit) {
        String code;
        synchronized (accounts) {
            drop(unit);
            code = readableCode();
            units.insert(Accounts.digest(code), unit);
            unsaved = true;
        }
        accounts.saved.saveQuietly();
        return code;
    }

    private boolean drop(String unit) {
        boolean had = false;
        for (String c : units.keysInOrder())
            if (units.search(c).equalsIgnoreCase(unit)) {
                units.delete(c);
                unsaved = had = true;
            }
        return had;
    }

    /** Cancels the device code of a unit. @return true if it had one */
    boolean revoke(String unit) {
        boolean had;
        synchronized (accounts) {
            had = drop(unit);
        }
        if (had) accounts.saved.saveQuietly();
        return had;
    }

    /** @return the caller for a device code, or null if the code is unknown */
    Accounts.Who who(String code) {
        if (code == null) return null;
        String k = Accounts.digest(code.trim().toUpperCase(Locale.ROOT));
        synchronized (accounts) {
            String unit = units.search(k);
            return unit == null ? null : new Accounts.Who("device " + unit, null, unit);
        }
    }

    /** @return true if the unit has a device code */
    boolean has(String unit) {
        for (String u : units.inOrder()) if (u.equalsIgnoreCase(unit)) return true;
        return false;
    }

    // 10 letters and digits that are easy to read out and to type: no 0/O and no 1/I
    String readableCode() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 10; k++) sb.append(alphabet.charAt(accounts.random.nextInt(alphabet.length())));
        return sb.toString();
    }
}
