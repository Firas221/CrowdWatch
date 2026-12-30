package crowdwatch.test;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * A client that sends all its requests over one connection and never sends one again: if an answer does not come, the
 * server lost it. Java's own HttpClient cannot show that. About once in two million requests on a busy computer it
 * throws away a connection that it is just using again, and the request with it ("Data received while in pool").
 */
final class OneConnection implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;
    private final String host, key;

    /**
     * @param server the server's address, e.g. http://127.0.0.1:8080
     * @param key    the API key sent with every request
     */
    OneConnection(String server, String key) throws IOException {
        URI u = URI.create(server);
        this.host = u.getHost() + ":" + u.getPort();
        this.key = key;
        this.socket = new Socket(u.getHost(), u.getPort());
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(20_000);
        this.in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
    }

    /**
     * Sends a request and waits for the answer.
     *
     * @param form the form to POST, or null for a GET
     * @return status and body, e.g. "200 {...}"
     */
    String ask(String path, String form) throws IOException {
        byte[] body = form == null ? new byte[0] : form.getBytes(StandardCharsets.UTF_8);
        String head = (form == null ? "GET " : "POST ") + path + " HTTP/1.1\r\nHost: " + host + "\r\nX-Api-Key: " + key
                + (form == null
                        ? ""
                        : "\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: " + body.length)
                + "\r\n\r\n";
        byte[] all = java.util.Arrays.copyOf(head.getBytes(StandardCharsets.ISO_8859_1), head.length() + body.length);
        System.arraycopy(body, 0, all, head.length(), body.length);
        socket.getOutputStream().write(all);

        String status = line();
        int length = 0;
        boolean chunked = false;
        for (String h = line(); !h.isEmpty(); h = line()) {
            String l = h.toLowerCase(java.util.Locale.ROOT);
            if (l.startsWith("content-length:"))
                length = Integer.parseInt(l.substring(l.indexOf(':') + 1).trim());
            if (l.startsWith("transfer-encoding:")) chunked = true;
        }
        StringBuilder answer = new StringBuilder(status.split(" ")[1]).append(' ');
        if (!chunked) return answer.append(new String(in.readNBytes(length), StandardCharsets.UTF_8)).toString();
        java.io.ByteArrayOutputStream parts = new java.io.ByteArrayOutputStream();
        for (int n = Integer.parseInt(line().trim(), 16); ; n = Integer.parseInt(line().trim(), 16)) {
            parts.write(in.readNBytes(n));
            line();
            if (n == 0) return answer.append(parts.toString(StandardCharsets.UTF_8)).toString();
        }
    }

    private String line() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) throw new EOFException("the server closed the connection");
            if (c != '\r') sb.append((char) c);
        }
        return sb.toString();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
