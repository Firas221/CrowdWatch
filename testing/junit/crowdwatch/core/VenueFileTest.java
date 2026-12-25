package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Venue files on disk: missing, unreadable or half broken files, the map drawing next to them, rarer settings. */
class VenueFileTest {
    static final String BASE = """
        venue: On disk
        code: disk
        area: HALL | Hall | Ground | HALL | 200
        category: MED | Medical | CRITICAL | first-aid
        """;

    @TempDir
    Path dir;

    @Test
    void aMissingVenueFileIsAnErrorThatNamesIt() {
        Path gone = dir.resolve("gone.venue");
        java.io.IOException e = assertThrows(java.io.IOException.class, () -> VenueProfile.fromFile(gone));
        assertTrue(e.getMessage().contains("gone.venue"), e.getMessage());
    }

    @Test
    void aVenueFileThatIsNotTextIsRefused() throws Exception {
        Path bin = dir.resolve("photo.venue");
        Files.write(bin, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC3});
        java.io.IOException e = assertThrows(java.io.IOException.class, () -> VenueProfile.fromFile(bin));
        assertTrue(e.getMessage().contains("photo.venue is not saved as UTF-8"), e.getMessage());
    }

    @Test
    void aBrokenLineInAFileSaysWhichLine() throws Exception {
        Path f = dir.resolve("broken.venue");
        Files.writeString(f, BASE + "stale: soon\n");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> VenueProfile.fromFile(f));
        assertTrue(e.getMessage().contains("5"), e.getMessage());
        assertTrue(e.getMessage().contains("expected a whole number above 0, got"), e.getMessage());
    }

    @Test
    void aMapDrawingNextToTheFileIsFoundAndReadUntilItIsDeleted() throws Exception {
        Path img = dir.resolve("plan.png");
        Files.write(img, new byte[] {1, 2, 3});
        Path f = dir.resolve("with-map.venue");
        Files.writeString(f, BASE + "map: plan.png 800 600\n");
        VenueProfile p = VenueProfile.fromFile(f);
        assertEquals(img.toAbsolutePath().toString(), p.mapFile, "stored with its full path");
        assertArrayEquals(new byte[] {1, 2, 3}, p.mapBytes());
        assertEquals("image/png", p.mapType());
        Files.delete(img);
        assertNull(p.mapBytes(), "a deleted drawing is no drawing, not an error");
    }

    // the full path was written into the line, which was then split at its spaces: whoever kept CrowdWatch in a folder such as
    // C:/Users/First Last could open no venue file with a drawing ("expected a whole number above 0, got 'Last/plan.png'")
    @Test
    void aMapDrawingIsFoundAlsoIfItsNameOrItsFolderHasSpaces() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("my venues 2026 12"));
        Files.write(folder.resolve("ground floor 2.png"), new byte[] {4, 5});
        Path f = folder.resolve("hall.venue");
        Files.writeString(f, BASE + "map: ground floor 2.png 800 600\n");
        VenueProfile p = VenueProfile.fromFile(f);
        assertEquals(folder.resolve("ground floor 2.png").toAbsolutePath().toString(), p.mapFile);
        assertEquals("800 x 600", p.mapWidth + " x " + p.mapHeight);
        assertArrayEquals(new byte[] {4, 5}, VenueProfile.parse(p.text).mapBytes(), "also as it is kept in the database");
        Files.writeString(f, BASE + "map: ground floor.png wide 600\n");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> VenueProfile.fromFile(f));
        assertTrue(e.getMessage().contains("Line 5"), e.getMessage());
    }

    @Test
    void aMapDrawingThatIsAFolderIsNoDrawing() throws Exception {
        Files.createDirectory(dir.resolve("plan.jpg"));
        Path f = dir.resolve("folder-map.venue");
        Files.writeString(f, BASE + "map: plan.jpg 800 600\n");
        VenueProfile p = VenueProfile.fromFile(f);
        assertNull(p.mapBytes());
        assertEquals("image/jpeg", p.mapType());
    }

    @Test
    void theRarerSettingsAreRead() {
        VenueProfile p = VenueProfile.parse(BASE + """
                gateway: http://radio.local/send
                stale: 7
                jump: 25
                reinforcemax: off
                eventlead: 45
                eventoffset: 5
                """);
        assertEquals("http://radio.local/send", p.gateway);
        assertEquals(7, p.staleMinutes);
        assertEquals(25, p.jumpPercent);
        assertEquals(0, p.reinforceMax);
        assertEquals(45, p.eventLead);
        assertEquals(5, p.eventOffset);
    }

    @Test
    void zeroOrNegativeMinutesAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> VenueProfile.parse(BASE + "eventlead: 0\n"));
        assertThrows(IllegalArgumentException.class, () -> VenueProfile.parse(BASE + "jump: -5\n"));
    }
}
