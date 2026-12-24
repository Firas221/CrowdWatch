package crowdwatch.gui;

import crowdwatch.core.Clock;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.util.Log;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The venue a program is started with: the code of a built-in one, or a venue file.
 * <p>
 * A typing mistake in the file, or a file that is gone, must not leave a venue without its server after a power cut at
 * night. So the data folder remembers which venue every file was used for. If the file cannot be used, the program starts
 * with the layout in that venue's database, and the control room is told why.
 *
 * @param venue the venue; {@link VenueProfile#problem()} says why its file cannot be used
 * @param news  what the control room must know about the choice, or null
 */
public record VenueChoice(VenueProfile venue, String news) {
    // lines "code<TAB>file", the newest first
    private static final String USED = "venue-files.txt";
    private static final int KEPT = 50;

    /**
     * @param arg airport, stadium, umrah or the path of a venue file
     * @throws IllegalArgumentException if the file cannot be used and nobody knows for which venue it was
     */
    public static VenueChoice of(String arg) {
        for (String code : VenueProfile.BUILT_IN)
            if (code.equalsIgnoreCase(arg)) return new VenueChoice(VenueProfile.builtIn(code), null);
        Path file = Path.of(arg).toAbsolutePath().normalize();
        String before = usedFor(file);
        VenueProfile p;
        try {
            p = VenueProfile.fromFile(file);
            new CrowdMonitor(Clock.SYSTEM).loadVenue(p, true); // the mistakes that only show when it is put together
        } catch (IOException | RuntimeException e) {
            String why = reason(file, e), code = before != null ? before : codeIn(file);
            if (code == null) throw new IllegalArgumentException("the venue file " + file + " cannot be used: " + why, e);
            return new VenueChoice(VenueProfile.unusable(code, why), null);
        }
        if (p.code.equals(before)) return new VenueChoice(p, null);
        remember(file, p.code);
        // a slip in the code line: the venue would come up with sample data, as if nothing had ever happened
        boolean another = before != null && App.hasDatabase(before) && !App.hasDatabase(p.code);
        return new VenueChoice(
                p,
                another
                        ? "The venue file has another code now, " + p.code + " instead of " + before + ": this is a new venue with "
                                + "a database of its own. If that was a slip, put the code back and start again"
                        : null);
    }

    private static String reason(Path file, Exception e) {
        if (e instanceof NoSuchFileException) return "there is no file " + file;
        if (e instanceof AccessDeniedException) return "the file " + file + " may not be read";
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    // the code: line of a file with a mistake somewhere else
    private static String codeIn(Path file) {
        try {
            for (String line : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\\R")) {
                String l = line.trim().toLowerCase(Locale.ROOT);
                if (l.startsWith("code:") && l.length() > 5) return l.substring(5).trim();
            }
        } catch (IOException e) {
            // then nobody knows
        }
        return null;
    }

    private static List<String> used() {
        Path f = App.data(USED);
        try {
            return Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8) : List.of();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String usedFor(Path file) {
        for (String line : used()) if (line.endsWith("\t" + file)) return line.substring(0, line.indexOf('\t'));
        return null;
    }

    private static void remember(Path file, String code) {
        List<String> lines = new ArrayList<>();
        lines.add(code + "\t" + file);
        for (String line : used()) if (!line.endsWith("\t" + file) && lines.size() < KEPT) lines.add(line);
        try {
            SafeFile.write(App.data(USED), String.join("\n", lines) + "\n");
        } catch (IOException e) {
            Log.warn("which venue " + file + " is for could not be written down (" + e.getMessage() + ")");
        }
    }
}
