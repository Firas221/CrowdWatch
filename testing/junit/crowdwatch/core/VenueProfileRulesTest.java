package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The venue file: every value that is read, and every mistake, which is refused with its line number. */
class VenueProfileRulesTest {
    // line 1 is the area, so the line under test is line 2
    private static final String AREA = "area: A | Area A | Ground | HALL | 100\n";

    private static VenueProfile parse(String line) {
        return VenueProfile.parse(AREA + line + "\n");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {
        "just words;                        expected 'keyword: value'",
        "colour: red;                       unknown keyword 'colour'",
        "thresholds: 60 80;                 thresholds need 3 numbers",
        "thresholds: 60 80 x;               expected a whole number, got 'x'",
        "thresholds: 80 60 95;              thresholds must rise",
        "thresholds: 0 60 95;               thresholds must rise",
        "thresholds: 60 95 95;              thresholds must rise",
        "density: 1 2;                      expected at least 3 fields",
        "density: 1 a 3;                    density needs three numbers",
        "density: 0 2 3;                    density must rise",
        "density: 2 2 3;                    density must rise",
        "density: 1 3 3;                    density must rise",
        "reinforce: -1 2;                   reinforce numbers must be 0-50",
        "reinforce: 3 2;                    reinforce numbers must be 0-50",
        "reinforce: 2 51;                   reinforce numbers must be 0-50",
        "reinforce: x 2;                    reinforce needs two numbers",
        "auto: CROWD LOW;                   auto level must be HIGH or CRITICAL",
        "ack: 0;                            expected a positive number of minutes",
        "ack: soon;                         expected a positive number of minutes",
        "holdflow: maybe;                   expected on or off",
        "notify: ftp://gateway;             notify needs the http:// or https://",
        "camera: A file://cam;              camera needs an http:// or https://",
        "size: A 0;                         size must be a positive number of square metres",
        "scale: 0;                          scale must be a positive number",
        "scale: wide;                       scale must be a positive number",
        "pos: A 0 0 10 x;                   expected a number, got 'x'",
        "shape: A 0 0 10 0;                 shape needs an area and at least 3 points",
        "shape: A 0 0 10 0 10 10 5;         shape needs an area and at least 3 points",
        "event: 7pm | 30 | A | Show;        event time must be HH:MM",
        "event: 19:75 | 30 | A | Show;      Not a time of day: 19:75",
        "shift: 7:00 noon;                  shift times must be HH:MM",
        "shift: 24:00;                      Not a time of day: 24:00",
        "feed: ftp /data;                   feed",
        "lost: 5;                           expected at least 2 fields"
    })
    void aMistakeIsRefusedWithItsLineNumber(String line, String message) {
        String got = assertThrows(IllegalArgumentException.class, () -> parse(line)).getMessage();
        assertTrue(got.startsWith("Line 2: "), got);
        assertTrue(got.contains(message), got);
    }

    // the database keeps 20 characters of a unit's ID: two that are the same so far were one there, and no save worked
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {
        "unit: STEWARD-NORTH-GATE-1A | Steward | A;     a unit's ID can have at most 20 characters, not 21",
        "code: %40x;                                    the venue's code can have at most 40 characters, not 41",
        "area: %40x | Area | Ground | HALL | 100;       an area's ID can have at most 40 characters, not 41",
        "category: %40x | Label | HIGH;                 a category's code can have at most 40 characters, not 41",
        "unit: S1 | Steward | A | Arabic, %40x;         a skill can have at most 40 characters, not 41"
    })
    void anIdTheDatabaseWouldCutIsRefusedInAFile(String line, String message, @TempDir Path dir) throws Exception {
        line = line.replace("%40", "y".repeat(40));
        Path f = Files.writeString(dir.resolve("long.venue"), AREA + line + "\n");
        String got = assertThrows(IllegalArgumentException.class, () -> VenueProfile.fromFile(f)).getMessage();
        assertTrue(got.startsWith("Line 2: " + message), got);
        VenueProfile saved = parse(line); // a venue that was saved with it is still read
        assertThrows(IllegalArgumentException.class, saved::checked);
        Files.writeString(f, AREA + line.replace("yx", "y").replace("1A", "1") + "\n");
        assertDoesNotThrow(() -> VenueProfile.fromFile(f));
    }

    @Test
    void aVenueNeedsAnArea() {
        assertThrows(IllegalArgumentException.class, () -> VenueProfile.parse("venue: Empty\n"));
    }

    @Test
    void blankLinesAndCommentsAreSkipped() {
        assertDoesNotThrow(() -> VenueProfile.parse("# a comment\n\n" + AREA));
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource({"on, true", "yes, true", "TRUE, true", "off, false", "no, false", "false, false"})
    void onAndOffHaveTheirUsualSpellings(String value, boolean expected) {
        assertEquals(expected, parse("holdflow: " + value).holdFlow);
    }

    @Test
    void theArchiveTimeIsInHoursUnlessItSaysMinutes() {
        assertEquals(3 * 60, parse("archive: 3h").archiveMinutes);
        assertEquals(3 * 60, parse("archive: 3").archiveMinutes);
        assertEquals(45, parse("archive: 45m").archiveMinutes);
    }

    @Test
    void sendingAheadCanBeSwitchedOff() {
        assertEquals(0, parse("preposition: off").prepositionMinutes);
        assertEquals(20, parse("preposition: 20").prepositionMinutes);
    }

    @Test
    void autoDispatchMayAlsoActOnTheTrend() {
        VenueProfile p = parse("auto: CROWD critical trend");
        assertEquals("CROWD", p.autoCategory);
        assertEquals("CRITICAL", p.autoLevel);
        assertTrue(p.autoOnTrend);
        assertFalse(parse("auto: CROWD HIGH").autoOnTrend);
    }

    @Test
    void theNotifyGatewayHasAnAddressAndAtLeastAMinuteBetweenMessages() {
        VenueProfile p = parse("notify: https://sms.example/send 3");
        assertEquals("https://sms.example/send", p.notifyUrl);
        assertEquals(3, p.notifyMinutes);
    }

    @Test
    void exitsOutdoorAreasAndReinforcementSkillsAreReadAsLists() {
        VenueProfile p = parse("exit: a  b");
        assertEquals("A -> B", p.exits.toString().replaceAll("[\\[\\]]", ""));
        assertEquals("A -> B", parse("outdoor: a b").outdoor.toString().replaceAll("[\\[\\]]", ""));
        assertEquals(
                "first-aid -> security",
                parse("reinforceskills: first-aid, security").reinforceSkills.toString().replaceAll("[\\[\\]]", ""));
    }

    @Test
    void aShapeGivesTheAreaItsBoxAndReplacesAPosLine() {
        VenueProfile p = VenueProfile.parse(AREA + "pos: A 0 0 5 5\nshape: A 10 10 30 10 20 40\n");
        assertEquals(1, p.positions.size());
        assertArrayEquals(new String[] {"A", "10", "10", "20", "30"}, p.positions.get(0));
    }

    @Test
    void aPosLineAfterAShapeDoesNotReplaceIt() {
        VenueProfile p = VenueProfile.parse(AREA + "shape: A 10 10 30 10 20 40\npos: A 0 0 5 5\n");
        assertEquals("10", p.positions.get(0)[1]);
    }

    @Test
    void timesAreWrittenWithALeadingZero() {
        assertEquals("07:30", VenueProfile.time("7:30"));
        assertEquals("23:59", VenueProfile.time("23:59"));
        assertThrows(IllegalArgumentException.class, () -> VenueProfile.time("12:60"));
    }

    @Test
    void anUnknownBuiltInVenueIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> VenueProfile.builtIn("moon"));
    }
}
