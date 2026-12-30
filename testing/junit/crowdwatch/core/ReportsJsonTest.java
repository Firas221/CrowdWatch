package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** The monthly report as JSON: shape, and text escaped like the rest of the API. */
class ReportsJsonTest {

    @Test
    void shapeAndEscaping() {
        Reports.Report r = new Reports.Report();
        r.venue = "Hall \"B\"\nnorth";
        r.from = LocalDate.of(2026, 12, 1);
        r.to = LocalDate.of(2026, 12, 31);
        r.frames = 2;
        r.areas.addLast(new Object[] {
            "HALL", "Main hall", 120, 60, java.time.LocalDateTime.of(2026, 12, 3, 18, 5), "18:00-19:00", 44
        });
        r.days.addLast(new Object[] {"2026-12-03", 5});
        r.categories.addLast(new Object[] {"MED", 3, 4.5});
        r.incidents = 5;
        String s = Reports.json(r);
        assertTrue(
                s.startsWith(
                        "{\"venue\":\"Hall \\\"B\\\"\\nnorth\",\"from\":\"2026-12-01\",\"to\":\"2026-12-31\",\"frames\":2,"),
                s);
        assertTrue(
                s.contains(
                        "\"areas\":[{\"id\":\"HALL\",\"name\":\"Main hall\",\"peak\":120,\"peakPct\":60,\"peakAt\":\"2026-12-03 18:05\",\"busiestHour\":\"18:00-19:00\",\"busiestPct\":44}]"),
                s);
        assertTrue(s.contains("\"days\":[{\"day\":\"2026-12-03\",\"incidents\":5}]"), s);
        assertTrue(s.contains("\"categories\":[{\"category\":\"MED\",\"incidents\":3,\"sceneMedian\":4.5}]"), s);
        assertTrue(s.contains("\"hourly\":[0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]"), s);
        assertTrue(
                s.endsWith(
                        "\"incidents\":5,\"automatic\":0,\"acknowledged\":0,\"onScene\":0,\"ackMedian\":-1.0,\"ackP90\":-1.0,\"sceneMedian\":-1.0,\"sceneP90\":-1.0,\"overdue\":0,\"noAnswer\":0,\"sos\":0,\"notes\":[]}"),
                s);
    }
}
