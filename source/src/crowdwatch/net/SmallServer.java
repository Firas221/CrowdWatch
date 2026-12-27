package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.Log;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Locale;

/**
 * A server for small HTTP requests with quick answers, all in one thread. A request that is not finished costs a little memory
 * and no thread. So whoever sends half requests, one by mistake or thousands on purpose, holds up nobody. The {@link Witness}
 * needs that: a main server that gets no answer from it in time has to stop taking changes.
 */
final class SmallServer {
    /** The most a request may hold, head and content together. */
    static final int MAX_BYTES = 8192;
    /** How long a client has to send its request and to take the answer. */
    static final int MILLIS = 2000;
    /** How many connections may be open. When there is one more, the oldest goes: a finished request never waits that long. */
    static final int MAX_OPEN = 2000;

    /** A finished request. The names of the headers are in small letters; the path is without what follows a "?". */
    record Request(String method, String path, AVLTree<String, String> headers, String content) {}

    /** An answer: the HTTP status and the JSON text. */
    record Reply(int status, String json) {}

    /** Works out the answers. It is called in the only thread, for one request after the other. */
    interface Answers {
        /** @throws IOException if there is no answer: the connection is closed without one, and the reason is logged */
        Reply to(Request request) throws IOException;
    }

    private final Answers answers;
    private final Selector selector;
    private final ServerSocketChannel listener;
    private final Thread thread;
    // the oldest first; one that is closed stays in it until its turn comes
    private final ArrayDeque<Client> clients = new ArrayDeque<>();
    private int open;
    private long complained;
    private volatile boolean running = true;

    /**
     * Starts listening.
     *
     * @param name what its thread is called
     * @param port 0 picks a free one
     */
    SmallServer(String name, int port, Answers answers) throws IOException {
        this.answers = answers;
        selector = Selector.open();
        listener = ServerSocketChannel.open();
        try {
            listener.bind(new InetSocketAddress(port), 1024);
            listener.configureBlocking(false);
            listener.register(selector, SelectionKey.OP_ACCEPT);
        } catch (IOException | RuntimeException e) {
            listener.close();
            selector.close();
            throw e;
        }
        thread = new Thread(this::run, name);
        thread.start();
    }

    /** @return the port it listens on */
    int port() {
        return listener.socket().getLocalPort();
    }

    /** Stops listening and closes every connection; the port is free afterwards. */
    void stop() {
        running = false;
        selector.wakeup();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        while (running) {
            try {
                selector.select(clients.isEmpty() ? 0 : 100);
                for (Iterator<SelectionKey> k = selector.selectedKeys().iterator(); k.hasNext(); ) {
                    SelectionKey key = k.next();
                    k.remove();
                    if (key.attachment() instanceof Client c) c.serve();
                    else accept();
                }
                // whoever has had its time goes, and the oldest if there are too many
                while (!clients.isEmpty() && (open > MAX_OPEN || clients.getFirst().late())) clients.removeFirst().close();
            } catch (IOException | RuntimeException | OutOfMemoryError e) { // too many open files, for example
                complain("cannot take all connections", e);
                for (int n = 0; n < 100 && !clients.isEmpty(); n++) clients.removeFirst().close();
            }
        }
        for (Client c : clients) c.close();
        try {
            listener.close();
            selector.close();
        } catch (IOException e) {
            Log.warn(thread.getName() + ": " + e.getMessage());
        }
    }

    // once a minute: a flood must not fill the disk with the same sentence
    private void complain(String what, Throwable why) {
        long now = System.nanoTime();
        if (complained != 0 && now - complained < 60_000_000_000L) return;
        complained = now;
        Log.error(thread.getName() + ": " + what, why);
    }

    // not more than some at once, so that whoever is connected already gets its turn
    private void accept() throws IOException {
        for (int n = 0; n < 100; n++) {
            SocketChannel c = listener.accept();
            if (c == null) return;
            clients.addLast(new Client(c));
        }
    }

    /** One connection, for one request. */
    private final class Client {
        private final SocketChannel channel;
        private final long since = System.nanoTime();
        private SelectionKey key;
        private ByteBuffer in = ByteBuffer.allocate(512);
        private ByteBuffer out;
        private boolean closed;

        Client(SocketChannel channel) {
            this.channel = channel;
            open++;
            try {
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                key = channel.register(selector, SelectionKey.OP_READ, this);
            } catch (IOException e) {
                close(); // it has gone again
            }
        }

        boolean late() {
            return closed || System.nanoTime() - since > MILLIS * 1_000_000L;
        }

        void serve() {
            if (closed) return;
            try {
                if (out == null && !read()) return;
                channel.write(out);
                if (out.hasRemaining()) key.interestOps(SelectionKey.OP_WRITE);
                else close();
            } catch (IOException e) {
                close();
            }
        }

        // takes what has arrived; true once there is an answer to send
        private boolean read() throws IOException {
            if (!in.hasRemaining()) in = ByteBuffer.allocate(Math.min(MAX_BYTES, 2 * in.capacity())).put(in.flip());
            if (channel.read(in) < 0) throw new IOException("closed before the request was finished");
            Reply r;
            try {
                r = answer(in.array(), in.position(), answers);
            } catch (IOException | RuntimeException e) {
                complain("a request gets no answer", e);
                throw new IOException(e);
            }
            if (r == null) return false;
            byte[] json = r.json.getBytes(StandardCharsets.UTF_8);
            byte[] head = ("HTTP/1.1 " + r.status + " " + reason(r.status) + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + json.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
            out = ByteBuffer.allocate(head.length + json.length).put(head).put(json).flip();
            return true;
        }

        void close() {
            if (closed) return;
            closed = true;
            open--;
            in = null;
            try {
                channel.close();
            } catch (IOException e) {
                // it is gone in any case
            }
        }
    }

    /**
     * @param b what has arrived so far, the first n bytes of it
     * @return the answer, also to a request that nobody can understand; or null if it is not finished
     */
    static Reply answer(byte[] b, int n, Answers answers) throws IOException {
        String s = new String(b, 0, n, StandardCharsets.ISO_8859_1);
        int end = s.indexOf("\r\n\r\n");
        if (end < 0) return n < MAX_BYTES ? null : refused(431, "the request is too long");
        String[] lines = s.substring(0, end).split("\r\n");
        String[] first = lines[0].split(" ");
        if (first.length != 3 || !first[2].startsWith("HTTP/1.")) return refused(400, "this is not an HTTP request");
        AVLTree<String, String> headers = new AVLTree<>();
        for (int k = 1; k < lines.length; k++) {
            int colon = lines[k].indexOf(':');
            if (colon < 1) return refused(400, "this is not an HTTP request");
            headers.insert(lines[k].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[k].substring(colon + 1).trim());
        }
        if (headers.contains("transfer-encoding")) return refused(411, "the length of the content is needed");
        String length = headers.contains("content-length") ? headers.search("content-length") : "0";
        if (!length.matches("\\d{1,9}")) return refused(400, "this is not an HTTP request");
        int from = end + 4, to = from + Integer.parseInt(length);
        if (to > MAX_BYTES) return refused(413, "the request is too long");
        if (n < to) return null;
        return answers.to(new Request(
                first[0], first[1].replaceFirst("\\?.*", ""), headers, new String(b, from, to - from, StandardCharsets.UTF_8)));
    }

    private static Reply refused(int status, String why) {
        return new Reply(status, ApiServer.answer(false, why));
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 401 -> "Unauthorized";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            case 411 -> "Length Required";
            case 413 -> "Content Too Large";
            case 431 -> "Request Header Fields Too Large";
            default -> "Bad Request";
        };
    }
}
