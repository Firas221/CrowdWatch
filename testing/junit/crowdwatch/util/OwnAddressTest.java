package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.LinkedList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The address phones use: never "localhost", which on a phone is the phone. */
class OwnAddressTest {
    @AfterEach
    void clear() {
        System.clearProperty(OwnAddress.PROPERTY);
    }

    @Test
    void namesThatMeanThisComputerOnlyHereAreKnown() {
        for (String h : new String[] {
            null, "", "localhost", "LOCALHOST:8080", "127.0.0.1:8080", "127.8.1.1", "0.0.0.0:80", "[::1]:8080", "[::1]", "a.localhost:1"
        }) assertTrue(OwnAddress.onlyHere(h), String.valueOf(h));
        for (String h : new String[] {"192.168.1.20:8080", "crowd.example.org", "server:8080", "localhost.example.org", "10.127.0.1"})
            assertFalse(OwnAddress.onlyHere(h), h);
    }

    @Test
    void aLinkForPhonesHasAnAddressOfThisComputerInItsNetwork() {
        LinkedList<String> all = OwnAddress.all();
        for (String ip : all) assertTrue(ip.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") && !ip.startsWith("127."), ip);
        for (String host : new String[] {"localhost:8080", "127.0.0.1:8080", "[::1]:8080"}) {
            String base = OwnAddress.base(host, false);
            assertEquals(all.isEmpty() ? null : "http://" + all.getFirst() + ":8080", base);
        }
        assertEquals(all.isEmpty() ? null : "https://" + all.getFirst(), OwnAddress.base("localhost", true));
    }

    @Test
    void whoeverOpenedTheConsoleWithAnotherNameKeepsIt() {
        assertEquals("http://192.168.1.20:8080", OwnAddress.base("192.168.1.20:8080", false));
        assertEquals("https://crowd.example.org", OwnAddress.base("crowd.example.org", true));
    }

    @Test
    void anAddressThatWasSetIsUsedInAnyCase() {
        System.setProperty(OwnAddress.PROPERTY, " https://crowd.example.org// ");
        assertEquals("https://crowd.example.org", OwnAddress.set());
        assertEquals("https://crowd.example.org", OwnAddress.base("localhost:8080", false));
        assertEquals("https://crowd.example.org", OwnAddress.base("192.168.1.20:8080", false));
        for (String bad : new String[] {"crowd.example.org", "ftp://x", "http://a b", "http://x/help?area=1", "http://\"><script>", ""}) {
            System.setProperty(OwnAddress.PROPERTY, bad);
            assertNull(OwnAddress.set(), bad);
        }
    }
}
