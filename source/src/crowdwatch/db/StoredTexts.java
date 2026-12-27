package crowdwatch.db;

import java.util.function.Supplier;

/** Reads encrypted texts back; one that cannot be read becomes {@link #UNREADABLE} and is counted. */
final class StoredTexts {
    /** Shown for a stored text that cannot be read any more. */
    static final String UNREADABLE = "(this text cannot be read any more)";

    // the cipher is only made when a text is encrypted: a venue without personal data needs no key
    private final Supplier<FieldCipher> cipher;
    int read, unreadable;

    StoredTexts(Supplier<FieldCipher> cipher) {
        this.cipher = cipher;
    }

    String read(String stored) {
        if (stored == null || !stored.startsWith(FieldCipher.PREFIX)) return stored;
        try {
            String text = cipher.get().decrypt(stored);
            read++;
            return text;
        } catch (IllegalStateException e) {
            unreadable++;
            return UNREADABLE;
        }
    }
}
