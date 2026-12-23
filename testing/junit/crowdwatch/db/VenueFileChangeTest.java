package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueChange;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An edited venue file. It was read, checked and then ignored without a word, because the layout came from the database.
 * Now it is used at the next start with everything that was going on, or the control room is told why not.
 */
class VenueFileChangeTest {
    static final String FILE = """
        venue: Stored
        code: stored
        thresholds: 40 70 90
        exit: GATE
        area: HALL | Hall | Inside | HALL | 200
        area: SHOP | Shop | Inside | SHOP | 100
        area: GATE | Gate | Outside | ENTRANCE | 100
        link: HALL GATE 2
        link: SHOP HALL 1
        category: MED | Medical | CRITICAL | first-aid
        category: BIN | Bin full | LOW
        unit: M1 | Medic | SHOP | first-aid
        unit: S1 | Steward | HALL | crowd
        """;

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Database db;

    @BeforeEach
    void open() throws Exception {
        db = new Database(dir.resolve("stored").toString());
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(FILE), true);
        m.updateOccupancy("HALL", 130, Source.STAFF);
        m.updateOccupancy("SHOP", 10, Source.STAFF);
        db.save(m);
    }

    @AfterEach
    void close() {
        db.close();
    }

    /** The server is started again with this text in its venue file, and saves. */
    private String start(String file) throws Exception {
        return start(file, true);
    }

    private String start(String file, boolean use) throws Exception {
        time = time.plusMinutes(1);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m, VenueProfile.parse(file), use));
        db.save(m);
        Alert newest = m.alerts().getFirst();
        return newest.time.equals(time) ? newest.text : "";
    }

    @Test
    void anUnchangedFileIsNotMentioned() throws Exception {
        assertEquals("", start(FILE));
        assertEquals("", start(FILE.replace("\n", "\r\n")), "other line ends are no change");
        assertEquals(130, m.findArea("HALL").occupancy);
    }

    @Test
    void anEditedFileIsUsedWithEverythingThatWasGoingOn() throws Exception {
        m.reportIncident("MED", "HALL", "fainted", "", null);
        assertEquals("M1", m.findIncident(1001).unitId);
        db.save(m);
        String edited = FILE.replace("thresholds: 40 70 90", "thresholds: 30 60 90")
                .replace("area: SHOP | Shop | Inside | SHOP | 100\n", "area: CAFE | Cafe | Inside | SHOP | 80\n")
                .replace("link: SHOP HALL 1", "link: CAFE HALL 1")
                .replace("unit: M1 | Medic | SHOP | first-aid", "unit: M1 | Medic one | CAFE | first-aid, Arabic")
                .replace("unit: S1 | Steward | HALL | crowd", "unit: S2 | Steward two | GATE | crowd");
        String said = start(edited);
        assertEquals(
                "The changed venue file is in use now: areas added: CAFE; areas removed: SHOP; units added: S2; "
                        + "units removed: S1; units changed: M1; also changed: thresholds, link",
                said);
        assertEquals(130, m.findArea("HALL").occupancy);
        assertEquals(CrowdLevel.HIGH, m.findArea("HALL").level, "65% is HIGH with the new thresholds");
        assertEquals(LocalDateTime.of(2026, 12, 16, 10, 0), m.findArea("HALL").updated, "but nobody has counted since");
        assertNull(m.findArea("SHOP"));
        assertEquals("Medic one", m.findUnit("M1").name);
        assertTrue(m.findUnit("M1").has("Arabic"));
        assertEquals(UnitStatus.BUSY, m.findUnit("M1").status, "still on its task");
        assertEquals("CAFE", m.findUnit("M1").area.id, "its area is gone: the one in the file");
        assertNull(m.findUnit("S1"));
        assertEquals("GATE", m.findUnit("S2").area.id);
        assertEquals("M1", m.findIncident(1001).unitId);

        assertEquals("", start(edited), "said once");
        assertNotNull(m.findArea("CAFE"));
    }

    // the standby, or somebody's copy, may still have the version from before the edit
    @Test
    void anOlderVersionDoesNotUndoAnEdit() throws Exception {
        start(FILE + "area: ROOF | Roof | Inside | HALL | 50\nlink: ROOF HALL 3\n");
        assertNotNull(m.findArea("ROOF"));
        String said = start(FILE);
        assertTrue(said.startsWith("The venue file is an older version, used before."), said);
        assertNotNull(m.findArea("ROOF"));
        said = start(FILE + "# without the roof again\n");
        assertTrue(said.startsWith("The changed venue file is in use now: areas removed: ROOF"), said);
        assertNull(m.findArea("ROOF"));
    }

    @Test
    void aStandbyThatTakesOverUsesTheMainServersLayout() throws Exception {
        String other = FILE + "area: ROOF | Roof | Inside | HALL | 50\nlink: ROOF HALL 3\n";
        String said = start(other, false);
        assertTrue(said.startsWith("The venue file is not the one the other server used"), said);
        assertNull(m.findArea("ROOF"));
    }

    @Test
    void whatIsStillNeededKeepsTheLayoutUntilItIsOver() throws Exception {
        String noShop = FILE.replace("area: SHOP | Shop | Inside | SHOP | 100\n", "")
                .replace("link: SHOP HALL 1\n", "")
                .replace("| SHOP | first-aid", "| HALL | first-aid");
        m.reportIncident("MED", "SHOP", "fainted", "", null);
        m.reportIncident("BIN", "SHOP", "full", "", null);
        m.resolve(1002, "");
        db.save(m);
        String said = start(noShop);
        assertEquals(
                "The venue file was changed, but the layout from before stays in use for now: I1001 is open at SHOP, which is "
                        + "not in the changed file. When that is over, start again",
                said);
        assertNotNull(m.findArea("SHOP"));
        m.resolve(1001, "");
        db.save(m);
        said = start(noShop.replace("category: BIN | Bin full | LOW\n", ""));
        assertTrue(said.startsWith("The changed venue file is in use now: areas removed: SHOP"), said);
        assertEquals(IncidentStatus.RESOLVED, m.findIncident(1001).status);
        assertEquals("SHOP", m.findIncident(1001).area.id, "a closed incident keeps the name");
        assertEquals("BIN", m.findIncident(1002).category.code);
        time = time.plusDays(2);
        m.tick();
        db.save(m);
        assertEquals(2, m.archivedCount(), "and goes to the archive as always");
    }

    @Test
    void aZoneThatIsBeingEvacuatedStays() throws Exception {
        m.evacuate("SHOP", "Ann");
        db.save(m);
        String said = start(FILE.replace("area: SHOP | Shop", "area: STORE | Shop")
                .replace("link: SHOP", "link: STORE")
                .replace("| SHOP | first-aid", "| STORE | first-aid"));
        assertTrue(said.contains("SHOP is being evacuated"), said);
        assertEquals("SHOP", m.evacuationZone());
    }

    @Test
    void aFileThatCannotBeUsedKeepsTheLayoutAndSaysWhy() throws Exception {
        String said = start(FILE + "link: HALL NOWHERE 2\n");
        assertTrue(said.startsWith("The venue file was changed but cannot be used, so the layout from before stays in use: "), said);
        assertTrue(said.contains("NOWHERE"), said);
        assertEquals(130, m.findArea("HALL").occupancy);
        assertEquals(1, m.unitTree().search("M1").skills.size());
    }

    @Test
    void theFolderOfTheDrawingIsNoChange() {
        VenueProfile here = VenueProfile.parse(FILE + "map: /home/a/plan.png 100 50\n"),
                there = VenueProfile.parse(FILE + "map: C:\\venue\\plan.png 100 50\n"),
                other = VenueProfile.parse(FILE + "map: /home/a/plan2.png 100 50\n");
        assertEquals(VenueChange.fingerprint(here), VenueChange.fingerprint(there));
        assertNotEquals(VenueChange.fingerprint(here), VenueChange.fingerprint(other));
        assertEquals("only notes in the file", VenueChange.describe(here, VenueProfile.parse(here.text + "# a note\n")));
    }
}
