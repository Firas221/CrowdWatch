package crowdwatch.gui;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.Clock;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.Source;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The venue a program starts with: a mistake in its file, or a file that is gone, never leaves it without a server. */
class VenueChoiceTest {
    @TempDir Path dir;
    private final String code = "choice" + UUID.randomUUID().toString().substring(0, 8);
    private final String good = """
        venue: Hall
        code: CODE
        area: MAIN | Main hall | Ground | HALL | 200
        area: SIDE | Side hall | Ground | HALL | 100
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | MAIN | first-aid
        """.replace("CODE", code);

    private Path file(String text) throws Exception {
        return Files.writeString(dir.resolve("hall.venue"), text);
    }

    @Test
    void aBuiltInVenueIsNamedByItsCode() {
        assertEquals("airport", VenueChoice.of("AIRPORT").venue().code);
    }

    @Test
    void aFileWithAMistakeStartsWithTheLayoutFromBefore() throws Exception {
        Path f = file(good);
        Database db = App.openDatabase(code);
        try {
            CrowdMonitor m = new CrowdMonitor(Clock.SYSTEM);
            assertTrue(App.loadOrSeed(m, db, VenueChoice.of(f.toString()).venue()).startsWith("New database for Hall"));
            m.updateOccupancy("MAIN", 77, Source.STAFF);
            db.save(m);

            for (String[] wrong : new String[][] {
                {good.replace("unit: M1", "unit M1"), "Line 6: expected 'keyword: value'"},
                {good.replace("| MAIN |", "| MIAN |"), "Line 6: unknown area MIAN"},
                {good + "link: MAIN SIDE auto\n", "link MAIN SIDE auto: add a 'scale:' line (metres per map unit)"},
                {"nothing of it is left", "Line 1: expected 'keyword: value'"},
                {null, "there is no file " + f}
            }) {
                if (wrong[0] == null) Files.delete(f);
                else file(wrong[0]);
                VenueChoice c = VenueChoice.of(f.toString());
                assertEquals(code, c.venue().code);
                assertEquals(wrong[1], c.venue().problem());
                CrowdMonitor again = new CrowdMonitor(Clock.SYSTEM);
                String said = App.loadOrSeed(again, db, c.venue());
                assertEquals("Loaded Hall from the database. The venue file cannot be used, so the layout from before stays in use: "
                        + wrong[1] + ".", said);
                boolean told = false;
                for (Alert x : again.alerts()) told |= x.text.startsWith("The venue file cannot be used");
                assertTrue(told, "the control room is told");
                assertEquals(77, again.findArea("MAIN").occupancy);
                assertNotNull(again.findUnit("M1"));
            }

            file(good.replace("| 200", "| 300")); // and a file that is right again is used
            CrowdMonitor again = new CrowdMonitor(Clock.SYSTEM);
            App.loadOrSeed(again, db, VenueChoice.of(f.toString()).venue());
            assertEquals(300, again.findArea("MAIN").capacity);
        } finally {
            db.close();
        }
    }

    @Test
    void aFileThatWasNeverUsedIsRefused() throws Exception {
        Path f = file(good.replace("code: " + code, "").replace("| 200", "| many"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> VenueChoice.of(f.toString()));
        assertEquals("the venue file " + f + " cannot be used: Line 3: expected a whole number, got 'many'", e.getMessage());

        VenueChoice c = VenueChoice.of(file(good.replace("| 200", "| many")).toString()); // its code line can be read
        assertEquals(code, c.venue().code);
        for (Database db : new Database[] {null, App.openDatabase(code)}) {
            IllegalStateException no = assertThrows(
                    IllegalStateException.class, () -> App.loadOrSeed(new CrowdMonitor(Clock.SYSTEM), db, c.venue()));
            assertEquals("The venue file cannot be used (Line 3: expected a whole number, got 'many'), and no layout is saved for "
                    + code, no.getMessage());
            if (db != null) db.close();
        }
    }

    // the venue came up with sample data, as if nothing had ever happened
    @Test
    void aSlipInTheCodeIsPointedOut() throws Exception {
        Path f = file(good);
        VenueProfile p = VenueChoice.of(f.toString()).venue();
        Database db = App.openDatabase(code);
        CrowdMonitor m = new CrowdMonitor(Clock.SYSTEM);
        App.loadOrSeed(m, db, p);
        db.save(m);
        db.close();
        file(good.replace("code: " + code, "code: " + code + "x"));
        assertEquals("The venue file has another code now, " + code + "x instead of " + code + ": this is a new venue with a "
                + "database of its own. If that was a slip, put the code back and start again",
                VenueChoice.of(f.toString()).news());
        assertNull(VenueChoice.of(f.toString()).news(), "said once");
    }
}
