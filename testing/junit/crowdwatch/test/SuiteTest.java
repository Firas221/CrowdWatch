package crowdwatch.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The 190-case evidence suite (TestRunner) as JUnit tests: it runs in its own process in the program folder, as
 * build.sh runs it, and each case it prints becomes one JUnit test that compares the expected and the actual
 * result. A failing case is then reported by name in the JUnit report, next to the unit tests. The cases are
 * scenarios: within a part, later cases build on what the earlier ones did.
 */
class SuiteTest {
    private static final Pattern CASE = Pattern.compile(
            "^TC-(\\d+)  (.*)\\R  Expected: (.*)\\R  Actual:   (.*)\\R  Result:   (PASS|FAIL)$", Pattern.MULTILINE);

    @TestFactory
    List<DynamicTest> everyCaseOfTheEvidenceSuite() throws Exception {
        Path program = Path.of("..", "program").toAbsolutePath().normalize();
        String classes = new File(TestRunner.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .getAbsolutePath();
        Path out = Path.of("build", "suite-output.txt").toAbsolutePath();
        Files.createDirectories(out.getParent());
        Process p = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        classes + File.pathSeparator + "lib" + File.separator + "*",
                        "crowdwatch.test.TestRunner")
                .directory(program.toFile())
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .start();
        assertTrue(p.waitFor(15, TimeUnit.MINUTES), "the suite finished within 15 minutes");
        String text = Files.readString(out, StandardCharsets.UTF_8);

        List<DynamicTest> tests = new ArrayList<>();
        Matcher c = CASE.matcher(text);
        int count = 0;
        while (c.find()) {
            count++;
            String name = "TC-" + c.group(1) + "  " + c.group(2);
            String expected = c.group(3), actual = c.group(4);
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
}
