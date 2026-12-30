package crowdwatch.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The parts of the evidence suite (TestRunner, 190 cases; build.sh runs it as a whole). They must not depend on each
 * other, so each one runs on its own here, in a process and a fresh copy of the program folder of its own, and all of
 * its cases must pass. A failing case is named in the JUnit report.
 */
class SuiteTest {
    private static final Pattern CASE = Pattern.compile(
            "^TC-(\\d+)  (.*)\\R  Expected: (.*)\\R  Actual:   (.*)\\R  Result:   (PASS|FAIL)$", Pattern.MULTILINE);

    private static final Path PROGRAM =
            Path.of("..", "program").toAbsolutePath().normalize();

    @TestFactory
    List<DynamicTest> everyPartPassesOnItsOwn() throws Exception {
        Process list = suite(PROGRAM, null, "--list");
        String names = new String(list.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(list.waitFor(1, TimeUnit.MINUTES));
        List<DynamicTest> tests = new ArrayList<>();
        Map<String, Integer> cases = new TreeMap<>();
        for (String part : names.split("\\R")) {
            if (part.isBlank() || part.startsWith("Picked up")) continue;
            tests.add(DynamicTest.dynamicTest(part, () -> cases.put(part, runAlone(part))));
        }
        assertTrue(tests.size() >= 25, "the parts: " + names);
        tests.add(DynamicTest.dynamicTest(
                "together they are the whole suite",
                () -> assertEquals(
                        TestRunner.EXPECTED_CASES,
                        cases.values().stream().mapToInt(Integer::intValue).sum(),
                        cases.toString())));
        return tests;
    }

    // they said 189 for months
    @Test
    void theDocumentsNameTheNumberOfCases() throws Exception {
        Path root = PROGRAM.getParent();
        int named = 0;
        for (String f : List.of("README.md", "README.txt", "REVIEW-GUIDE.md", "testing/README.md")) {
            Matcher m = Pattern.compile("\\b(1\\d\\d)[ -](?:test[ -])?cases?\\b").matcher(Files.readString(root.resolve(f)));
            for (; m.find(); named++) assertEquals(TestRunner.EXPECTED_CASES, Integer.parseInt(m.group(1)), f + ": " + m.group());
        }
        assertTrue(named >= 3, "found " + named);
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

    /** Runs a part and returns how many cases it had. */
    private static int runAlone(String part) throws Exception {
        Path folder = freshProgramFolder(part);
        Path out = folder.resolve("output.txt");
        Process p = suite(folder, out, part);
        assertTrue(p.waitFor(10, TimeUnit.MINUTES), part + " finished");
        String text = Files.readString(out, StandardCharsets.UTF_8);
        Matcher c = CASE.matcher(text);
        int count = 0;
        while (c.find()) {
            count++;
            assertEquals(c.group(3), c.group(4), c.group(2));
            assertEquals("PASS", c.group(5), c.group(2));
        }
        assertTrue(count > 0, "the part printed its cases; see " + out);
        assertEquals(0, p.exitValue(), "exit code; see " + out);
        return count;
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
        String classes = classesOf(crowdwatch.core.CrowdMonitor.class) + File.pathSeparator + classesOf(TestRunner.class);
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        String agent = System.getProperty("crowdwatch.test.childAgent"); // under run-coverage.sh
        if (agent != null && !agent.isBlank()) cmd.add(agent);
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

    private static String classesOf(Class<?> c) throws Exception {
        return new File(c.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
    }
}
