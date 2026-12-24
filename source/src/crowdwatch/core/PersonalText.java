package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes a person's data out of texts. An incident's details and contact are kept in one place, but alerts, histories,
 * radio messages and drafted announcements may repeat them; erasing them means erasing every repetition too.
 * <p>
 * Details can be as plain as "lost child". Such words are erased only in texts about their own incident, or the texts
 * of every other lost child would lose them too; a longer description or a phone number is erased wherever it stands.
 */
public final class PersonalText {
    /** Stands where personal data was erased on request. */
    public static final String ERASED = "(erased on request)";

    private final String incident;
    private final LinkedList<String> words = new LinkedList<>();
    private final String instead;

    /**
     * @param incident number of the incident the words belong to, or 0 for words to erase wherever they stand
     * @param instead  what to write in their place
     */
    public PersonalText(int incident, String instead) {
        this.incident = incident <= 0 ? null : "I" + incident;
        this.instead = instead;
    }

    // typed where there is no name to give: the server's own sentences ("tell the control room") use such words too
    private static final Pattern NOBODY = Pattern.compile(
            "(the |our )?((main |security )?control room|security room|(information|info|help|service) (desk|point))"
                    + "|none|nobody|no contact|not known|unknown",
            Pattern.CASE_INSENSITIVE);

    /** Adds a text to erase, unless it is empty, already erased, or names nobody. */
    public PersonalText add(String text) {
        if (text == null) return this;
        String t = text.trim();
        if (t.length() < 2 || t.startsWith("(erased") || t.equals(crowdwatch.model.Incident.ERASED)) return this;
        if (NOBODY.matcher(t).matches()) return this;
        words.addLast(t);
        return this;
    }

    /** @return true if there is nothing to erase */
    public boolean isEmpty() {
        return words.isEmpty();
    }

    /** @return the text without the words, where they may be erased (see the class comment); null stays null */
    public String erase(String text) {
        return text == null ? null : erase(text, incident == null || mentions(text, incident));
    }

    /** @return a text that belongs to the incident (its history, a message about it) without the words */
    public String eraseOwn(String text) {
        return text == null ? null : erase(text, true);
    }

    private String erase(String text, boolean about) {
        for (String w : words)
            if (about || specific(w))
                text = pattern(w).matcher(text).replaceAll(Matcher.quoteReplacement(instead));
        return text;
    }

    /** @return true if the text contains one of the words, upper or lower case */
    public boolean in(String text) {
        if (text != null) for (String w : words) if (pattern(w).matcher(text).find()) return true;
        return false;
    }

    // a sentence or a number that is hardly ever about somebody else
    private static boolean specific(String word) {
        return word.length() >= 15 || word.replaceAll("\\D", "").length() >= 6 || word.indexOf('@') > 0;
    }

    private static boolean mentions(String text, String incident) {
        return Pattern.compile("\\b" + incident + "\\b").matcher(text).find();
    }

    private static Pattern pattern(String word) {
        return Pattern.compile(Pattern.quote(word), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    // history lines that end with a note staff typed (Dispatch.resolve, Dispatch.reassign, OfficerActions.review)
    private static final Pattern NOTE = Pattern.compile(
            "^(Resolved after \\d+ min|Reassigned .+? -> [^ :]+|Reviewed by .+? - (?:dispatch confirmed|false alarm))"
                    + ": (?!Closed automatically: ).*?(; personal data erased)?$",
            Pattern.DOTALL);

    /** @return a history line without the note staff typed at its end: people write names and numbers there */
    public static String withoutNote(String line) {
        Matcher m = NOTE.matcher(line);
        return m.matches() ? m.group(1) + ": (note erased)" + (m.group(2) == null ? "" : m.group(2)) : line;
    }
}
