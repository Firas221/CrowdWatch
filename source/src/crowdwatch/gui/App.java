package crowdwatch.gui;

import java.nio.file.Path;
import crowdwatch.core.*;
import crowdwatch.db.Database;
import crowdwatch.util.KeepAwake;
import crowdwatch.util.Log;
import crowdwatch.util.LogFiles;
import crowdwatch.util.OwnAddress;
import java.util.Locale;

/**
 * Program entry point.
 * <p>
 * Without arguments (or with a venue code or .venue file) it starts the JavaFX desktop console
 * when JavaFX is on the class path; otherwise it says how to start it. With
 * {@code --server <venue> [port] [api-key]} it runs without a window as a network server; with
 * {@code --standby <venue> <port> <main-server-url> [api-key]} it waits as that server's standby.
 * A server that steps down for another one goes on as that one's standby, and a standby that takes
 * over goes on as the server.
 */
public class App {
    /**
     * The data folder: databases, logs, accounts, reports, keys. {@code crowdwatch-data} in the working folder, or
     * the folder given with {@code -Dcrowdwatch.data=...}.
     */
    public static final String DATA_DIR = System.getProperty("crowdwatch.data", "crowdwatch-data");

    /** @return true if something was saved for the venue */
    public static boolean hasDatabase(String code) {
        return new java.io.File(DATA_DIR, Database.safeName(code)).isDirectory();
    }

    /** @return a path inside the data folder */
    public static Path data(String... parts) {
        return Path.of(DATA_DIR, parts);
    }

    /**
     * @param code venue code, used as the folder name (unsafe characters replaced)
     * @return the venue's database, or null if the Derby driver is missing
     */
    public static Database openDatabase(String code) {
        return Database.driverAvailable() ? new Database(DATA_DIR + "/" + Database.safeName(code)) : null;
    }

    /**
     * Loads the venue from its database if it was saved before; for a new, empty database
     * loads the profile with its sample data.
     * <p>
     * If the database exists but cannot be opened or read (most often because another CrowdWatch
     * program already has it open), this method refuses instead of quietly showing sample data:
     * an operator must never mistake made-up counts and units for the real ones.
     *
     * @param db the venue's database, or null to run in memory with sample data
     * @return a message for the user saying which happened
     * @throws IllegalStateException with a readable reason if the database cannot be used
     */
    public static String loadOrSeed(CrowdMonitor m, Database db, VenueProfile p) {
        return loadOrSeed(m, db, p, false);
    }

    /**
     * @param tookOver true for a standby that takes over: the main server's layout counts, not this computer's copy of
     *                 the venue file
     */
    static String loadOrSeed(CrowdMonitor m, Database db, VenueProfile p, boolean tookOver) {
        IllegalStateException nothing = p.problem() == null
                ? null
                : new IllegalStateException(
                        "The venue file cannot be used (" + p.problem() + "), and no layout is saved for " + p.code);
        if (db == null) {
            if (nothing != null) throw nothing;
            m.loadVenue(p, true);
            return "Running in memory with sample data for " + p.name + ": nothing will be saved.";
        }
        // handover reports are written next to the databases, one folder per venue
        m.setReportFolder(data("reports", Database.safeName(p.code)));
        try {
            db.check();
            if (db.load(m, p, !tookOver))
                return "Loaded " + m.venueName() + " from the database."
                        + (db.fileNote() == null ? "" : " " + db.fileNote() + ".");
        } catch (Exception e) {
            throw new IllegalStateException("The database for " + p.name + " cannot be used: " + db.whyNot(e) + wayOut(p.code, db, e));
        }
        if (nothing != null) throw nothing;
        m.loadVenue(p, true);
        return "New database for " + p.name + " created with its sample data.";
    }

    // how to go on without the database as it is: with the newest backup, if its files are the trouble
    private static String wayOut(String code, Database db, Exception e) {
        if (Database.inUse(e) || e instanceof IllegalStateException || db.diskFull() || !db.writable()) return "";
        crowdwatch.ds.LinkedList<String> days = crowdwatch.db.Restore.dates(new java.io.File(DATA_DIR), code);
        return days.isEmpty()
                ? ""
                : ". If its files are damaged, bring back the newest backup: java -jar CrowdWatch.jar --restore " + code + " "
                        + days.getLast();
    }

    /** Lowest Java version: the database (Apache Derby 10.17) needs Java 21. */
    public static final int JAVA_NEEDED = 21;

    /**
     * Stops with a clear message on a Java older than {@link #JAVA_NEEDED}, and sets up the socket folder
     * ({@link #useSocketFolder()}). Call it first, before anything opens a network connection.
     */
    public static void requireJava() {
        useSocketFolder();
        int v = Runtime.version().feature();
        if (v >= JAVA_NEEDED) return;
        System.err.println("ERROR: CrowdWatch needs Java " + JAVA_NEEDED + " or later; this is Java " + v
                + ". Install a Java " + JAVA_NEEDED + " JDK (for example Eclipse Temurin 21) and run it again.");
        System.exit(1);
    }

    /**
     * On Windows Java opens a small local socket file for every network selector (the web server, HTTP
     * clients, feeds, the standby). It puts it in the user's Temp folder, and where that folder refuses it
     * (seen with some user profiles and security software) every network part fails with "Unable to
     * establish loopback connection". Seen on a PC where every socket file inside the user's profile
     * folder was made but could not be opened, whatever the folder. So the files go to
     * {@code crowdwatch-data\sockets} when that is outside the profile and short enough for a socket name
     * (Windows allows about 100 characters with the file name), else to {@code %ProgramData%\CrowdWatch\sockets}.
     * It does nothing if {@code -Djdk.net.unixdomain.tmpdir} was given or on other systems; if no folder can be
     * made Java uses Temp as before. Java reads the setting once, so this must run before the first network use.
     */
    static void useSocketFolder() {
        if (System.getProperty("jdk.net.unixdomain.tmpdir") != null
                || !System.getProperty("os.name", "").startsWith("Windows")) return;
        String programData = System.getenv("ProgramData");
        for (Path dir : new Path[] {
            data("sockets"), programData == null ? null : Path.of(programData, "CrowdWatch", "sockets")
        }) {
            try {
                if (dir == null) continue;
                java.nio.file.Files.createDirectories(dir);
                // the real path: no short 8.3 names, so the profile check below sees the same spelling
                Path real = dir.toRealPath();
                if (real.toString().length() > 80 || insideProfile(real)) continue;
                System.setProperty("jdk.net.unixdomain.tmpdir", real.toString());
                return;
            } catch (Exception e) {
                // cannot be made or read here: try the next folder
            }
        }
    }

    // true if the folder is inside the user's profile folder (C:\Users\<name>)
    private static boolean insideProfile(Path dir) {
        try {
            // whole folder names, ignoring case on Windows
            return dir.startsWith(Path.of(System.getProperty("user.home")).toRealPath());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Starts CrowdWatch.
     *
     * @param args none for the venue chooser of the JavaFX console; a venue code or file to open it
     *             directly; or --server &lt;venue&gt; [port] [api-key] for headless mode
     */
    public static void main(String[] args) throws Exception {
        requireJava();
        switch (args.length > 0 ? args[0] : "") {
            case "--user" -> user(args);
            case "--site" -> site(args);
            case "--restore" -> restore(args);
            case "--check-audit" -> checkAudit(args);
            case "--witness" -> witness(args);
            case "--handover" -> handover(args);
            case "--server", "--drill", "--standby" -> server(args);
            default -> desktop(args);
        }
    }

    /** Environment variables with the control key and the scout key; a key on the command line shows in the task list. */
    public static final String CONTROL_KEY_VARIABLE = "CROWDWATCH_CONTROL_KEY",
            SCOUT_KEY_VARIABLE = "CROWDWATCH_SCOUT_KEY";
    // --open: a server without users and keys listens to the whole network, for a demonstration
    private static boolean openToAll = "1".equals(System.getenv("CROWDWATCH_OPEN"));

    /** @return a key from the command line or, if none is given there, from the environment; null if there is none */
    private static String key(String[] args, int at, String variable) {
        String k = args.length > at && !args[at].isBlank() ? args[at] : System.getenv(variable);
        return k == null || k.isBlank() ? null : k;
    }

    /**
     * --server, --drill and --standby (each may add --https): a server without a window. A drill runs the venue's
     * sample data and is never saved; a server that steps down for another one goes on as its standby.
     */
    private static void server(String[] args) throws Exception {
        boolean https = false, drill = args[0].equals("--drill");
        int n = 0;
        for (String a : args)
            if (a.equals("--https")) https = true;
            else if (a.equals("--open")) openToAll = true;
            else n++;
        String[] rest = new String[n];
        n = 0;
        for (String a : args) if (!a.equals("--https") && !a.equals("--open")) rest[n++] = a;
        if (drill) {
            // --drill <venue> [port] [file.drill]: a training server with the venue's sample data, never saved
            String script = rest.length > 3 ? rest[3] : null;
            String[] srv = {"--server", rest.length > 1 ? rest[1] : "airport", rest.length > 2 ? rest[2] : "8081"};
            headless(srv, https, true, script);
        } else if (rest[0].equals("--standby")) standby(rest, https);
        else {
            String to = headless(rest, https, false, null);
            if (to != null) standby(follow(rest, to), https);
        }
    }

    /** The desktop console (JavaFX); without JavaFX on the path, how to start it and the other modes. */
    private static void desktop(String[] args) throws Exception {
        // the desktop console is the JavaFX one (run.bat / run.sh put JavaFX on the path)
        try {
            Class.forName("javafx.application.Application");
        } catch (ClassNotFoundException e) {
            System.out.println(
                    "The desktop console needs JavaFX: start it with program/run.bat (Windows) or ./run.sh (macOS, Linux).");
            System.out.println(
                    "Server without a window: java -jar CrowdWatch.jar --server <airport|stadium|umrah|file.venue> [port] [control-key] [scout-key] [--https]");
            System.out.println("Restore: java -jar CrowdWatch.jar --restore <venue> [date]   (stop the server first)");
            System.out.println(
                    "Standby: java -jar CrowdWatch.jar --standby <venue> <port> <main-server-url> [control-key] [scout-key] [--https]");
            System.out.println(
                    "Hand back: java -jar CrowdWatch.jar --handover <main-server-url>   Witness: --witness [port]");
            System.out.println(
                    "Users: java -jar CrowdWatch.jar --user <name> <OPERATOR|OFFICER|ADMIN>   Sites: --site list   Drill: --drill <venue> [port] [file.drill]");
            return;
        }
        Class.forName("crowdwatch.fx.FxLauncher")
                .getMethod("main", String[].class)
                .invoke(null, (Object) args);
    }

    /**
     * --restore &lt;venue&gt; lists the venue's daily backups; --restore &lt;venue&gt; &lt;date&gt; brings back
     * that day's database and users file (see {@link crowdwatch.db.Restore}). Exit code 1 on failure.
     */
    private static void restore(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: java -jar CrowdWatch.jar --restore <airport|stadium|umrah|file.venue> [date]");
            return;
        }
        String code = venue(args[1]).venue().code;
        java.io.File data = new java.io.File(DATA_DIR);
        if (args.length < 3) {
            crowdwatch.ds.LinkedList<String> days = crowdwatch.db.Restore.dates(data, code);
            System.out.println(
                    days.isEmpty()
                            ? "No backups of " + code + " yet."
                            : "Backups of " + code + ": " + String.join(", ", days.toArray(new String[0])));
            return;
        }
        try {
            System.out.println(crowdwatch.db.Restore.run(data, code, args[2]));
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.out.println("ERROR: " + e.getMessage());
            System.exit(1);
        } finally {
            Database.shutdown();
        }
    }

    // the standby arguments for following the server at url: same venue, port and keys
    private static String[] follow(String[] server, String url) {
        String[] sb = new String[Math.max(4, server.length + 1)];
        sb[0] = "--standby";
        sb[1] = server[1];
        sb[2] = server.length > 2 ? server[2] : "8080";
        sb[3] = url;
        for (int k = 3; k < server.length; k++) sb[k + 1] = server[k];
        return sb;
    }

    /** --witness [port]: runs the witness that decides which server is in charge (see {@link crowdwatch.net.Witness}). */
    private static void witness(String[] args) throws Exception {
        String key = crowdwatch.net.Standby.key();
        if (key == null) {
            System.out.println(
                    "ERROR: set the same " + crowdwatch.net.Standby.KEY_VARIABLE + " here and on both servers.");
            System.exit(1);
        }
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8090;
        crowdwatch.net.Witness w = new crowdwatch.net.Witness(key, data("witness-leases.txt"));
        KeepAwake.start(Log::warn);
        System.out.println(
                "CrowdWatch witness on port " + w.start(port) + ": set " + crowdwatch.net.Standby.WITNESS_VARIABLE
                        + "=http://<this-pc>:" + port + " on the main server and the standby.");
        Thread.currentThread().join();
    }

    /** --handover &lt;main-url&gt;: asks the main server to hand the venue to its standby (the switch back). */
    private static void handover(String[] args) {
        if (args.length < 2) {
            System.out.println("Usage: java -jar CrowdWatch.jar --handover <main-server-url>");
            return;
        }
        String key = crowdwatch.net.Standby.key();
        if (key == null) {
            System.out.println("ERROR: set the same " + crowdwatch.net.Standby.KEY_VARIABLE + " as on the servers.");
            System.exit(1);
        }
        String r = crowdwatch.net.Standby.handover(args[1], key);
        System.out.println(r);
        if (r.startsWith("refused") || r.contains("did not answer")) System.exit(1);
    }

    /**
     * Standby mode: keeps a copy of the main server's venue and, when the main server stops
     * answering, takes over as the venue's server on this computer with the same keys and port.
     * Needs the standby key ({@value crowdwatch.net.Standby#KEY_VARIABLE}) and the main server's data
     * key (its data.key in crowdwatch-data, or {@value crowdwatch.db.FieldCipher#KEY_VARIABLE}).
     */
    private static void standby(String[] args, boolean https) throws Exception {
        if (args.length < 4) {
            System.out.println(
                    "Usage: java -jar CrowdWatch.jar --standby <airport|stadium|umrah|file.venue> <port> <main-server-url> [control-key] [scout-key] [--https]");
            return;
        }
        VenueProfile p = venue(args[1]).venue();
        checkStandbySetup(p);
        if (p.problem() != null)
            System.out.println("WARNING: the venue file cannot be used (" + p.problem() + "). The standby follows " + p.code
                    + " all the same; put the file right before this server is ever started on its own.");
        String key = crowdwatch.net.Standby.key();
        KeepAwake.start(Log::warn);
        while (true) {
            java.io.PrintStream out = System.out, err = System.err;
            LogFiles.tee(data("logs"), Database.safeName(p.code) + "-standby");
            String witness = crowdwatch.net.Standby.witness();
            crowdwatch.net.Standby s = new crowdwatch.net.Standby(
                            args[3],
                            key,
                            data(),
                            p.code,
                            crowdwatch.net.Standby.COPY_SECONDS * 1000L,
                            crowdwatch.net.Standby.CHECK_SECONDS * 1000L,
                            crowdwatch.net.Standby.MISSES,
                            System.out::println)
                    .witness(witness)
                    .serving(Integer.parseInt(args[2]), https)
                    .keys(key(args, 4, CONTROL_KEY_VARIABLE), key(args, 5, SCOUT_KEY_VARIABLE), openToAll);
            System.out.println("STANDBY for " + p.name + ": following each change from " + args[3]
                    + " as it happens (and a full copy every " + crowdwatch.net.Standby.COPY_SECONDS
                    + " s); taking over on port " + args[2] + " after " + crowdwatch.net.Standby.MISSES
                    + " checks in a row without an answer (" + crowdwatch.net.Standby.CHECK_SECONDS + " s apart)"
                    + " if the witness at " + witness + " agrees.");
            boolean took = s.watch();
            System.setOut(out);
            System.setErr(err);
            if (!took) return;
            String[] srv = new String[args.length - 1];
            srv[0] = "--server";
            srv[1] = args[1];
            srv[2] = args[2];
            for (int k = 4; k < args.length; k++) srv[k - 1] = args[k];
            tookOverNote = s.note();
            String to = headless(srv, https, false, null, args[3], true);
            if (to == null) return;
            args = follow(srv, to);
        }
    }

    // exits with code 1 unless the standby key, the database driver and the main server's data key are there
    private static void checkStandbySetup(VenueProfile p) {
        String problem = crowdwatch.net.Standby.setupProblem();
        if (problem != null) {
            System.out.println("ERROR: " + problem);
            System.exit(1);
        }
        Database own = openDatabase(p.code);
        if (own == null) {
            System.out.println("ERROR: the database driver is missing (program/lib/derby*.jar).");
            System.exit(1);
        }
        if (!own.hasDataKey()) {
            System.out.println("ERROR: copy the main server's " + own.keyFile().getPath() + " here, or set "
                    + crowdwatch.db.FieldCipher.KEY_VARIABLE + " to its key.");
            System.exit(1);
        }
    }

    /**
     * Headless server mode: no window. Prints alerts to the console, saves to the database every
     * 60 seconds, and saves again when the program is stopped with Ctrl+C (shutdown hook).
     * Refuses to start (exit code 1) if the venue's database cannot be used, and prints a clear
     * message if an autosave or the final save fails. Messages for units whose device is offline
     * are printed as "RADIO &gt;&gt; unit: text" for a radio operator ({@link ConsoleRelay}); every
     * message also goes to the venue's radio gateway if one is configured. The {@link Watchdog} runs the officer and acknowledgement checks.
     */
    private static String headless(String[] args, boolean https, boolean drill, String drillScript) throws Exception {
        return headless(args, https, drill, drillScript, crowdwatch.net.Failover.configuredPeer(), false);
    }

    // what a standby that takes over tells the control room
    private static String tookOverNote;

    // what the shutdown hook stops: the server running now
    private static final java.util.concurrent.atomic.AtomicReference<Runnable> STOP =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static boolean hooked;

    /**
     * @param peer     the other server's address, or null
     * @param tookOver true if this was the standby until now
     * @return the address of the server this one stepped down to (the program goes on as its standby), or null
     */
    private static String headless(
            String[] args, boolean https, boolean drill, String drillScript, String peer, boolean tookOver)
            throws Exception {
        if (args.length < 2) {
            System.out.println(
                    "Usage: java -jar CrowdWatch.jar --server <airport|stadium|umrah|file.venue> [port] [control-key] [scout-key] [--https]");
            return null;
        }
        VenueChoice choice = venue(args[1]);
        VenueProfile p = choice.venue();
        int port = args.length > 2 ? Integer.parseInt(args[2]) : 8080;
        forgetOldStopRequest(stopRequest(p.code, drill));
        CrowdMonitor m = new CrowdMonitor(Clock.SYSTEM);
        // console output also goes to daily log files (30 days kept)
        java.io.PrintStream out = System.out, err = System.err;
        LogFiles.tee(data("logs"), Database.safeName(p.code) + (drill ? "-drill" : ""));
        Database db = loadForServer(m, p, drill, tookOver);
        if (choice.news() != null && !drill) m.systemAlert(choice.news());
        crowdwatch.net.Accounts accounts = openAccounts(db, p.code + (drill ? "-drill" : ""));
        crowdwatch.net.ApiServer api = newApi(m, args, accounts, db, drill);
        crowdwatch.net.Failover failover = null;
        if (db != null && crowdwatch.net.Standby.key() != null) {
            Path data = data();
            long term = crowdwatch.net.Standby.term(data, p.code);
            String witness = crowdwatch.net.Standby.witness();
            failover = newFailover(api, p, peer, data, term, witness);
            if (failover.step().equals("stepped down")) {
                System.out.println("Another server is in charge of " + p.name + "; this one starts as its standby.");
                db.close();
                System.setOut(out);
                System.setErr(err);
                return failover.peer();
            }
            takeCharge(api, m, term, witness);
            if (tookOver && tookOverNote != null) m.systemAlert(tookOverNote);
        }
        Watchdog watchdog = new Watchdog(m);
        watchdog.start();
        crowdwatch.ds.LinkedList<crowdwatch.feed.CrowdFeed> feeds =
                crowdwatch.feed.Feeds.start(m, m.venue().feeds, System.out::println);
        crowdwatch.core.Notifier notifier = startNotifierAndDrill(m, drillScript);
        printWhoCanSignIn(accounts, api, args);
        crowdwatch.db.Autosave saver = startAutosave(db, m); // before the first request: its answer waits for a save
        api.setSaver(saver);
        int bound;
        try {
            bound = api.start(port, https ? tls(m) : null);
        } catch (java.net.BindException e) {
            return notStarted("port " + port + " cannot be used (" + e.getMessage() + "). Another program has it, perhaps another "
                    + "CrowdWatch server: stop that one, or start this one with another port.");
        } catch (java.io.IOException e) {
            return notStarted((https ? "HTTPS cannot be used, look at the certificate and its password: " : "") + e.getMessage());
        }
        System.out.println("CrowdWatch server for " + m.venueName() + " on " + (https ? "https" : "http")
                + "://localhost:" + bound + "/  (Ctrl+C to stop)");
        if (!api.onlyThisComputer()) printAddress(OwnAddress.base("localhost:" + bound, https));
        KeepAwake.start(m::systemAlert);
        if (db != null) printStorage(db);
        crowdwatch.net.Failover fo = failover;
        Runnable stop = stopAction(fo, api, feeds, notifier, watchdog, saver, m, db, accounts);
        STOP.set(stop);
        hookShutdown();
        watchForStopRequest(stopRequest(p.code, drill));
        if (fo == null) {
            Thread.currentThread().join();
            return null;
        }
        return runUntilStepDown(fo, stop, db, out, err);
    }

    /**
     * Opens the venue's database (none for a drill) and loads it, or the sample data; exits with code 1 if the
     * database cannot be used. Alerts and unit messages are printed from the start.
     *
     * @return the database, or null for a drill
     */
    private static Database loadForServer(CrowdMonitor m, VenueProfile p, boolean drill, boolean tookOver) {
        Database db = drill ? null : openDatabase(p.code);
        if (drill)
            System.out.println("DRILL: a training server with the sample data of " + p.name
                    + " - nothing is saved and the real venue is not touched.");
        // with a standby set up, nothing leaves this server until it knows it is in charge
        if (db != null && crowdwatch.net.Standby.key() != null) m.standBy("checking who is in charge");
        printAlerts(m); // before loading, so alerts from the sample data are printed too
        try {
            System.out.println(loadOrSeed(m, db, p, tookOver));
        } catch (IllegalStateException e) {
            notStarted(e.getMessage());
        }
        connectChannels(m); // after loading, so whoever has an open task or order gets it (again)
        return db;
    }

    /**
     * Removes a stop request left over from before, so it cannot stop a new server. This is the first thing a server does:
     * one that comes while it starts is meant for this one.
     */
    private static void forgetOldStopRequest(Path request) {
        try {
            java.nio.file.Files.deleteIfExists(request);
            java.nio.file.Files.deleteIfExists(request.resolveSibling(request.getFileName() + ".done"));
        } catch (java.io.IOException e) {
            crowdwatch.util.Log.warn("an old stop request could not be removed: " + request + " (" + e.getMessage() + ")");
        }
    }

    private static String notStarted(String why) {
        System.out.println("ERROR: " + why);
        System.out.println("Server not started.");
        System.exit(1);
        return null;
    }

    /** This server is in charge: the API opens (at once without a witness) and messages go out again. */
    private static void takeCharge(crowdwatch.net.ApiServer api, CrowdMonitor m, long term, String witness) {
        if (witness == null) api.resume();
        if (!api.paused()) m.takeCharge();
        System.out.println("Term " + term
                + ": a standby server can follow each change of this venue as it happens with "
                + crowdwatch.net.Standby.KEY_VARIABLE
                + (witness == null ? "." : "; the witness at " + witness + " decides which server is in charge."));
    }

    /**
     * The file that asks the server of a venue to save and stop: {@code crowdwatch-data/stop-<venue>}
     * ({@code stop-<venue>-drill} for a drill). The stop-server scripts make it.
     */
    public static Path stopRequest(String venueCode, boolean drill) {
        return data("stop-" + Database.safeName(venueCode) + (drill ? "-drill" : ""));
    }

    /**
     * Watches for the stop request: when it appears the server removes it and stops as Ctrl+C would, saving first.
     * This is the way to stop a server gracefully on Windows, where ending a task or a process (the service's
     * "end task", closing the window) gives the program no chance to save.
     */
    private static void watchForStopRequest(Path request) {
        Thread t = new Thread(
                () -> {
                    while (true) {
                        try {
                            Thread.sleep(1000);
                            if (java.nio.file.Files.deleteIfExists(request)) {
                                System.out.println("Stop requested (" + request.getFileName()
                                        + "): saving and stopping.");
                                // save here, then say so: the script waiting for it may end the task right after
                                Runnable stop = STOP.getAndSet(null);
                                if (stop != null) stop.run();
                                Path done = request.resolveSibling(request.getFileName() + ".done");
                                try {
                                    java.nio.file.Files.writeString(done, "stopped\n");
                                } catch (java.io.IOException e) {
                                    crowdwatch.util.Log.warn("could not write " + done + ": " + e.getMessage());
                                }
                                // exit is called from this thread, which nothing waits for;
                                // the hook closes the database
                                System.exit(0);
                            }
                        } catch (InterruptedException e) {
                            return;
                        } catch (java.io.IOException e) {
                            // cannot be read now (antivirus, a share): look again in a second
                        }
                    }
                },
                "stop-request");
        t.setDaemon(true);
        t.start();
    }

    /** Once per program: Ctrl+C stops whichever server is running and shuts the database down. */
    private static void hookShutdown() {
        if (hooked) return;
        hooked = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Runnable r = STOP.get();
            if (r != null) r.run();
            Database.shutdown();
        }));
    }

    /**
     * Runs as the server in charge until the failover steps it down, then stops it.
     *
     * @return the address of the server now in charge (this program goes on as its standby)
     */
    private static String runUntilStepDown(
            crowdwatch.net.Failover fo, Runnable stop, Database db, java.io.PrintStream out, java.io.PrintStream err)
            throws InterruptedException {
        fo.start();
        fo.awaitStepDown();
        STOP.set(null);
        stop.run();
        db.close();
        System.out.println("This server stepped down; it goes on as the standby of "
                + (fo.peer() == null ? "the server in charge" : fo.peer()) + ".");
        System.setOut(out);
        System.setErr(err);
        if (fo.peer() == null) {
            System.out.println("ERROR: the address of the server in charge is not known; set "
                    + crowdwatch.net.Failover.PEER_VARIABLE + " and start this one again.");
            System.exit(1);
        }
        return fo.peer();
    }

    /** The API server for the venue, with its accounts, database and drill setting. */
    private static crowdwatch.net.ApiServer newApi(
            CrowdMonitor m, String[] args, crowdwatch.net.Accounts accounts, Database db, boolean drill) {
        crowdwatch.net.ApiServer api = new crowdwatch.net.ApiServer(
                m,
                key(args, 3, CONTROL_KEY_VARIABLE),
                key(args, 4, SCOUT_KEY_VARIABLE),
                crowdwatch.net.ApiServer.RATE_LIMIT);
        api.setAccounts(accounts);
        accounts.onWarning(m::systemAlert);
        if (openToAll) api.openToAll();
        api.setDatabase(db);
        api.setDataFolder(data());
        api.setDrill(drill);
        return api;
    }

    /**
     * Sets the API up to be followed by a standby and makes the failover that decides, with the witness, which
     * server is in charge. Without a witness the API is paused until the first check.
     */
    private static crowdwatch.net.Failover newFailover(
            crowdwatch.net.ApiServer api, VenueProfile p, String peer, Path data, long term, String witness) {
        api.setStandby(crowdwatch.net.Standby.key(), ACCOUNTS_FILE, term);
        crowdwatch.net.Failover failover = new crowdwatch.net.Failover(
                api,
                crowdwatch.net.Standby.key(),
                p.code,
                witness,
                crowdwatch.net.Standby.holder(data, p.code),
                peer,
                crowdwatch.net.Standby.CHECK_SECONDS * 1000L,
                crowdwatch.net.Standby.MISSES,
                System.out::println);
        if (witness == null) {
            System.out.println("WARNING: no witness is set (" + crowdwatch.net.Standby.WITNESS_VARIABLE
                    + "), so a standby will not start for this venue.");
            api.pause("checking who is in charge");
        }
        return failover;
    }

    /** Prints every alert; the output is kept in log files, so it holds no personal details. */
    private static void printAlerts(CrowdMonitor m) {
        m.addListener(new MonitorListener() {
            public void onAlert(crowdwatch.model.Alert a) {
                System.out.println(m.hidePersonal(forLog(a)));
            }
        });
    }

    /**
     * Messages for units without an online device are printed for a radio operator, who sees them whole; the log files,
     * and the output of a service nobody watches, hold no personal details. All messages go to the radio gateway.
     */
    private static void connectChannels(CrowdMonitor m) {
        String gateway = m.venue().gateway;
        m.addChannel(
                atTerminal()
                        ? new ConsoleRelay(LogFiles.console(), LogFiles.files(), m::hidePersonal, Clock.SYSTEM)
                        : new ConsoleRelay(null, System.out, m::hidePersonal, Clock.SYSTEM));
        if (gateway != null) {
            m.addChannel(new crowdwatch.net.HttpGatewayChannel(gateway));
            System.out.println("Unit messages are also sent to the radio gateway " + gateway);
        }
    }

    // what a unit, a visitor or the control room wrote may name anyone: the log says only that they wrote
    private static String forLog(crowdwatch.model.Alert a) {
        String line = a.toString();
        int text = a.kind == crowdwatch.model.Enums.AlertKind.MESSAGE
                        || a.kind == crowdwatch.model.Enums.AlertKind.VISITOR
                        || a.kind == crowdwatch.model.Enums.AlertKind.BROADCAST
                ? line.indexOf(": ")
                : -1;
        return text < 0 ? line : line.substring(0, text) + ": (message)";
    }

    /** @return true if this program was started in a terminal window, where a person can read what it prints */
    static boolean atTerminal() {
        java.io.Console c = System.console();
        if (c == null) return false;
        try {
            // since Java 22 there is always a console, and it says itself whether it is a terminal
            return (Boolean) java.io.Console.class.getMethod("isTerminal").invoke(c);
        } catch (ReflectiveOperationException olderJava) {
            return true;
        }
    }

    /** Sends urgent alerts nobody deals with to the venue's notify address, and starts a drill script. */
    private static crowdwatch.core.Notifier startNotifierAndDrill(CrowdMonitor m, String drillScript) throws Exception {
        VenueProfile p = m.venue();
        crowdwatch.core.Notifier notifier = null;
        if (p.notifyUrl != null) {
            notifier = new crowdwatch.core.Notifier(m, p.notifyUrl, p.notifyMinutes);
            notifier.start();
            System.out.println("Urgent alerts nobody deals with in " + p.notifyMinutes + " min are sent to "
                    + java.net.URI.create(p.notifyUrl).getHost());
        }
        if (drillScript != null) {
            crowdwatch.feed.DrillScript ds = crowdwatch.feed.DrillScript.read(Path.of(drillScript));
            ds.start(m);
            System.out.println("Drill script started: " + ds.name());
        }
        return notifier;
    }

    /** The address for phones and other computers, and whether others in the network can read what is sent there. */
    private static void printAddress(String base) {
        System.out.println(
                base == null
                        ? "This computer is not connected to a network: phones and other computers cannot reach it."
                        : "Phones and other computers: " + base + "/   scouts: " + base + "/scout"
                                + (System.getProperty("os.name").startsWith("Windows")
                                        ? "\nIf they cannot open it, the Windows firewall keeps them out: run allow-phones.bat as administrator."
                                        : ""));
        if (base != null && base.startsWith("http://"))
            System.out.println("WARNING: the connection is NOT ENCRYPTED: others in the same network can read passwords, keys "
                    + "and what phones send. For real use start with HTTPS (CROWDWATCH_HTTPS=1 or --https, see the guide).");
    }

    // a shorter control key can be found by trying
    private static final int SHORT_KEY = 12;

    /** Says whether personal logins are on, and warns when nobody needs to sign in at all or a key is not safe. */
    private static void printWhoCanSignIn(
            crowdwatch.net.Accounts accounts, crowdwatch.net.ApiServer api, String[] args) {
        String control = key(args, 3, CONTROL_KEY_VARIABLE);
        if (accounts.hasUsers())
            System.out.println("Personal logins are on: " + accounts.users().length
                    + " user(s). Every change is written to the audit log.");
        else if (api.onlyThisComputer())
            System.out.println("ONLY THIS COMPUTER can connect: there are no users and no control key. Add users with: "
                    + "java -jar CrowdWatch.jar --user <name> <ROLE>, then start again. (--open lets everybody on the "
                    + "network read and change everything, for a demonstration.)");
        else if (control == null)
            System.out.println("WARNING: no users and no control key, and --open: anyone on the network can read and "
                    + "change everything. Never run a real venue like this.");
        if (control != null && control.length() < SHORT_KEY)
            System.out.println("WARNING: the control key is short enough to be guessed; it opens everything. Use at least "
                    + SHORT_KEY + " characters, or personal logins only.");
        if (args.length > 3 && !args[3].isBlank())
            System.out.println("NOTE: a key on the command line can be read by everybody who uses this computer. Set "
                    + CONTROL_KEY_VARIABLE + " (and " + SCOUT_KEY_VARIABLE + ") instead.");
    }

    /** Where backups are copied and how personal fields are encrypted. */
    private static void printStorage(Database db) {
        if (Database.backupCopyFolder() != null)
            System.out.println("Daily backups are also copied to "
                    + Database.backupCopyFolder().getAbsolutePath());
        System.out.println("Saved before a phone or a browser is told \"OK\", "
                + (crowdwatch.db.Autosave.AFTER_CHANGE_SECONDS > 0
                        ? crowdwatch.db.Autosave.AFTER_CHANGE_SECONDS + " s after any other change "
                        : "")
                + "and every " + AUTOSAVE_SECONDS + " s"
                + "; personal fields are encrypted with "
                + (System.getenv(crowdwatch.db.FieldCipher.KEY_VARIABLE) != null
                        ? crowdwatch.db.FieldCipher.KEY_VARIABLE
                        : db.keyFile().getPath() + " - keep a copy of it apart from the backups"));
    }

    /** Saves for whoever waits, soon after each change and every {@link #AUTOSAVE_SECONDS} seconds (nothing in a drill). */
    private static crowdwatch.db.Autosave startAutosave(Database db, CrowdMonitor m) {
        return crowdwatch.db.Autosave.start(
                m, () -> db, why -> System.out.println(m.now() + "  AUTOSAVE FAILED: " + why));
    }

    /** Stops everything in order and saves a last time (on Ctrl+C, or when this server steps down). */
    private static Runnable stopAction(
            crowdwatch.net.Failover fo,
            crowdwatch.net.ApiServer api,
            crowdwatch.ds.LinkedList<crowdwatch.feed.CrowdFeed> feeds,
            crowdwatch.core.Notifier notifier,
            Watchdog watchdog,
            crowdwatch.db.Autosave saver,
            CrowdMonitor m,
            Database db,
            crowdwatch.net.Accounts accounts) {
        return () -> {
            if (fo != null) fo.stop();
            api.stop();
            crowdwatch.feed.Feeds.stopAll(feeds);
            watchdog.stop();
            if (notifier != null) notifier.stop();
            saver.stop(30);
            m.awaitListeners(2000);
            if (db == null) {
                accounts.finishAudit();
                System.out.println("Stopped (memory only, nothing saved).");
                return;
            }
            try {
                db.save(m);
                System.out.println("Saved and stopped.");
            } catch (Exception e) {
                System.out.println("FINAL SAVE FAILED: " + Database.explain(e));
            }
            accounts.finishAudit();
        };
    }

    /** Seconds between automatic saves (property crowdwatch.autosave, at least 10; default 60). */
    public static final int AUTOSAVE_SECONDS = crowdwatch.db.Autosave.SECONDS;

    /**
     * Head office sites: {@code --site add <name> <address> [control-key]}, {@code --site remove <name>},
     * {@code --site list}. Kept in crowdwatch-data/sites.txt (readable by its owner only); the web
     * console's Sites view shows every site's situation.
     */
    private static void site(String[] args) throws java.io.IOException {
        Path f = data("sites.txt");
        java.util.List<String> lines = java.nio.file.Files.exists(f)
                ? new java.util.ArrayList<>(java.nio.file.Files.readAllLines(f))
                : new java.util.ArrayList<>();
        if (args.length >= 2 && args[1].equals("list")) {
            for (String l : lines)
                if (!l.startsWith("#")) System.out.println(l.replaceAll("\\|\\s*[^|]*$", "| (key hidden)"));
            return;
        }
        if (args.length >= 4 && args[1].equals("add")) {
            if (!args[3].matches("https?://\\S+")) {
                System.out.println("The address must start with http:// or https://");
                return;
            }
            lines.removeIf(l -> l.split("\\|")[0].trim().equalsIgnoreCase(args[2]));
            lines.add(args[2] + " | " + args[3] + " | " + (args.length > 4 ? args[4] : ""));
        } else if (args.length >= 3 && args[1].equals("remove")) {
            lines.removeIf(l -> l.split("\\|")[0].trim().equalsIgnoreCase(args[2]));
        } else {
            System.out.println(
                    "Usage: --site add <name> <http(s)://address:port> [control-key] | --site remove <name> | --site list");
            return;
        }
        crowdwatch.util.SafeFile.write(f, String.join("\n", lines) + "\n");
        System.out.println("Saved " + f.toAbsolutePath() + " (" + lines.size() + " site(s))");
    }

    /** Installation-wide accounts file (password hashes only). */
    public static final Path ACCOUNTS_FILE = data("accounts.txt");

    /**
     * Opens the accounts file and connects the audit log to the venue's database (table AUDIT)
     * and to a daily text file in crowdwatch-data/audit/&lt;venue&gt;/.
     *
     * @param db the venue's database, or null (then only the text file is written)
     */
    public static crowdwatch.net.Accounts openAccounts(Database db, String code) throws java.io.IOException {
        crowdwatch.net.Accounts a = new crowdwatch.net.Accounts(ACCOUNTS_FILE);
        Path folder = auditFolder(code);
        byte[] key = db == null ? null : db.audit().key();
        int cleaned = cleanOldAudit(a, db, folder, key);
        long seq = -1;
        String hash = null;
        crowdwatch.ds.LinkedList<crowdwatch.net.Accounts.Entry> missing = new crowdwatch.ds.LinkedList<>();
        if (db != null) {
            try {
                String[] h = db.audit().head();
                if (h != null) {
                    seq = Long.parseLong(h[0]);
                    hash = h[1];
                }
            } catch (java.sql.SQLException e) {
                throw new java.io.IOException("the audit log cannot be read: " + e.getMessage(), e);
            }
        }
        crowdwatch.net.Accounts.Entry newest = crowdwatch.net.AuditChain.newest(folder);
        if (newest != null && newest.seq > seq) {
            if (db != null) missing = crowdwatch.net.AuditChain.after(folder, key, seq, hash, crowdwatch.net.Accounts.AUDIT_WAITING);
            seq = newest.seq;
            hash = newest.hash;
        }
        a.continueChain(key, seq, hash);
        if (db != null) a.addSink(db.audit().sink(), missing);
        a.addSink(crowdwatch.net.Accounts.dailyFile(folder));
        a.auditCheck(() -> checkAudit(db, folder, key, a.chainHead()));
        if (cleaned > 0)
            a.record(
                    Clock.SYSTEM.now(),
                    "system",
                    "-",
                    "audit cleaned",
                    "passwords and personal data taken out of " + cleaned + " entries written by an earlier version",
                    true);
        return a;
    }

    /**
     * Versions before 2.5 wrote every parameter of a request to the audit log, also passwords and the descriptions of
     * lost persons. Their entries are cleaned once, and whoever's password of today could be read there is named.
     *
     * @return how many entries were cleaned
     */
    private static int cleanOldAudit(crowdwatch.net.Accounts a, Database db, Path folder, byte[] key)
            throws java.io.IOException {
        try {
            crowdwatch.ds.LinkedList<String> exposed = new crowdwatch.ds.LinkedList<>();
            int inDatabase = 0;
            if (db != null && db.audit().toClean()) {
                exposed = crowdwatch.net.AuditCleaner.exposed(db.audit().chain(), a);
                inDatabase = db.audit().clean(e -> crowdwatch.net.AuditCleaner.clean(key, e));
            } else if (db == null)
                exposed = crowdwatch.net.AuditCleaner.exposed(crowdwatch.net.AuditChain.readFiles(folder), a);
            int inFiles = crowdwatch.net.AuditCleaner.files(folder, key);
            if (inDatabase + inFiles > 0)
                System.out.println("The audit log of an earlier version held passwords and personal data: "
                        + Math.max(inDatabase, inFiles)
                        + " entries were cleaned. Backups made before now still hold them until they are deleted ("
                        + Database.BACKUP_DAYS + " days).");
            if (!exposed.isEmpty())
                System.out.println("WARNING: officers could read the password of "
                        + String.join(", ", exposed.toArray(new String[0]))
                        + " in the audit log. They must choose a new one now (web console, Venue settings).");
            return Math.max(inDatabase, inFiles);
        } catch (java.sql.SQLException e) {
            throw new java.io.IOException("the audit log cannot be cleaned: " + e.getMessage(), e);
        }
    }

    /** @return the folder of a venue's daily audit files */
    public static Path auditFolder(String code) {
        return data("audit", Database.safeName(code));
    }

    /** Checks a venue's audit log in its database and its daily files. */
    public static crowdwatch.net.AuditChain.Result checkAudit(Database db, Path folder, byte[] key, long head) {
        try {
            return crowdwatch.net.AuditChain.check(
                    key, db == null ? null : db.audit().chain(), crowdwatch.net.AuditChain.readFiles(folder), head);
        } catch (java.sql.SQLException | java.io.IOException e) {
            crowdwatch.net.AuditChain.Result r = new crowdwatch.net.AuditChain.Result();
            r.problems.addLast("the audit log cannot be read: " + e.getMessage());
            return r;
        }
    }

    /** --check-audit &lt;venue&gt;: checks the venue's audit log for changed, missing or added entries. */
    private static void checkAudit(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: java -jar CrowdWatch.jar --check-audit <venue>");
            return;
        }
        VenueProfile p = venue(args[1]).venue();
        Database db = hasDatabase(p.code) ? openDatabase(p.code) : null;
        crowdwatch.net.AuditChain.Result r;
        try {
            r = checkAudit(db, auditFolder(p.code), db == null ? null : db.audit().key(), -1);
        } finally {
            if (db != null) Database.shutdown();
        }
        System.out.println(r);
        if (!r.intact()) System.exit(2);
    }

    /**
     * The TLS context for --https: the key store named by -Dcrowdwatch.keystore (default
     * crowdwatch-data/tls/server.p12). Its password comes from CROWDWATCH_KEYSTORE_PASSWORD; if
     * neither the key store nor the variable exists, a self-signed certificate for this computer
     * is made and its random password kept in crowdwatch-data/tls/keystore-password.txt (readable
     * only by the owner where the file system allows).
     *
     * @param m is told how long the certificate is valid, and warns the control room in time
     */
    public static javax.net.ssl.SSLContext tls(CrowdMonitor m) throws java.io.IOException {
        java.io.File ks = new java.io.File(System.getProperty("crowdwatch.keystore", DATA_DIR + "/tls/server.p12"));
        Path pwFile = data("tls", "keystore-password.txt");
        char[] pw = crowdwatch.net.Tls.passwordFromEnvironment();
        if (pw == null && java.nio.file.Files.exists(pwFile))
            pw = java.nio.file.Files.readString(pwFile).trim().toCharArray();
        if (pw == null && ks.exists())
            throw new java.io.IOException("set " + crowdwatch.net.Tls.PASSWORD_VARIABLE + " to the password of " + ks);
        if (!ks.exists()) {
            if (pw == null) {
                pw = java.util.UUID.randomUUID().toString().toCharArray();
                crowdwatch.util.SafeFile.write(pwFile, new String(pw));
            }
            String host = "localhost", ip = "127.0.0.1";
            try {
                java.net.InetAddress me = java.net.InetAddress.getLocalHost();
                host = me.getHostName();
                ip = me.getHostAddress();
            } catch (java.io.IOException ignored) {
            }
            // phones open the server by its address in the network, which is not always the one the computer names first
            java.util.List<String> names = new java.util.ArrayList<>(java.util.List.of("localhost", "127.0.0.1", host));
            for (String a : OwnAddress.all()) names.add(a);
            if (!names.contains(ip)) names.add(ip);
            crowdwatch.net.Tls.selfSigned(ks, pw, names.toArray(new String[0]));
            System.out.println("Made a self-signed certificate in " + ks
                    + " - browsers will warn until it is trusted; use the venue's own certificate for real use.");
        }
        javax.net.ssl.SSLContext context = crowdwatch.net.Tls.context(ks, pw);
        m.certificateUntil(crowdwatch.net.Tls.validUntil(ks, pw));
        return context;
    }

    /**
     * Command line user management:
     * {@code --user <name> <OPERATOR|OFFICER|ADMIN>} adds the user or changes the role and
     * password (asked twice on the console, or taken from CROWDWATCH_PASSWORD for scripts);
     * {@code --user <name> off} / {@code on} switches a user off or on; {@code --user <name> reset-two-step}
     * clears a lost authenticator app (the user sets up a new one at the next sign-in); {@code --user list} lists them.
     */
    private static void user(String[] args) throws Exception {
        crowdwatch.net.Accounts a;
        try {
            a = new crowdwatch.net.Accounts(ACCOUNTS_FILE);
        } catch (java.io.IOException e) {
            System.out.println("ERROR: " + e.getMessage());
            System.exit(1);
            return;
        }
        if (args.length == 2 && args[1].equals("list")) {
            for (crowdwatch.net.Accounts.User u : a.users())
                System.out.println(u.name + "  " + u.role + (u.active ? "" : "  (off)")
                        + (u.twoStep() ? "  two-step" : a.twoStepRequired(u.name) ? "  two-step not set up" : ""));
            return;
        }
        if (args.length < 3) {
            System.out.println(
                    "Usage: java -jar CrowdWatch.jar --user <name> <OPERATOR|OFFICER|ADMIN|off|on|reset-two-step>   or   --user list");
            return;
        }
        String done;
        if (args[2].equalsIgnoreCase("off") || args[2].equalsIgnoreCase("on"))
            done = a.setActive(args[1], args[2].equalsIgnoreCase("on"));
        else if (args[2].equalsIgnoreCase("reset-two-step")) done = a.stopTwoStep(args[1]);
        else {
            crowdwatch.net.Accounts.Role role = crowdwatch.net.Accounts.Role.valueOf(args[2].toUpperCase(Locale.ROOT));
            if (args.length > 3 && args[3].equalsIgnoreCase("directory")) {
                done = a.setDirectoryUser(args[1], role);
                System.out.println(
                        done == null
                                ? "Saved: " + args[1] + " signs in with the company directory ("
                                        + (crowdwatch.net.Directory.url() == null
                                                ? "set CROWDWATCH_LDAP_URL"
                                                : crowdwatch.net.Directory.url())
                                        + ")"
                                : "Not saved: " + done);
                return;
            }
            String pw = System.getenv("CROWDWATCH_PASSWORD");
            if (pw == null) {
                java.io.Console c = System.console();
                if (c == null) {
                    System.out.println("No console: set CROWDWATCH_PASSWORD to give the password.");
                    System.exit(1);
                    return;
                }
                char[] p1 = c.readPassword("Password for %s: ", args[1]), p2 = p1 == null ? null : c.readPassword("Again: ");
                // since Java 22 there is a console object even with no terminal; nothing to read is then no console
                if (p1 == null) {
                    System.out.println("No console: set CROWDWATCH_PASSWORD to give the password.");
                    System.exit(1);
                    return;
                }
                if (!java.util.Arrays.equals(p1, p2)) {
                    System.out.println("The passwords differ - nothing changed.");
                    System.exit(1);
                    return;
                }
                pw = new String(p1);
            }
            done = a.setUser(args[1], role, pw);
        }
        System.out.println(done == null ? "Saved in " + ACCOUNTS_FILE.toAbsolutePath() : "Not saved: " + done);
        if (done != null) System.exit(1);
    }

    // the venue a command names, or a message and exit code 1
    private static VenueChoice venue(String arg) {
        try {
            return VenueChoice.of(arg);
        } catch (IllegalArgumentException e) {
            System.out.println("ERROR: " + e.getMessage());
            System.exit(1);
            throw e;
        }
    }
}
