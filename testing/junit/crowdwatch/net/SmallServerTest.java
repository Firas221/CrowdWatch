package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.net.SmallServer.Reply;
import crowdwatch.net.SmallServer.Request;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The server of the witness: whoever sends half a request, or thousands of them, holds up nobody. */
class SmallServerTest {
    private SmallServer server;

    @BeforeEach
    void start() throws IOException {
        server = new SmallServer("small", 0, SmallServerTest::echo);
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    // says what it was asked
    private static Reply echo(Request r) throws IOException {
        if (r.path().equals("/none")) throw new IOException("no answer to this one (part of the test)");
        if (r.path().equals("/fault")) throw new IllegalStateException("a fault (part of the test)");
        return new Reply(200, r.method() + " " + r.path() + " " + r.headers().search("x-key") + " " + r.content());
    }

    private Socket connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5000);
        s.setSoTimeout(10_000);
        return s;
    }

    private static void send(Socket s, String text) throws IOException {
        s.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Everything the server says until it closes the connection. */
    private static String all(Socket s) throws IOException {
        try (InputStream in = s.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String ask(String request) throws IOException {
        try (Socket s = connect()) {
            send(s, request);
            return all(s);
        }
    }

    private static final String POST = "POST /a/b?c=d HTTP/1.1\r\nHost: x\r\nX-KEY:  secret \r\nContent-Length: 9\r\n\r\nn=Zürich";

    @Test
    void aRequestIsAnsweredHoweverItArrives() throws Exception {
        String answer = ask(POST);
        assertTrue(answer.startsWith("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "), answer);
        assertTrue(answer.endsWith("\r\nConnection: close\r\n\r\nPOST /a/b secret n=Zürich"), answer);
        try (Socket s = connect()) { // one byte after the other
            s.setTcpNoDelay(true);
            for (byte b : POST.getBytes(StandardCharsets.UTF_8)) s.getOutputStream().write(b);
            assertEquals(answer, all(s));
        }
        byte[] b = POST.getBytes(StandardCharsets.UTF_8);
        for (int n = 0; n < b.length; n++) assertNull(SmallServer.answer(b, n, SmallServerTest::echo), "finished after " + n);
        assertNotNull(SmallServer.answer(b, b.length, SmallServerTest::echo));
    }

    @ParameterizedTest
    @CsvSource({
        "'GET /health', 400",
        "'GET /health FTP/1.1', 400",
        "'nonsense', 400",
        "'GET / HTTP/1.1|no colon', 400",
        "'GET / HTTP/1.1|: no name', 400",
        "'POST / HTTP/1.1|Content-Length: -1', 400",
        "'POST / HTTP/1.1|Content-Length: 1e3', 400",
        "'POST / HTTP/1.1|Content-Length: 99999999999999999999', 400",
        "'POST / HTTP/1.1|Transfer-Encoding: chunked', 411",
        "'POST / HTTP/1.1|Content-Length: 9000', 413",
        "'POST / HTTP/1.1|Content-Length: 999999999', 413",
        "'GET / HTTP/1.1|Host: x', 200",
        "'GET / HTTP/1.0', 200"
    })
    void whateverSomebodySendsGetsAnAnswer(String head, int status) throws Exception {
        String answer = ask(head.replace("|", "\r\n") + "\r\n\r\n");
        assertTrue(answer.startsWith("HTTP/1.1 " + status + " "), answer);
        if (status != 200) assertTrue(answer.contains("{\"ok\":false,\"message\":\""), answer);
    }

    @Test
    void aRequestWithoutAnEndIsCutOff() throws Exception {
        String answer = ask("GET /" + "x".repeat(SmallServer.MAX_BYTES - 5));
        assertTrue(answer.startsWith("HTTP/1.1 431 "), answer);
        long t = System.nanoTime();
        try (Socket s = connect()) {
            send(s, "GET /health HT");
            assertEquals("", all(s), "it is closed without a word");
        }
        long millis = (System.nanoTime() - t) / 1_000_000;
        assertTrue(millis >= SmallServer.MILLIS - 50 && millis < SmallServer.MILLIS + 5000, millis + " ms");
    }

    // 300 a second of them were enough: the witness answered after 5 seconds, and the main server waits 2.5
    @Test
    void thousandsOfHalfRequestsHoldUpNobody() throws Exception {
        String[] half = {"", "POST /wit", "POST / HTTP/1.1\r\nHost: x\r\n", POST.substring(0, POST.length() - 1)};
        List<Socket> held = new ArrayList<>();
        try {
            long slowest = 0;
            for (int k = 0; k < 2 * SmallServer.MAX_OPEN; k++) {
                Socket s = connect();
                held.add(s);
                send(s, half[k % half.length]);
                if (k % 200 != 0) continue;
                long t = System.nanoTime();
                assertTrue(ask(POST).startsWith("HTTP/1.1 200 "), "after " + k);
                slowest = Math.max(slowest, (System.nanoTime() - t) / 1_000_000);
            }
            assertTrue(slowest < 2000, "somebody waited " + slowest + " ms");
            assertEquals("", all(held.get(0)), "the oldest had to go");
        } finally {
            for (Socket s : held) s.close();
        }
    }

    @Test
    void whoeverGetsNoAnswerDoesNotStopTheOthers() throws Exception {
        assertEquals("", ask("GET /none HTTP/1.1\r\n\r\n"));
        assertEquals("", ask("GET /fault HTTP/1.1\r\n\r\n"));
        try (Socket s = connect()) {
            s.setSoLinger(true, 0); // gone without a word
            send(s, "GET / HT");
        }
        assertTrue(ask(POST).startsWith("HTTP/1.1 200 "));
    }

    @Test
    void manyAtOnceEachGetTheirOwnAnswer() {
        HttpClient http = HttpClient.newHttpClient();
        List<CompletableFuture<HttpResponse<String>>> asked = new ArrayList<>();
        for (int k = 0; k < 300; k++)
            asked.add(http.sendAsync(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/n" + k))
                            .timeout(Duration.ofSeconds(20))
                            .header("X-Key", "k" + k)
                            .POST(HttpRequest.BodyPublishers.ofString("content " + k))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()));
        for (int k = 0; k < asked.size(); k++) {
            HttpResponse<String> r = asked.get(k).join();
            assertEquals("200 POST /n" + k + " k" + k + " content " + k, r.statusCode() + " " + r.body());
        }
    }

    // Windows keeps a port for a moment while the last connections to it end
    private static SmallServer again(int port) throws Exception {
        for (int k = 0; ; k++)
            try {
                return new SmallServer("again", port, SmallServerTest::echo);
            } catch (IOException e) {
                if (k == 50) throw e;
                Thread.sleep(100);
            }
    }

    @Test
    void itsPortIsFreeOnceItHasStopped() throws Exception {
        int port = server.port();
        Socket waiting = connect();
        send(waiting, "GET / HT");
        assertThrows(IOException.class, () -> new SmallServer("second", port, SmallServerTest::echo), "it is in use");
        assertTimeoutPreemptively(Duration.ofSeconds(5), server::stop);
        assertEquals("", all(waiting), "nobody goes on waiting");
        server = again(port);
        assertEquals(port, server.port());
        assertTrue(ask(POST).startsWith("HTTP/1.1 200 "));
        server.stop();
        server.stop(); // once more changes nothing
    }
}
