package crowdwatch.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.TextFile;
import java.util.Locale;

/**
 * A venue described in a plain text file (.venue): its areas, walking links, incident
 * categories, units and crowd thresholds.
 * <p>
 * This is what makes CrowdWatch venue-independent: the same code runs an airport, a stadium
 * or the Holy Mosques just by loading a different profile. The parser only checks the format;
 * {@link CrowdMonitor#loadVenue} builds the objects. The original text is kept so it can be
 * saved with the database.
 */
public class VenueProfile {
    // sample venues packaged inside the jar under crowdwatch/venues/
    public static final String[] BUILT_IN = {"airport", "stadium", "umrah"};

    // the original file text
    public final String text;
    public String name = "Unnamed venue";
    // short code, also used as the database folder name
    public String code = "venue";
    // percentages where MODERATE, HIGH and CRITICAL start
    public int[] thresholds = {50, 75, 90};
    // people per square metre for MODERATE, HIGH and CRITICAL in areas with a known size (density: line);
    // about 4 per m2 is where crowds become dangerous, 5 and more risks crushing
    public double[] density = {2.0, 4.0, 5.0};
    // floor areas in square metres: { id, m2 } (size: lines)
    public final LinkedList<String[]> sizes = new LinkedList<>();
    // live camera views: { id, url } (camera: lines); opened from the console's area window
    public final LinkedList<String[]> cameras = new LinkedList<>();
    // areas in the open air (outdoor: line); without it COURTYARD, PLAZA and ENTRANCE areas count as outdoor
    public final LinkedList<String> outdoor = new LinkedList<>();
    // web address that receives urgent alerts nobody dealt with (notify: URL [minutes]), and after how many minutes
    public String notifyUrl;
    public int notifyMinutes = 3;

    /** @return the camera page of an area, or null */
    public String cameraOf(String areaId) {
        for (String[] c : cameras) if (c[0].equalsIgnoreCase(areaId)) return c[1];
        return null;
    }
    // raw fields of each line, by keyword
    public final LinkedList<String[]> areas = new LinkedList<>();
    public final LinkedList<String[]> links = new LinkedList<>();
    public final LinkedList<String[]> categories = new LinkedList<>();
    public final LinkedList<String[]> units = new LinkedList<>();
    public final LinkedList<String[]> occupancy = new LinkedList<>();
    // automatic dispatch: category to report when an area gets crowded, or null for none
    public String autoCategory;
    // level that triggers it (HIGH or CRITICAL)
    public String autoLevel = "HIGH";
    // also trigger on a TREND warning (crowd expected to become CRITICAL soon)
    public boolean autoOnTrend;
    // exit or assembly areas used by the evacuation plan
    public final LinkedList<String> exits = new LinkedList<>();
    // minutes between required security-officer check-ins
    public int supervisionMinutes = 15;
    // minutes a unit has to acknowledge a task before a reminder (and, after a second wait, reassignment)
    public int ackMinutes = 2;
    // minutes after which a resolved incident is moved to the archive (default 24 hours)
    public int archiveMinutes = 24 * 60;
    // days after which the details and contact of archived incidents are erased (retention: line; 0 = keep)
    public int retentionDays = 30;
    // URL of a radio or messaging gateway that receives every unit message, or null
    public String gateway;

    // ---- further automation (all optional; the defaults below apply when a line is missing)
    // minutes without a sensor count before an area's data is called stale
    public int staleMinutes = 5;
    // a sensor count that changes by more than this percentage of capacity within a minute is suspect
    public int jumpPercent = 40;
    // minutes after acknowledging before a unit that has not arrived is reminded (twice: backup sent)
    public int onSceneMinutes = 10;
    // minutes an area must stay below HIGH before its automatic crowd incident is closed
    public int autoCloseMinutes = 10;
    // minutes an incident may wait for a qualified unit before a stand-in is sent
    public int maxWaitMinutes = 10;
    // forecast horizon: send a free unit to an area expected to reach CRITICAL within this many minutes (0 = off)
    public int prepositionMinutes = 15;
    // tell units next to a HIGH area to hold people back
    public boolean holdFlow = true;
    // keep at least one free unit in every sector by moving one from a sector that has two or more
    public boolean coverSectors = true;
    // count check: alert when the areas' total and the gate counts differ by more than this percentage (0 = off)
    public int reconcilePercent = 5;
    // reinforcement: units wanted at a crowded area at HIGH and at CRITICAL (0 0 = off), the skills
    // preferred for it, and minutes the area must stay below HIGH before they return to their posts
    public int reinforceHigh = 2, reinforceCritical = 4;
    public final LinkedList<String> reinforceSkills = new LinkedList<>();
    public int reinforceHold = 10;
    // at HIGH, only units within this many minutes' walk are sent as reinforcement (0 = any distance); CRITICAL has no
    // limit
    public int reinforceMax = 10;
    // minutes an area must stay CRITICAL and rising before an evacuation is proposed
    public int proposeMinutes = 10;
    // draft public sign / PA messages for an officer to approve
    public boolean signs = true;
    // lost persons: where found persons are brought, first search radius and how fast it widens (minutes)
    public String meetingPoint;
    public int lostRadius = 5;
    public int lostWiden = 5;
    // scheduled peaks: {HH:MM, duration minutes, zone, name}
    public final LinkedList<String[]> events = new LinkedList<>();
    // minutes before an event that its preparation starts, and how many points its thresholds are lowered
    public int eventLead = 30;
    public int eventOffset = 10;
    // shift change times (HH:MM), each producing a handover report
    public final LinkedList<String> shiftChanges = new LinkedList<>();

    // ---- layout (all optional)
    // drawing of the venue (PNG or JPG): a file next to the venue file, an absolute path, or a built-in resource name
    public String mapFile;
    // size of the drawing in map units (usually its pixels); positions use the same units
    public int mapWidth, mapHeight;
    // metres per map unit: lets link times be worked out from the drawing ("link: A B auto")
    public double scale;
    // where each area is on the drawing: {AREA, x, y, w, h}
    public final LinkedList<String[]> positions = new LinkedList<>();
    // outlines of areas that are not rectangles: { id, "x1 y1 x2 y2 ..." } (shape: lines); the area's
    // position is then the outline's bounding box
    public final LinkedList<String[]> shapes = new LinkedList<>();

    /** @return the outline points of an area ("x1 y1 x2 y2 ..."), or null if it is a rectangle */
    public String shapeOf(String areaId) {
        for (String[] s : shapes) if (s[0].equalsIgnoreCase(areaId)) return s[1];
        return null;
    }
    // how many people a minute each exit lets out: {AREA, people per minute}
    public final LinkedList<String[]> exitFlows = new LinkedList<>();
    // fire zones (compartments): {name, AREA, AREA, ...}
    public final LinkedList<String[]> fireZones = new LinkedList<>();
    // sensor connections (feed: lines), e.g. "folder counts 10", "poll https://... 15", "tcp 5020 10.0.0.7"
    public final LinkedList<String> feeds = new LinkedList<>();
    // walking speed used for "auto" link times, metres per minute (a crowd moves at about 1 m/s)
    public static final double WALK_METRES_PER_MINUTE = 60;

    // created only through parse(), builtIn() or fromFile()
    private VenueProfile(String text) {
        this.text = text;
    }

    // why the venue file cannot be used, or null
    private String problem;

    /**
     * A venue whose file cannot be used. Only its code is known, which is enough to go on with the layout in its database.
     *
     * @param why what is wrong with the file
     */
    public static VenueProfile unusable(String code, String why) {
        VenueProfile p = new VenueProfile("");
        p.code = p.name = code;
        p.problem = why;
        return p;
    }

    /** @return why the venue file cannot be used, or null if this is a venue */
    public String problem() {
        return problem;
    }

    /**
     * Refuses a venue the program could load, but not as it was meant ({@link VenueCheck}). One that was saved before is
     * only parsed: it has been in use as it is.
     *
     * @return this
     * @throws IllegalArgumentException with the line number
     */
    public VenueProfile checked() {
        VenueCheck.check(this);
        return this;
    }

    /**
     * Parses the text of a venue file.
     * <p>
     * Each non-empty line that does not start with # has the form {@code keyword: value}.
     * Keywords: venue, code, thresholds, area, link, category, unit, occupancy, and the optional
     * automation keywords auto (e.g. {@code auto: CROWD HIGH trend}), exit, supervision, ack and gateway,
     * and archive (e.g. {@code archive: 24h} or {@code archive: 30m}; a plain number means hours).
     * Area, category and unit fields are separated by |, link and occupancy fields by spaces.
     *
     * @param text file contents
     * @return the parsed profile
     * @throws IllegalArgumentException with the line number, if a line is malformed or there are no areas
     */
    public static VenueProfile parse(String text) {
        text = TextFile.withoutMark(text);
        VenueProfile p = new VenueProfile(text);
        String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int colon = line.indexOf(':');
            if (colon < 0) throw bad(i, "expected 'keyword: value'");
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            keyword(p, key, line.substring(colon + 1).trim(), i);
        }
        if (p.areas.isEmpty()) throw new IllegalArgumentException("A venue needs at least one area");
        return p;
    }

    /** Applies one {@code keyword: value} line (line number i, counted from 0) to the profile. */
    private static void keyword(VenueProfile p, String key, String value, int i) {
        switch (key) {
            case "venue" -> p.name = value;
            case "code" -> p.code = value.toLowerCase(Locale.ROOT);
            case "thresholds" -> thresholds(p, value, i);
            case "area" -> p.areas.addLast(need(fields(value, "\\|"), 5, i));
            case "link" -> p.links.addLast(need(fields(value, "\\s+"), 3, i));
            case "category" -> p.categories.addLast(need(fields(value, "\\|"), 3, i));
            case "unit" -> p.units.addLast(need(fields(value, "\\|"), 3, i));
            case "occupancy" -> p.occupancy.addLast(need(fields(value, "\\s+"), 2, i));
            case "auto" -> auto(p, value, i);
            case "exit" -> exits(p, value, i);
            case "supervision" -> p.supervisionMinutes = minutes(value, i);
            case "ack" -> p.ackMinutes = minutes(value, i);
            case "archive" -> archive(p, value, i);
            case "feed" -> feed(p, value, i);
            case "density" -> density(p, value, i);
            case "outdoor" -> outdoor(p, value, i);
            case "notify" -> notifyGateway(p, value, i);
            case "camera" -> camera(p, value, i);
            case "size" -> areaSize(p, value, i);
            case "retention" ->
                p.retentionDays = minutes(value.trim().toLowerCase(Locale.ROOT).replaceAll("d$", ""), i);
            case "gateway" -> p.gateway = value;
            case "stale" -> p.staleMinutes = minutes(value, i);
            case "jump" -> p.jumpPercent = minutes(value, i);
            case "onscene" -> p.onSceneMinutes = minutes(value, i);
            case "autoclose" -> p.autoCloseMinutes = minutes(value, i);
            case "maxwait" -> p.maxWaitMinutes = minutes(value, i);
            case "preposition" -> p.prepositionMinutes = minutesOrOff(value, i);
            case "holdflow" -> p.holdFlow = onOff(value, i);
            case "cover" -> p.coverSectors = onOff(value, i);
            case "propose" -> p.proposeMinutes = minutes(value, i);
            case "reinforce" -> reinforce(p, value, i);
            case "reinforceskills" -> reinforceSkills(p, value, i);
            case "reinforcehold" -> p.reinforceHold = minutes(value, i);
            case "reconcile" -> p.reconcilePercent = minutesOrOff(value, i);
            case "reinforcemax" -> p.reinforceMax = minutesOrOff(value, i);
            case "signs" -> p.signs = onOff(value, i);
            case "meeting" -> p.meetingPoint = value.trim().toUpperCase(Locale.ROOT);
            case "lost" -> lost(p, value, i);
            case "event" -> event(p, value, i);
            case "eventlead" -> p.eventLead = minutes(value, i);
            case "eventoffset" -> p.eventOffset = minutes(value, i);
            case "map" -> mapImage(p, value, i);
            case "scale" -> scale(p, value, i);
            case "pos" -> position(p, value, i);
            case "shape" -> shape(p, value, i);
            case "exitflow" -> exitFlow(p, value, i);
            case "zone" -> zone(p, value, i);
            case "shift" -> shifts(p, value, i);
            default -> throw bad(i, "unknown keyword '" + key + "'");
        }
    }

    /** Reads an {@code auto:} line. */
    private static void auto(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        p.autoCategory = f[0].toUpperCase(Locale.ROOT);
        p.autoLevel = f[1].toUpperCase(Locale.ROOT);
        if (!p.autoLevel.equals("HIGH") && !p.autoLevel.equals("CRITICAL"))
            throw bad(i, "auto level must be HIGH or CRITICAL");
        p.autoOnTrend = f.length > 2 && f[2].equalsIgnoreCase("trend");
    }

    /** Reads an {@code exit:} line. */
    private static void exits(VenueProfile p, String value, int i) {
        for (String e : fields(value, "\\s+")) if (!e.isEmpty()) p.exits.addLast(e.toUpperCase(Locale.ROOT));
    }

    /** Reads a {@code archive:} line. */
    private static void archive(VenueProfile p, String value, int i) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        int f = v.endsWith("m") ? 1 : 60;
        p.archiveMinutes = minutes(v.replaceAll("[hm]$", ""), i) * f;
    }

    /** Reads a {@code feed:} line. */
    private static void feed(VenueProfile p, String value, int i) {
        String[] f = value.trim().split("\\s+");
        if (f.length < 2
                || !(f[0].equalsIgnoreCase("folder") || f[0].equalsIgnoreCase("poll") || f[0].equalsIgnoreCase("tcp")))
            throw bad(
                    i,
                    "feed must be 'folder <path> [s]', 'poll <url> [s] [token-variable]' or 'tcp <port> [addresses]'");
        p.feeds.addLast(value.trim());
    }

    /** Reads an {@code outdoor:} line. */
    private static void outdoor(VenueProfile p, String value, int i) {
        for (String o : fields(value, "\\s+")) if (!o.isEmpty()) p.outdoor.addLast(o.toUpperCase(Locale.ROOT));
    }

    /** Reads a {@code notify:} line. */
    private static void notifyGateway(VenueProfile p, String value, int i) {
        String[] f = fields(value, "\\s+");
        if (f.length == 0 || !f[0].matches("(?i)https?://\\S+"))
            throw bad(i, "notify needs the http:// or https:// address of an SMS, WhatsApp or e-mail gateway");
        p.notifyUrl = f[0];
        if (f.length > 1) p.notifyMinutes = Math.max(1, minutes(f[1], i));
    }

    /** Reads a {@code camera:} line. */
    private static void camera(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        if (!f[1].matches("(?i)https?://\\S+"))
            throw bad(i, "camera needs an http:// or https:// address of the camera's web view");
        p.cameras.addLast(new String[] {f[0].toUpperCase(Locale.ROOT), f[1]});
    }

    /** Reads a {@code size:} line. */
    private static void areaSize(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        if (number(f[1], i) <= 0) throw bad(i, "size must be a positive number of square metres");
        p.sizes.addLast(new String[] {f[0].toUpperCase(Locale.ROOT), f[1]});
    }

    /** Reads a {@code reinforceskills:} line. */
    private static void reinforceSkills(VenueProfile p, String value, int i) {
        p.reinforceSkills.clear();
        for (String s : fields(value, "[\\s,]+")) if (!s.isEmpty()) p.reinforceSkills.addLast(s);
    }

    /** Reads a {@code lost:} line. */
    private static void lost(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        p.lostRadius = minutes(f[0], i);
        p.lostWiden = minutes(f[1], i);
    }

    /** Reads an {@code event:} line. */
    private static void event(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\|"), 4, i);
        if (!f[0].matches("\\d{1,2}:\\d{2}")) throw bad(i, "event time must be HH:MM");
        minutes(f[1], i);
        p.events.addLast(new String[] {time(f[0], i), f[1], f[2], f[3]});
    }

    /** Reads a {@code map:} line. */
    private static void mapImage(VenueProfile p, String value, int i) {
        String[] f = need(mapFields(value), 3, i);
        p.mapFile = f[0];
        p.mapWidth = minutes(f[1], i);
        p.mapHeight = minutes(f[2], i);
    }

    // name, width and height of the drawing; its name, and the folders it is in, may contain spaces ("C:/Users/First Last")
    private static String[] mapFields(String value) {
        java.util.regex.Matcher f =
                java.util.regex.Pattern.compile("(.+?)\\s+(\\d+)\\s+(\\d+)").matcher(value.trim());
        return f.matches() ? new String[] {f.group(1), f.group(2), f.group(3)} : fields(value, "\\s+");
    }

    /** Reads a {@code scale:} line. */
    private static void scale(VenueProfile p, String value, int i) {
        String message = "scale must be a positive number of metres per map unit";
        p.scale = decimal(value.trim(), i, message);
        if (p.scale <= 0) throw bad(i, message);
    }

    /** Reads a {@code pos:} line. */
    private static void position(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 5, i);
        for (int k = 1; k <= 4; k++) number(f[k], i);
        if (p.shapeOf(f[0]) == null)
            p.positions.addLast(
                    new String[] {f[0].toUpperCase(Locale.ROOT), f[1], f[2], f[3], f[4]}); // a shape: line wins
    }

    /** Reads an {@code exitflow:} line. */
    private static void exitFlow(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        p.exitFlows.addLast(new String[] {f[0].toUpperCase(Locale.ROOT), String.valueOf(minutes(f[1], i))});
    }

    /** Reads a {@code zone:} line. */
    private static void zone(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\|"), 2, i);
        String[] areas = fields(f[1], "\\s+");
        String[] z = new String[areas.length + 1];
        z[0] = f[0];
        for (int k = 0; k < areas.length; k++) z[k + 1] = areas[k].toUpperCase(Locale.ROOT);
        p.fireZones.addLast(z);
    }

    /** Reads a {@code shift:} line. */
    private static void shifts(VenueProfile p, String value, int i) {
        for (String t : fields(value, "\\s+")) {
            if (!t.matches("\\d{1,2}:\\d{2}")) throw bad(i, "shift times must be HH:MM");
            p.shiftChanges.addLast(time(t, i));
        }
    }

    /**
     * Loads one of the sample venues packaged in the jar.
     *
     * @param code "airport", "stadium" or "umrah"
     * @return the parsed profile
     * @throws IllegalArgumentException if there is no such built-in venue
     */
    public static VenueProfile builtIn(String code) {
        try (InputStream in = VenueProfile.class.getResourceAsStream("/crowdwatch/venues/" + code + ".venue")) {
            if (in == null) throw new IllegalArgumentException("No built-in venue '" + code + "'");
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Loads a venue from a file on disk.
     *
     * @param file path to a .venue file (UTF-8)
     * @return the parsed profile
     * @throws IOException if the file cannot be read
     * @throws IllegalArgumentException with the line number, if there is a mistake in it
     */
    public static VenueProfile fromFile(Path file) throws IOException {
        String text = TextFile.read(file);
        // a map drawing named relative to the venue file is stored with its full path, so it is still
        // found when the venue is later loaded from the database
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\\r?\\n", -1)) {
            String t = line.trim();
            if (t.toLowerCase(Locale.ROOT).startsWith("map:")) {
                String[] f = mapFields(t.substring(4));
                Path img = file.toAbsolutePath().getParent().resolve(f[0]);
                if (f.length >= 3 && !Path.of(f[0]).isAbsolute() && Files.exists(img))
                    line = "map: " + img.toAbsolutePath() + " " + f[1] + " " + f[2];
            }
            sb.append(line).append('\n');
        }
        return parse(sb.toString()).checked();
    }

    /**
     * @return the bytes of the map drawing (a file, or a resource packaged with the built-in venues),
     *         or null if there is none or it cannot be read
     */
    public byte[] mapBytes() {
        if (mapFile == null) return null;
        try {
            Path f = Path.of(mapFile);
            if (Files.isRegularFile(f)) return Files.readAllBytes(f);
        } catch (Exception ignored) {
        }
        try (InputStream in = VenueProfile.class.getResourceAsStream("/crowdwatch/venues/" + mapFile)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    /** @return the content type of the map drawing, from its file name */
    public String mapType() {
        String f = mapFile == null ? "" : mapFile.toLowerCase(Locale.ROOT);
        return f.endsWith(".png") ? "image/png" : f.endsWith(".svg") ? "image/svg+xml" : "image/jpeg";
    }

    // a coordinate without a needless ".0"
    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    /** thresholds: three whole percentages that rise, e.g. 60 80 95 (MODERATE, HIGH, CRITICAL). */
    private static void thresholds(VenueProfile p, String value, int i) {
        String[] t = value.split("\\s+");
        if (t.length != 3) throw bad(i, "thresholds need 3 numbers");
        for (int k = 0; k < 3; k++) p.thresholds[k] = whole(t[k], i, "expected a whole number, got '" + t[k] + "'");
        // levelFor checks CRITICAL first, so thresholds out of order would make a quiet area CRITICAL
        if (p.thresholds[0] <= 0 || p.thresholds[0] >= p.thresholds[1] || p.thresholds[1] >= p.thresholds[2])
            throw bad(i, "thresholds must rise: MODERATE < HIGH < CRITICAL, e.g. 60 80 95");
    }

    /** density: three rising numbers of people per square metre (MODERATE, HIGH, CRITICAL). */
    private static void density(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 3, i);
        for (int k = 0; k < 3; k++) p.density[k] = decimal(f[k], i, "density needs three numbers (people per m2)");
        if (!(p.density[0] > 0 && p.density[0] < p.density[1] && p.density[1] < p.density[2]))
            throw bad(i, "density must rise: MODERATE < HIGH < CRITICAL");
    }

    /** reinforce: units sent to an area at HIGH and at CRITICAL, 0-50, the CRITICAL one not smaller. */
    private static void reinforce(VenueProfile p, String value, int i) {
        String[] f = need(fields(value, "\\s+"), 2, i);
        String message = "reinforce needs two numbers (units at HIGH and at CRITICAL)";
        p.reinforceHigh = whole(f[0], i, message);
        p.reinforceCritical = whole(f[1], i, message);
        if (p.reinforceHigh < 0 || p.reinforceCritical < p.reinforceHigh || p.reinforceCritical > 50)
            throw bad(i, "reinforce numbers must be 0-50, the CRITICAL one not smaller");
    }

    /** shape: an area's outline, AREA x1 y1 x2 y2 x3 y3 ...; its bounding box replaces any pos: line. */
    private static void shape(VenueProfile p, String value, int i) {
        String[] f = fields(value, "\\s+");
        if (f.length < 7 || f.length % 2 == 0)
            throw bad(i, "shape needs an area and at least 3 points: AREA x1 y1 x2 y2 x3 y3 ...");
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        StringBuilder pts = new StringBuilder();
        for (int k = 1; k < f.length; k += 2) {
            double x = number(f[k], i), y = number(f[k + 1], i);
            x0 = Math.min(x0, x);
            y0 = Math.min(y0, y);
            x1 = Math.max(x1, x);
            y1 = Math.max(y1, y);
            pts.append(k > 1 ? " " : "").append(f[k]).append(' ').append(f[k + 1]);
        }
        String id = f[0].toUpperCase(Locale.ROOT);
        for (String[] old : p.positions)
            if (old[0].equals(id)) {
                p.positions.remove(old);
                break;
            }
        p.positions.addLast(new String[] {id, fmt(x0), fmt(y0), fmt(x1 - x0), fmt(y1 - y0)});
        p.shapes.addLast(new String[] {id, pts.toString()});
    }

    /** @return a number of minutes (or percent), or 0 for "off" */
    private static int minutesOrOff(String value, int line) {
        return value.trim().equalsIgnoreCase("off") ? 0 : minutes(value, line);
    }

    /** @return a whole number, or the error for this line with the given message */
    static int whole(String s, int line, String message) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw bad(line, message);
        }
    }

    /** @return a decimal number, or the error for this line with the given message */
    private static double decimal(String s, int line, String message) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw bad(line, message);
        }
    }

    /** @return the error for a malformed line, numbered from 1 as an editor shows it */
    static IllegalArgumentException bad(int line, String message) {
        return new IllegalArgumentException("Line " + (line + 1) + ": " + message);
    }

    /** Checks a time of day (HH:MM), naming the line if it is not one, such as 12:99. */
    private static String time(String t, int line) {
        try {
            return time(t);
        } catch (IllegalArgumentException e) {
            throw bad(line, e.getMessage());
        }
    }

    private static double number(String s, int line) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw bad(line, "expected a number, got '" + s + "'");
        }
    }

    /** Splits a value by a separator (regular expression) and trims each field. */
    static String[] fields(String value, String sep) {
        String[] f = value.split(sep);
        for (int i = 0; i < f.length; i++) f[i] = f[i].trim();
        return f;
    }

    /**
     * Parses a whole number above 0.
     *
     * @throws IllegalArgumentException naming the line number if it is not a positive number
     */
    private static int minutes(String value, int line) {
        try {
            int v = Integer.parseInt(value.trim());
            if (v > 0) return v;
        } catch (NumberFormatException ignored) {
        }
        throw bad(line, "expected a whole number above 0, got '" + value.trim() + "'");
    }

    /** @return true for on/yes/true, false for off/no/false; anything else is an error naming the line */
    private static boolean onOff(String value, int line) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.equals("on") || v.equals("yes") || v.equals("true")) return true;
        if (v.equals("off") || v.equals("no") || v.equals("false")) return false;
        throw bad(line, "expected on or off");
    }

    /** @return a time as HH:MM with a leading zero (7:30 -&gt; 07:30) */
    static String time(String t) {
        String[] p = t.trim().split(":");
        int h = Integer.parseInt(p[0]), m = Integer.parseInt(p[1]);
        if (h > 23 || m > 59) throw new IllegalArgumentException("Not a time of day: " + t);
        return String.format("%02d:%02d", h, m);
    }

    /**
     * Checks that a line has at least {@code min} fields.
     *
     * @throws IllegalArgumentException naming the line number if it has fewer
     */
    private static String[] need(String[] f, int min, int line) {
        if (f.length < min) throw bad(line, "expected at least " + min + " fields");
        return f;
    }
}
