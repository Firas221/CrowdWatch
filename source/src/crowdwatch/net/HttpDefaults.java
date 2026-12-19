package crowdwatch.net;

/**
 * Settings for the JDK's built-in HTTP server. The JDK reads them once, when the first HTTP server of the
 * process is created, so every class that creates one calls {@link #apply()} first. Without them a reply
 * can wait about 40 ms for the network to send it (TCP_NODELAY off). A setting given on the command line
 * with -D wins.
 */
final class HttpDefaults {
    private HttpDefaults() {}

    static {
        setDefault("sun.net.httpserver.nodelay", "true");
        setDefault("sun.net.httpserver.maxReqTime", String.valueOf(ApiServer.REQUEST_SECONDS));
        setDefault("sun.net.httpserver.maxRspTime", "30");
        // keep more idle keep-alive connections than the JDK default (200), or busy clients get dropped connections
        setDefault("sun.net.httpserver.maxIdleConnections", "4000");
    }

    /** Makes sure the settings are in place (the work is done once, when this class is loaded). */
    static void apply() {}

    // sets a system property unless it was given on the command line
    private static void setDefault(String key, String value) {
        if (System.getProperty(key) == null) System.setProperty(key, value);
    }
}
