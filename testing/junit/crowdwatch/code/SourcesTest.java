package crowdwatch.code;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Checks on the program's own source files that no compiler makes. */
class SourcesTest {
    static final Path SOURCES = Path.of("../source/src");
    private static final Pattern DOC = Pattern.compile("/\\*\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern IMPORT = Pattern.compile("(?m)^import (?:static )?[\\w.]+\\.(\\w+);$");

    private static List<Path> sources() throws IOException {
        try (Stream<Path> all = Files.walk(SOURCES)) {
            return all.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    // members had been moved and left their explanation behind, so it stood above something else or above nothing
    @Test void everyDocCommentStandsAboveWhatItExplains() throws IOException {
        List<String> left = new ArrayList<>();
        for (Path p : sources()) {
            String s = Files.readString(p).replace("\r\n", "\n");
            for (Matcher m = DOC.matcher(s); m.find(); ) {
                String after = s.substring(m.end());
                boolean gap = after.matches("(?s)[ \\t]*\\n[ \\t]*\\n.*");
                String next = after.stripLeading();
                if (gap || next.startsWith("/*") || next.startsWith("//") || next.startsWith("}") || next.isEmpty())
                    left.add(p.getFileName() + ": " + m.group().replaceAll("\\s+", " "));
            }
        }
        assertTrue(sources().size() > 90, "the sources were found");
        assertEquals(List.of(), left);
    }

    @Test void noImportIsLeftOver() throws IOException {
        List<String> left = new ArrayList<>();
        for (Path p : sources()) {
            String s = Files.readString(p), code = s.replaceAll("(?m)^import .*;$", "");
            for (Matcher m = IMPORT.matcher(s); m.find(); )
                if (!Pattern.compile("\\b" + m.group(1) + "\\b").matcher(code).find()) left.add(p.getFileName() + ": " + m.group());
        }
        assertEquals(List.of(), left);
    }
}
