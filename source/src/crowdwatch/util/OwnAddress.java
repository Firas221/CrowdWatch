package crowdwatch.util;

import crowdwatch.ds.LinkedList;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.Locale;

/**
 * Under which address phones and other computers reach this one. On the server's own screen the consoles are open at
 * "localhost", which on a phone means the phone itself: a code or an address with it leads nowhere.
 */
public final class OwnAddress {
    /** The address people use if it is another one, for example a name with a certificate: https://crowd.example.org */
    public static final String PROPERTY = "crowdwatch.publicUrl", VARIABLE = "CROWDWATCH_PUBLIC_URL";

    private OwnAddress() {}

    /** @return the address set with {@value #VARIABLE} or {@value #PROPERTY}, without a slash at its end, or null */
    public static String set() {
        String url = System.getProperty(PROPERTY, System.getenv(VARIABLE));
        if (url == null || !url.trim().matches("(?i)https?://[^\\s/?#\"'<>]+/*")) return null;
        return url.trim().replaceAll("/+$", "");
    }

    /**
     * @param host the Host header of a request, with or without a port, or null
     * @return true if that name means this computer only here
     */
    public static boolean onlyHere(String host) {
        String h = host == null ? "" : name(host).toLowerCase(Locale.ROOT);
        return h.isEmpty()
                || h.equals("localhost")
                || h.endsWith(".localhost")
                || h.startsWith("127.")
                || h.equals("0.0.0.0")
                || h.equals("[::1]");
    }

    /** @return a host without its port */
    public static String name(String host) {
        return host.replaceFirst(":\\d+$", "");
    }

    /**
     * @param host  the Host header of the request this is for
     * @param https whether the server speaks HTTPS
     * @return the start of every link for phones, "http://192.168.1.20:8080", or null if this computer has no network
     */
    public static String base(String host, boolean https) {
        if (set() != null) return set();
        String scheme = https ? "https://" : "http://";
        if (!onlyHere(host)) return scheme + host;
        LinkedList<String> all = all();
        return all.isEmpty() ? null : scheme + all.getFirst() + (host == null ? "" : host.substring(name(host).length()));
    }

    /** @return this computer's IPv4 addresses in its networks, the likeliest first */
    public static LinkedList<String> all() {
        LinkedList<String> likely = new LinkedList<>(), others = new LinkedList<>();
        String outgoing = outgoing();
        if (outgoing != null) likely.addLast(outgoing);
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
                // networks between this computer and programs on it: no phone is there
                boolean inside = (n.getName() + " " + n.getDisplayName())
                        .toLowerCase(Locale.ROOT)
                        .matches(".*(docker|veth|virbr|vmnet|vbox|virtual|hyper-v|wsl).*");
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress() && !likely.contains(ip))
                        (inside ? others : likely).addLast(ip);
                }
            }
        } catch (SocketException e) {
            Log.warn("the addresses of this computer cannot be listed (" + e.getMessage() + ")");
        }
        for (String ip : others) likely.addLast(ip);
        return likely;
    }

    // the address this computer would use to reach another network; nothing is sent
    private static String outgoing() {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1}), 9));
            InetAddress a = s.getLocalAddress();
            return a instanceof Inet4Address && !a.isAnyLocalAddress() && !a.isLoopbackAddress() ? a.getHostAddress() : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null; // a network without a way out: the list of its cards says it
        }
    }
}
