package crowdwatch.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A small LDAP server for the tests, so the directory sign-in is checked over the real protocol:
 * simple bind, and searches whose filter is made of equality tests joined by and/or. It is not a
 * directory: it knows only the passwords and entries a test gives it.
 */
final class FakeLdap implements AutoCloseable {
    private final ServerSocket server;
    private final Map<String, String> passwords = new ConcurrentHashMap<>();
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final List<Socket> open = new CopyOnWriteArrayList<>();

    private record Entry(String dn, Map<String, List<String>> attrs) {}

    private record Tlv(int tag, byte[] v) {}

    FakeLdap() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::accept, "fake-ldap");
        t.setDaemon(true);
        t.start();
    }

    /** @return the address to give crowdwatch.ldapUrl */
    String url() {
        return "ldap://127.0.0.1:" + server.getLocalPort();
    }

    /** A login (a full name or user@domain) and its password. */
    void login(String principal, String password) {
        passwords.put(norm(principal), password);
    }

    /** An entry, or its new attributes: its full name and attributes as "name=value" (an attribute may repeat). */
    void entry(String dn, String... attrs) {
        Map<String, List<String>> m = new ConcurrentHashMap<>();
        for (String a : attrs) {
            int eq = a.indexOf('=');
            m.computeIfAbsent(a.substring(0, eq).toLowerCase(Locale.ROOT), k -> new CopyOnWriteArrayList<>())
                    .add(a.substring(eq + 1));
        }
        entries.removeIf(e -> norm(e.dn).equals(norm(dn)));
        entries.add(new Entry(dn, m));
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (Socket s : open) s.close();
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                open.add(s);
                Thread t = new Thread(() -> serve(s), "fake-ldap-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket s) {
        String bound = null;
        try (s;
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream()) {
            for (Tlv msg; (msg = read(in)) != null; ) {
                List<Tlv> parts = kids(msg.v);
                int id = (int) number(parts.get(0).v);
                Tlv op = parts.get(1);
                if (op.tag == 0x60) {
                    List<Tlv> b = kids(op.v);
                    String name = text(b.get(1).v), pw = text(b.get(2).v);
                    boolean ok = !pw.isEmpty() && pw.equals(passwords.get(norm(name)));
                    bound = ok ? name : null;
                    out.write(message(id, 0x61, result(ok ? 0 : 49)));
                } else if (op.tag == 0x42) {
                    return;
                } else if (op.tag == 0x63) {
                    if (bound == null) {
                        out.write(message(id, 0x65, result(50)));
                        continue;
                    }
                    List<Tlv> q = kids(op.v);
                    String base = text(q.get(0).v);
                    long scope = number(q.get(1).v);
                    Tlv filter = q.get(6);
                    List<String> wanted = new ArrayList<>();
                    for (Tlv a : kids(q.get(7).v)) wanted.add(text(a.v).toLowerCase(Locale.ROOT));
                    for (Entry e : entries) {
                        boolean hit =
                                scope == 0 ? norm(e.dn).equals(norm(base)) : under(e.dn, base) && matches(filter, e);
                        if (hit) out.write(message(id, 0x64, found(e, wanted)));
                    }
                    out.write(message(id, 0x65, result(0)));
                }
                out.flush();
            }
        } catch (IOException | RuntimeException e) {
            // the client went away
        } finally {
            open.remove(s);
        }
    }

    private static boolean under(String dn, String base) {
        return base.isEmpty() || norm(dn).endsWith(norm(base));
    }

    private static boolean matches(Tlv f, Entry e) {
        switch (f.tag) {
            case 0xa0:
                for (Tlv k : kids(f.v)) if (!matches(k, e)) return false;
                return true;
            case 0xa1:
                for (Tlv k : kids(f.v)) if (matches(k, e)) return true;
                return false;
            case 0xa2:
                return !matches(kids(f.v).get(0), e);
            case 0xa3: {
                List<Tlv> av = kids(f.v);
                List<String> have = e.attrs.get(text(av.get(0).v).toLowerCase(Locale.ROOT));
                if (have == null) return false;
                String want = norm(text(av.get(1).v));
                for (String h : have) if (norm(h).equals(want)) return true;
                return false;
            }
            case 0x87: {
                String a = text(f.v).toLowerCase(Locale.ROOT);
                return a.equals("objectclass") || e.attrs.containsKey(a);
            }
            default:
                return false;
        }
    }

    private static String norm(String dn) {
        return dn.toLowerCase(Locale.ROOT).replaceAll("\\s*([,=])\\s*", "$1").trim();
    }

    private static byte[] found(Entry e, List<String> wanted) {
        ByteArrayOutputStream attrs = new ByteArrayOutputStream();
        for (Map.Entry<String, List<String>> a : e.attrs.entrySet()) {
            if (!wanted.isEmpty() && !wanted.contains(a.getKey())) continue;
            ByteArrayOutputStream vals = new ByteArrayOutputStream();
            for (String v : a.getValue()) vals.writeBytes(octets(v));
            attrs.writeBytes(tlv(0x30, octets(a.getKey()), tlv(0x31, vals.toByteArray())));
        }
        return concat(octets(e.dn), tlv(0x30, attrs.toByteArray()));
    }

    private static byte[] result(int code) {
        return concat(tlv(0x0a, new byte[] {(byte) code}), octets(""), octets(""));
    }

    private static byte[] message(int id, int op, byte[] body) {
        return tlv(0x30, tlv(0x02, integer(id)), tlv(op, body));
    }

    private static byte[] octets(String s) {
        return tlv(0x04, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] integer(long n) {
        int len = 1;
        while (len < 8 && (n >> (8 * len - 1)) != 0 && (n >> (8 * len - 1)) != -1) len++;
        byte[] b = new byte[len];
        for (int k = 0; k < len; k++) b[len - 1 - k] = (byte) (n >> (8 * k));
        return b;
    }

    private static byte[] tlv(int tag, byte[]... parts) {
        byte[] v = concat(parts);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        if (v.length < 128) out.write(v.length);
        else if (v.length < 256) {
            out.write(0x81);
            out.write(v.length);
        } else if (v.length < 65536) {
            out.write(0x82);
            out.write(v.length >> 8);
            out.write(v.length);
        } else {
            out.write(0x83);
            out.write(v.length >> 16);
            out.write(v.length >> 8);
            out.write(v.length);
        }
        out.writeBytes(v);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    private static String text(byte[] v) {
        return new String(v, StandardCharsets.UTF_8);
    }

    private static long number(byte[] v) {
        long n = v.length > 0 && v[0] < 0 ? -1 : 0;
        for (byte b : v) n = (n << 8) | (b & 0xff);
        return n;
    }

    private static Tlv read(InputStream in) throws IOException {
        int tag = in.read();
        if (tag < 0) return null;
        int len = in.read();
        if (len < 0) return null;
        if (len >= 0x80) {
            int bytes = len & 0x7f;
            len = 0;
            for (int k = 0; k < bytes; k++) {
                int b = in.read();
                if (b < 0) return null;
                len = (len << 8) | b;
            }
        }
        byte[] v = in.readNBytes(len);
        return v.length == len ? new Tlv(tag, v) : null;
    }

    private static List<Tlv> kids(byte[] v) {
        List<Tlv> out = new ArrayList<>();
        try (InputStream in = new java.io.ByteArrayInputStream(v)) {
            for (Tlv t; (t = read(in)) != null; ) out.add(t);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }
}
