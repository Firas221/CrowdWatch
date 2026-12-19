package crowdwatch.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The 190-case evidence suite (TestRunner) as JUnit tests: it runs in its own process in the program folder, as
 * build.sh runs it, and each case it prints becomes one JUnit test that compares the expected and the actual
 * result. A failing case is then reported by name in the JUnit report, next to the unit tests.
 *
 * <p>Within a part, later cases build on what the earlier ones did, but the parts do not depend on each other: each
 * part is also run on its own, in a fresh copy of the program folder, and must give the same result for every one
 * of its cases as in the whole run.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SuiteTest {
    private static final Pattern CASE = Pattern.compile(
            "^TC-(\\d+)  (.*)\\R  Expected: (.*)\\R  Actual:   (.*)\\R  Result:   (PASS|FAIL)$", Pattern.MULTILINE);

    private static final Path PROGRAM =
            Path.of("..", "program").toAbsolutePath().normalize();

    // each case of the whole run: its title, then expected and actual
    private static final Map<String, String[]> WHOLE_RUN = new LinkedHashMap<>();

    @Order(1)
    @TestFactory
    List<DynamicTest> everyCaseOfTheEvidenceSuite() throws Exception {
        Path out = Path.of("build", "suite-output.txt").toAbsolutePath();
        Files.createDirectories(out.getParent());
        Process p = suite(PROGRAM, out);
        assertTrue(p.waitFor(15, TimeUnit.MINUTES), "the suite finished within 15 minutes");
        String text = Files.readString(out, StandardCharsets.UTF_8);

        List<DynamicTest> tests = new ArrayList<>();
        Matcher c = CASE.matcher(text);
        int count = 0;
        while (c.find()) {
            count++;
            String name = "TC-" + c.group(1) + "  " + c.group(2);
            String expected = c.group(3), actual = c.group(4);
            WHOLE_RUN.put(c.group(2), new String[] {expected, actual});
            tests.add(DynamicTest.dynamicTest(name, () -> assertEquals(expected, actual)));
        }
        int found = count;
        int exit = p.exitValue();
        tests.add(DynamicTest.dynamicTest(
                "every case ran and the suite ended cleanly (see build/suite-output.txt)", () -> {
                    assertTrue(text.contains("TOTAL: " + found + " passed, 0 failed"), "the suite's total line");
                    assertTrue(found >= 190, "at least 190 cases, found " + found);
                    assertEquals(0, exit, "the suite's exit code");
                }));
        return tests;
    }

    @Order(2)
    @TestFactory
    List<DynamicTest> eachPartOnItsOwnGivesTheSameResults() throws Exception {
        assertFalse(WHOLE_RUN.isEmpty(), "the whole run comes first");
        Process list = suite(PROGRAM, null, "--list");
        String names = new String(list.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(list.waitFor(1, TimeUnit.MINUTES));
        List<DynamicTest> tests = new ArrayList<>();
        for (String part : names.split("\\R")) {
            if (part.isBlank() || part.startsWith("Picked up")) continue;
            tests.add(DynamicTest.dynamicTest(part, () -> runAlone(part)));
        }
        assertTrue(tests.size() >= 25, "the parts: " + names);
        return tests;
    }

    /**
     * One scenario that throws does not hide the others: part G is run with its SOS scenario broken on purpose; the
     * break is reported as a failure that names it, the run fails, and the six scenarios around it in the same part
     * still run and pass (15 of the part's 18 cases; the 3 missing are SOS's own).
     */
    @Test
    void aBrokenScenarioIsReportedAndTheOthersInItsPartStillRun() throws Exception {
        Path folder = freshProgramFolder("broken-scenario");
        Path out = folder.resolve("output.txt");
        Process p = suite(
                folder, out, List.of("-Dcrowdwatch.test.breakScenario=sos"), "automationScoutsSosAndEvacuation");
        assertTrue(p.waitFor(10, TimeUnit.MINUTES), "finished");
        String text = Files.readString(out, StandardCharsets.UTF_8);
        assertEquals(1, p.exitValue(), "a stopped scenario fails the run; see " + out);
        assertTrue(text.contains("SCENARIO STOPPED  sos, after 0 of its cases"), text);
        Matcher c = CASE.matcher(text);
        int count = 0;
        while (c.find()) {
            count++;
            assertEquals("PASS", c.group(5), c.group(2));
            assertFalse(c.group(2).startsWith("SOS from the control room"), "the broken scenario's cases did not run");
        }
        assertEquals(15, count, "every other scenario of the part ran: " + text);
        assertTrue(text.contains("Evacuation of a sector:"), "the scenario right after the broken one ran");
        assertTrue(text.contains("Scout device: sees its task"), "and the last one of the part");
    }

    private static void runAlone(String part) throws Exception {
        Path folder = freshProgramFolder(part);
        Path out = folder.resolve("output.txt");
        Process p = suite(folder, out, part);
        assertTrue(p.waitFor(10, TimeUnit.MINUTES), part + " finished");
        String text = Files.readString(out, StandardCharsets.UTF_8);
        Matcher c = CASE.matcher(text);
        int count = 0;
        while (c.find()) {
            count++;
            String[] whole = WHOLE_RUN.get(c.group(2));
            assertNotNull(whole, "the case is in the whole run: " + c.group(2));
            assertEquals(whole[1], c.group(4), "alone, as in the whole run: " + c.group(2));
            assertEquals("PASS", c.group(5), c.group(2));
        }
        assertTrue(count > 0, "the part printed its cases; see " + out);
        assertEquals(0, p.exitValue(), "exit code; see " + out);
    }

    /** A copy of the program folder (its scripts and service.conf) with the examples next to it, nothing else. */
    private static Path freshProgramFolder(String part) throws Exception {
        Path root = Path.of("build", "parts", part).toAbsolutePath();
        deleteTree(root);
        Path program = Files.createDirectories(root.resolve("program"));
        try (var files = Files.list(PROGRAM)) {
            for (Path f : (Iterable<Path>) files::iterator)
                if (Files.isRegularFile(f) && !f.getFileName().toString().endsWith(".jar"))
                    Files.copy(f, program.resolve(f.getFileName()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
        }
        Path examples = PROGRAM.resolveSibling("examples");
        Files.createDirectories(root.resolve("examples"));
        try (var files = Files.list(examples)) {
            for (Path f : (Iterable<Path>) files::iterator)
                if (Files.isRegularFile(f))
                    Files.copy(f, root.resolve("examples").resolve(f.getFileName()));
        }
        return program;
    }

    private static void deleteTree(Path p) throws Exception {
        if (!Files.exists(p)) return;
        try (var all = Files.walk(p)) {
            for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    /** Starts TestRunner in a folder, with the program's classes and the jars of the real program folder. */
    private static Process suite(Path folder, Path out, String... args) throws Exception {
        return suite(folder, out, List.of(), args);
    }

    /** The same, with extra Java options (system properties) for the suite. */
    private static Process suite(Path folder, Path out, List<String> options, String... args) throws Exception {
        String classes = new File(TestRunner.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .getAbsolutePath();
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(options);
        cmd.addAll(List.of(
                "-cp",
                classes + File.pathSeparator + PROGRAM.resolve("lib") + File.separator + "*",
                "crowdwatch.test.TestRunner"));
        cmd.addAll(List.of(args));
        ProcessBuilder b = new ProcessBuilder(cmd).directory(folder.toFile()).redirectErrorStream(true);
        if (out != null) b.redirectOutput(out.toFile());
        return b.start();
    }
}
