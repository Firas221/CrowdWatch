package crowdwatch.sheet;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.EmergencyRulesOfTheSheetTest;
import crowdwatch.core.StaffRulesOfTheSheetTest;
import crowdwatch.core.VenueProfile;
import crowdwatch.net.ServerRulesOfTheSheetTest;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * A safety officer says yes or no to what the sheet says the program does, and signs it. So every sentence has a test that shows
 * it to be true ({@link Says}); whoever changes a rule has to change the sheet as well, and the other way round.
 */
class SafetySheetTest {
    private static final Path SHEET = Path.of("..", "docs", "CrowdWatch_Questions-for-the-Safety-Officer.docx");
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    /** The rows of all tables, each as the texts of its cells. */
    private static List<String[]> rows() throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        List<String[]> out = new ArrayList<>();
        try (ZipFile z = new ZipFile(SHEET.toFile()); InputStream in = z.getInputStream(z.getEntry("word/document.xml"))) {
            NodeList rows = f.newDocumentBuilder().parse(in).getElementsByTagNameNS(W, "tr");
            for (int r = 0; r < rows.getLength(); r++) {
                NodeList cells = ((Element) rows.item(r)).getElementsByTagNameNS(W, "tc");
                String[] row = new String[cells.getLength()];
                for (int c = 0; c < row.length; c++) {
                    StringBuilder sb = new StringBuilder();
                    NodeList texts = ((Element) cells.item(c)).getElementsByTagNameNS(W, "t");
                    for (int t = 0; t < texts.getLength(); t++) sb.append(texts.item(t).getTextContent());
                    row[c] = sb.toString();
                }
                out.add(row);
            }
        }
        return out;
    }

    @Test
    void everySentenceOfTheSheetHasATestThatProvesIt() throws Exception {
        List<String> printed = new ArrayList<>(), proved = new ArrayList<>();
        for (String[] r : rows()) if (r[0].matches("\\d+")) printed.add(r[1]);
        for (Class<?> c : new Class<?>[] {EmergencyRulesOfTheSheetTest.class, StaffRulesOfTheSheetTest.class, ServerRulesOfTheSheetTest.class})
            for (Method t : c.getDeclaredMethods()) {
                Says s = t.getAnnotation(Says.class);
                if (s == null) continue;
                assertNotNull(t.getAnnotation(Test.class), t + " is not run");
                if (!proved.contains(s.value())) proved.add(s.value());
            }
        assertEquals(23, printed.size());
        for (String s : printed) assertTrue(proved.contains(s), "no test says that this is so: " + s);
        for (String s : proved) assertTrue(printed.contains(s), "the sheet does not say this: " + s);
    }

    @Test
    void theNumbersAreThoseOfTheProgram() throws Exception {
        VenueProfile p = VenueProfile.parse("venue: V\ncode: v\narea: A | A | S | HALL | 100\ncategory: X | X | LOW\n");
        Map<String, String> now = new LinkedHashMap<>();
        now.put("An area counts as busy, crowded, critical at this share of its capacity", words(" %", p.thresholds));
        now.put("... or at this many people per square metre", Arrays.toString(p.density).replaceAll("[\\[\\]]|\\.0", ""));
        now.put("Minutes between two check-ins of the officer", "" + p.supervisionMinutes);
        now.put("Minutes to confirm a task", "" + p.ackMinutes);
        now.put("Minutes until a unit that has not arrived is asked again", "" + p.onSceneMinutes);
        now.put("Minutes a case waits for the right unit before any free unit is sent", "" + p.maxWaitMinutes);
        now.put("Minutes an area is critical and still filling before an evacuation is proposed", "" + p.proposeMinutes);
        now.put("Days until names and phone numbers in closed cases are deleted", "" + p.retentionDays);
        int found = 0;
        for (String[] r : rows())
            if (now.containsKey(r[0])) {
                assertEquals(now.get(r[0]), r[1], r[0]);
                found++;
            }
        assertEquals(now.size(), found);
    }

    private static String words(String unit, int... numbers) {
        StringBuilder sb = new StringBuilder();
        for (int n : numbers) sb.append(sb.length() == 0 ? "" : ", ").append(n).append(unit);
        return sb.toString();
    }
}
