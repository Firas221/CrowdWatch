package crowdwatch.net;

import crowdwatch.ds.LinkedList;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes passwords and personal data out of audit entries that versions before 2.5 wrote: they kept every parameter of a
 * request, also the current password of someone changing it, and the description and phone number of a lost person.
 * <p>
 * Entries are linked by their hashes ({@link AuditChain}), so an entry cannot simply be changed. A cleaned entry keeps
 * its old hash, which the entry after it still vouches for, and gets a seal over its new content, made with the same
 * key. Whoever changes a cleaned entry without the key is found out like anyone changing another one.
 */
public final class AuditCleaner {
    // parameters whose value must not be in the log, up to the next parameter, the result or the end
    private static final Pattern HIDDEN = Pattern.compile(
            "(?<=^| )(current|code|photo|details|contact|text|note|reason|find)="
                    + "(?!\\((?:removed|\\d+ characters)\\)(?: [a-z]+=| -> |$))(.*?)(?= [a-z]+=| -> |$)", Pattern.DOTALL);
    // what a found person was compared with: descriptions of other persons
    private static final Pattern COMPARED = Pattern.compile(" Compare with: .*$", Pattern.DOTALL);
    private static final String REMOVED = "(removed)";
    private static final String DONE = "cleaned";

    private AuditCleaner() {}

    /** @return a summary without passwords and personal data; the same text if it held none */
    static String clean(String summary) {
        if (summary == null) return null;
        Matcher m = HIDDEN.matcher(summary);
        StringBuilder sb = new StringBuilder();
        while (m.find())
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + "=" + (m.group(2).isEmpty() ? "" : REMOVED)));
        m.appendTail(sb);
        return COMPARED.matcher(sb).replaceAll("");
    }

    /** @return the entry cleaned and sealed, or null if there is nothing to clean */
    public static Accounts.Entry clean(byte[] key, Accounts.Entry e) {
        String summary = e.seal == null ? clean(e.summary) : e.summary;
        if (summary == null || summary.equals(e.summary)) return null;
        Accounts.Entry bare =
                new Accounts.Entry(e.seq, e.at, e.user, e.role, e.action, summary, e.ok, e.prev, e.hash, null);
        return new Accounts.Entry(
                e.seq, e.at, e.user, e.role, e.action, summary, e.ok, e.prev, e.hash, AuditChain.seal(key, bare));
    }

    /** Cleans a venue's daily files, once. @return how many entries were changed */
    public static int files(Path folder, byte[] key) throws IOException {
        Path done = folder.resolve(DONE);
        if (Files.exists(done)) return 0;
        Files.createDirectories(folder); // a new venue has nothing old, and what is written from now on is no longer looked at
        int n = SafeFile.rewrite(folder, "audit-*.log", line -> {
            String end = line.endsWith("\r") ? "\r" : "";
            String text = line.substring(0, line.length() - end.length());
            Accounts.Entry e = AuditChain.parse(text);
            // a line from before entries were linked has no hash to keep
            if (e == null) return clean(text) + end;
            Accounts.Entry c = clean(key, e);
            return c == null ? line : AuditChain.line(c) + end;
        });
        SafeFile.write(done, "No entry of an earlier version holds passwords or personal data any more.\n");
        return n;
    }

    /**
     * @return the users whose password of today can be read in entries that are about to be cleaned (they must choose a
     *         new one, as officers could read it)
     */
    public static LinkedList<String> exposed(LinkedList<Accounts.Entry> entries, Accounts acc) {
        LinkedList<String> out = new LinkedList<>();
        for (Accounts.Entry e : entries) {
            if (!e.action.equals("password") || e.seal != null || out.contains(e.user)) continue;
            Matcher m = HIDDEN.matcher(e.summary);
            while (m.find())
                if (m.group(1).equals("current") && acc.passwords.isPassword(e.user, m.group(2))) {
                    out.addLast(e.user);
                    break;
                }
        }
        return out;
    }
}
