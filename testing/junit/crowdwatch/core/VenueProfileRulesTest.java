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
        "ack: 0;                            expected a whole number above 0, got '0'",
        "ack: soon;                         expected a whole number above 0, got 'soon'",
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

    // each of these was taken as it was: the unit was not there, the area never crowded, and nobody was told
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
        "area: C | Cafe | S | SHOP | many;              expected a whole number, got 'many'",
        "area: C | Cafe | S | SHOP | 0;                 the capacity of an area must be at least 1",
        "area: C | Cafe | S | SHOP | -5;                the capacity of an area must be at least 1",
        "area: b | Twice | S | SHOP | 5;                the area ID B is used twice (first in line 3)",
        "area: | Cafe | S | SHOP | 5;                   an area needs an ID and a name",
        "area: C | | S | SHOP | 5;                      an area needs an ID and a name",
        "area: C | Cafe | S | SHOP | 5 | restrcted;     expected 'restricted' or nothing, got 'restrcted'",
        "area: %40x | Area | S | SHOP | 5;              an area's ID can have at most 40 characters, not 41",
        "link: A X 2;                                   unknown area X",
        "link: A A 2;                                   an area cannot be linked to itself",
        "link: B A 3;                                   B and A are linked twice (first in line 4)",
        "category: FIRE | Fire | URGENT;                the priority must be CRITICAL, HIGH, NORMAL or LOW, not 'URGENT'",
        "category: med | Twice | LOW;                   the category code MED is used twice (first in line 5)",
        "category: | Fire | LOW;                        a category needs a code and a name",
        "category: LOST | Lost | HIGH | x | personel;   expected 'personal' or nothing, got 'personel'",
        "category: %40x | Label | HIGH;                 a category's code can have at most 40 characters, not 41",
        "unit: U2 | Unit | LOBY | first-aid;            unknown area LOBY",
        "unit: u1 | Twice | A;                          the unit ID U1 is used twice (first in line 6)",
        "unit: U2 | | A;                                a unit needs an ID and a name",
        "unit: U2 | Unit | A | x | 25:00-08:00;         working hours must be HH:MM-HH:MM, not '25:00-08:00'",
        "unit: U2 | Unit | A | x | mornings;            working hours must be HH:MM-HH:MM, not 'mornings'",
        "unit: STEWARD-NORTH-GATE-1A | Steward | A;     a unit's ID can have at most 20 characters, not 21",
        "unit: U2 | Steward | A | Arabic, %40x;         a skill can have at most 40 characters, not 41",
        "occupancy: A many;                             expected a whole number, got 'many'",
        "occupancy: A -3;                               a count cannot be negative",
        "occupancy: X 5;                                unknown area X",
        "exit: B X;                                     unknown area X",
        "outdoor: X;                                    unknown area X",
        "meeting: X;                                    unknown area X",
        "camera: X http://camera.local/1;               unknown area X",
        "size: X 50;                                    unknown area X",
        "pos: X 1 1 5 5;                                unknown area X",
        "shape: X 0 0 9 0 9 9;                          unknown area X",
        "exitflow: A 60;                                A is not on the exit: line",
        "zone: F1 | A X;                                unknown area X",
        "event: 19:00 | 30 | X | Show;                  no area, sector or fire zone called X",
        "eventoffset: 60;                               eventoffset must be smaller than the lowest threshold (50)",
        "auto: FIRE HIGH;                               the category FIRE is not defined",
        "gateway: radio.local;                          gateway needs an http:// or https:// address",
        "gateway: http:///no-host;                      'http:///no-host' is not a valid address",
        "notify: https://sms.local/[x];                 'https://sms.local/[x]' is not a valid address",
        "feed: tcp many;                                'many' is not a port number",
        "feed: tcp 70000;                               '70000' is not a port number",
        "feed: poll sensors.local;                      feed: poll needs an http:// or https:// address",
        "feed: folder counts often;                     expected the seconds from one look to the next, got 'often'",
        "code: %40x;                                    the venue's code can have at most 40 characters, not 41"
    })
    void whatCouldNotBeMeantIsRefusedInAFile(String line, String message, @TempDir Path dir) throws Exception {
        String text = AREA + "\narea: B | Gate | S | GATE | 100\nlink: A B 2\ncategory: MED | Medical | CRITICAL | first-aid\n"
                + "unit: U1 | Medic | A | first-aid\nexit: B\n" + line.replace("%40", "y".repeat(40)) + "\n";
        Path f = Files.writeString(dir.resolve("wrong.venue"), text);
        String got = assertThrows(IllegalArgumentException.class, () -> VenueProfile.fromFile(f)).getMessage();
        assertTrue(got.startsWith("Line 8: " + message), got);
    }

    @Test
    void whatIsRightIsNotRefused(@TempDir Path dir) throws Exception {
        for (String code : VenueProfile.BUILT_IN) assertDoesNotThrow(() -> VenueProfile.builtIn(code).checked(), code);
        assertDoesNotThrow(() -> VenueProfile.fromFile(Path.of("..", "examples", "template.venue")));
        String longest = "y".repeat(40);
        Path f = Files.writeString(dir.resolve("right.venue"), """
            unit: STEWARD-NORTH-GATE-1 | A unit before its area | LAST | Arabic, %1$s | 7:30 - 23:59
            event: 19:00 | 30 | fire 1 | Show
            event: 20:00 | 30 | upstairs | Show
            exitflow: last 60
            exit: last
            auto: %1$s HIGH
            zone: Fire 1 | %1$s last
            gateway: https://radio.local:8443/send?to=all
            notify: http://sms.local/in 3
            feed: tcp 5020 10.0.0.7
            feed: poll https://counts.local/now 15 COUNT_TOKEN
            feed: folder counts
            code: %1$s
            category: %1$s | Label | low | | personal
            area: %1$s | Longest | Upstairs | SHOP | 1 | RESTRICTED
            area: LAST | Last | Ground | GATE | 5 |
            link: LAST %1$s 1 60 stairs
            """.formatted(longest));
        VenueProfile p = VenueProfile.fromFile(f);
        new CrowdMonitor(Clock.SYSTEM).loadVenue(p, true);
        assertEquals(longest, p.code);
    }

    // a venue that was saved before the program was so strict is still read
    @Test
    void whatWasSavedBeforeIsStillRead() {
        VenueProfile saved = VenueProfile.parse(AREA + "unit: U1 | Medic | LOBY\n");
        assertThrows(IllegalArgumentException.class, saved::checked);
        assertDoesNotThrow(() -> new CrowdMonitor(Clock.SYSTEM).loadVenue(saved, true));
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
