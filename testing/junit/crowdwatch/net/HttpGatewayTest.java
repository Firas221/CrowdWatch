package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.feed.PollFeed;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The radio gateway over HTTP when it does not behave: refusing, silent, or stopping in the middle of its answer. */
class HttpGatewayTest {
    ServerSocket server;
    final List<String> got = Collections.synchronizedList(new ArrayList<>());
    final List<Socket> open = Collections.synchronizedList(new ArrayList<>());
    // what the gateway writes for every request; "stall" keeps the connection open without finishing
    volatile String answer = "HTTP/1.1 204 No Content\r\n\r\n";

    @BeforeEach
    void start() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    Socket s = server.accept();
                    open.add(s);
                    new Thread(() -> serve(s)).start();
                }
            } catch (Exception closed) {
                // the test is over
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void serve(Socket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            StringBuilder text = new StringBuilder();
            byte[] b = new byte[4096];
            for (int n; (n = in.read(b)) > 0; ) {
                text.append(new String(b, 0, n, StandardCharsets.UTF_8));
                int end = text.indexOf("\r\n\r\n");
                java.util.regex.Matcher length =
                        java.util.regex.Pattern.compile("(?i)content-length: (\\d+)").matcher(text);
                int body = length.find() ? Integer.parseInt(length.group(1)) : 0;
                if (end < 0 || text.length() < end + 4 + body) continue;
                got.add(text.substring(end + 4, end + 4 + body));
                text.setLength(0);
                out.write(answer.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception closed) {
            // the client gave up
        }
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
        for (Socket s : open) s.close();
    }

    private HttpGatewayChannel channel(int limitMillis) {
        return new HttpGatewayChannel("http://127.0.0.1:" + server.getLocalPort() + "/send", Duration.ofMillis(limitMillis));
    }

    private static CrowdMonitor venue() {
        CrowdMonitor m = new CrowdMonitor(crowdwatch.core.Clock.SYSTEM);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        return m;
    }

    private static String deliveryAlert(CrowdMonitor m) {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.DELIVERY) return a.text;
        return "none";
    }

    /**
     * The gateway sends its first line and then nothing more. The JDK's request timeout does not cover that: the
     * delivery waited for ever, no order went out any more, and nobody was told.
     */
    @Test
    void anAnswerThatStopsInTheMiddleIsAFailedDelivery() {
        answer = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nabc";
        CrowdMonitor m = venue();
        m.addChannel(channel(300));
        m.sos("GATE-A", null, "");
        assertTrue(m.awaitListeners(15_000), "it was given up");
        assertTrue(deliveryAlert(m).contains("no complete answer within 300 ms"), deliveryAlert(m));
        m.standBy("test over");
    }

    // the answer to a text message can come minutes later, when the unit has been told to stop meanwhile
    @Test
    void anAcknowledgementThroughAGatewaySaysWhichOrderItIsFor() {
        CrowdMonitor m = venue();
        m.addChannel(channel(3000));
        m.reportIncident("MEDICAL", "GATE-B", "a man, 40", "", null);
        String unit = m.findIncident(1001).unitId;
        assertTrue(m.awaitListeners(5000));
        String task = sign(unit, "TASK I1001 ");
        assertEquals(m.orderSign(m.findIncident(1001)), task);
        m.alarm("GATE-B", "Fire");
        m.evacuate("GATE-B", "Ann");
        assertTrue(m.awaitListeners(5000));
        assertFalse(m.acknowledge(unit, task).ok, "that was the task");
        assertNull(m.findIncident(1001).acknowledged);
        assertTrue(m.acknowledge(unit, sign(unit, "STOP before GATE-B")).ok);
        assertEquals("", sign(unit, "EVACUATION of GATE-B"), "nobody has to acknowledge that");
        // a gateway that is connected now gets what holds, with its sign
        m.decideStopped(1001, true);
        got.clear();
        m.addChannel(channel(3000));
        assertTrue(m.awaitListeners(5000));
        assertTrue(m.acknowledge(unit, sign(unit, "GO IN: TASK I1001 ")).ok);
        m.standBy("test over");
    }

    private String sign(String unit, String begin) {
        for (String g : got)
            if (g.contains("\"unit\":\"" + unit + "\"") && g.contains("\"text\":\"" + begin))
                return g.replaceAll("(?s).*\"sign\":\"([^\"]*)\".*", "$1");
        throw new AssertionError(unit + " was not told: " + begin + " in " + got);
    }

    @Test
    void messagesArriveAsJsonAndARefusalIsReported() {
        CrowdMonitor m = venue();
        m.addChannel(channel(3000));
        m.sos("GATE-A", null, "person \"hurt\"");
        assertTrue(m.awaitListeners(5000));
        assertTrue(got.stream().anyMatch(g -> g.contains("\"kind\":\"SOS\"") && g.contains("person \\\"hurt\\\"")), got.toString());
        assertEquals("none", deliveryAlert(m));
        answer = "HTTP/1.1 503 Busy\r\nContent-Length: 0\r\n\r\n";
        m.announce("Gate 3 is closed", "Ann");
        assertTrue(m.awaitListeners(5000));
        assertEquals("Public message not delivered via Radio gateway (gateway answered 503). It is tried again", deliveryAlert(m));
        m.standBy("test over");
    }

    @Test
    void aGatewayThatIsOffIsReportedInWords() throws Exception {
        CrowdMonitor m = venue();
        HttpGatewayChannel c = channel(1000);
        server.close();
        m.addChannel(c);
        m.sos("GATE-A", null, "");
        assertTrue(m.awaitListeners(5000));
        assertTrue(deliveryAlert(m).contains("(no connection)"), deliveryAlert(m));
        m.standBy("test over");
    }

    /** The same trap for a counting system that is asked for its counts: the feed was dead from then on. */
    @Test
    void aCountingSystemThatStopsInTheMiddleIsGivenUp() throws Exception {
        answer = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nGATE-A,5";
        CrowdMonitor m = venue();
        PollFeed f = new PollFeed(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/counts"), 2, null);
        Thread poll = new Thread(() -> f.pollOnce(m));
        poll.start();
        poll.join(14_000);
        assertFalse(poll.isAlive(), "the poll ended");
        assertTrue(f.log().getLast().contains("no complete answer within 10 s"), f.log().toString());
    }
}
