package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The one JSON writer every part of CrowdWatch uses: commas, nesting, and escaping. */
class JsonTest {

    @Test
    void commasAndNesting() {
        String s = new Json()
                .object()
                .put("ok", true)
                .put("n", 3)
                .put("x", 1.5)
                .array("path")
                .value("GATE-A")
                .value("CURB-1")
                .end()
                .object("inner")
                .put("a", (String) null)
                .end()
                .array("empty")
                .end()
                .end()
                .toString();
        assertEquals(
                "{\"ok\":true,\"n\":3,\"x\":1.5,\"path\":[\"GATE-A\",\"CURB-1\"],\"inner\":{\"a\":null},\"empty\":[]}",
                s);
    }

    @Test
    void arraysOfObjectsAndNumbers() {
        String s = new Json()
                .array()
                .object()
                .put("id", "A")
                .end()
                .object()
                .put("id", "B")
                .end()
                .value(7)
                .raw("{\"made\":\"elsewhere\"}")
                .end()
                .toString();
        assertEquals("[{\"id\":\"A\"},{\"id\":\"B\"},7,{\"made\":\"elsewhere\"}]", s);
    }

    @Test
    void numbersOfAnyTypeAsJavaWritesThem() {
        assertEquals(
                "{\"i\":4,\"d\":-1.0,\"none\":null}",
                new Json()
                        .object()
                        .put("i", (Number) 4)
                        .put("d", (Number) (-1.0))
                        .put("none", (Number) null)
                        .end()
                        .toString());
    }

    @Test
    void escapesQuotesBackslashesAndControlCharacters() {
        assertEquals("\"say \\\"hi\\\" C:\\\\x\"", Json.str("say \"hi\" C:\\x"));
        assertEquals("\"a\\nb\\rc\\td\\u0001\"", Json.str("a\nb\rc\td\u0001"));
        assertEquals("null", Json.str(null));
        assertEquals(
                "\"\u0627\u0644\u0625\u062e\u0644\u0627\u0621\"",
                Json.str("\u0627\u0644\u0625\u062e\u0644\u0627\u0621"),
                "Arabic is kept as it is");
    }

    @Test
    void keysAreEscapedToo() {
        assertEquals("{\"a\\\"b\":1}", new Json().object().put("a\"b", 1).end().toString());
    }

    @Test
    void listOfStrings() {
        assertEquals("[]", Json.list(List.of()));
        assertEquals("[\"one\",\"t\\\"wo\"]", Json.list(List.of("one", "t\"wo")));
    }
}
