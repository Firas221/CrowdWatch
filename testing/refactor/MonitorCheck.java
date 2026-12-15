import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Behaviour check for refactoring CrowdMonitor: the monitor before and after (two jars, each in its
 * own class loader) gets the same venues and the same random crowds, then every evacuation plan,
 * route and handover summary is compared, text for text.
 *
 * <pre>java MonitorCheck OLD.jar NEW.jar seed rounds file.venue...</pre>
 */
public class MonitorCheck {
    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[2]);
        int rounds = Integer.parseInt(args[3]);
        Side old = new Side(args[0]), now = new Side(args[1]);
        int compared = 0, differences = 0;
        for (int v = 4; v < args.length; v++) {
            String text = Files.readString(Path.of(args[v]));
            for (int round = 0; round < rounds; round++) {
                Random rnd = new Random(seed * 1000 + v * 100 + round);
                List<String> a = old.scenario(text, new Random(rnd.nextLong()));
                rnd = new Random(seed * 1000 + v * 100 + round);
                List<String> b = now.scenario(text, new Random(rnd.nextLong()));
                long mutants = rnd.nextLong();
                a.addAll(old.broken(text, new Random(mutants)));
                b.addAll(now.broken(text, new Random(mutants)));
                if (System.getenv("DUMP") != null) a.forEach(System.out::println); // what is compared
                for (int k = 0; k < Math.max(a.size(), b.size()); k++) {
                    compared++;
                    String x = k < a.size() ? a.get(k) : "(missing)", y = k < b.size() ? b.get(k) : "(missing)";
                    if (x.equals(y)) continue;
                    if (++differences <= 5)
                        System.out.println("DIFFERENT in " + new File(args[v]).getName() + " round " + round
                                + "\n   old: " + x + "\n   new: " + y);
                }
            }
        }
        System.out.println("seed " + seed + ": " + compared + " answers compared, " + differences + " differences");
        System.exit(differences == 0 ? 0 : 1);
    }

    /** One version of CrowdWatch, driven by reflection. */
    static final class Side {
        final ClassLoader cl;
        final Class<?> monitor, profile, source, clock;

        Side(String jar) throws Exception {
            cl = new URLClassLoader(new URL[] {new File(jar).toURI().toURL()}, null);
            monitor = cl.loadClass("crowdwatch.core.CrowdMonitor");
            profile = cl.loadClass("crowdwatch.core.VenueProfile");
            source = cl.loadClass("crowdwatch.model.Enums$Source");
            clock = cl.loadClass("crowdwatch.core.Clock");
        }

        Object call(Object target, String name, Object... a) throws Exception {
            for (Method m : (target instanceof Class<?> c ? c : target.getClass()).getMethods())
                if (m.getName().equals(name) && m.getParameterCount() == a.length) {
                    try {
                        return m.invoke(target instanceof Class<?> ? null : target, a);
                    } catch (IllegalArgumentException wrongOverload) {
                        // try the next method of that name
                    }
                }
            throw new NoSuchMethodException(name);
        }

        /**
         * Two hours of random events (counts, reports, acknowledgements, arrivals, SOS calls, closures), with the
         * automation running after each: reminders, backup, automatic closing and long waits all come up.
         */
        void simulate(Object m, List<String> ids, java.time.LocalDateTime[] time, Random rnd, List<String> out)
                throws Exception {
            List<String> units = new ArrayList<>(), categories = new ArrayList<>();
            for (Object u : (Iterable<?>) call(call(m, "unitTree"), "inOrder"))
                units.add((String) u.getClass().getField("id").get(u));
            for (Object c : (Iterable<?>) call(call(m, "categoryTree"), "inOrder"))
                categories.add((String) c.getClass().getField("code").get(c));
            if (units.isEmpty() || categories.isEmpty()) return;
            List<String> exits = new ArrayList<>();
            Object venue = call(m, "venue");
            for (Object e : (Iterable<?>) venue.getClass().getField("exits").get(venue)) exits.add((String) e);
            Object sensor = source.getField("SENSOR").get(null);
            int next = (Integer) call(m, "nextIncidentId");
            for (int step = 0; step < 120; step++) {
                time[0] = time[0].plusSeconds(30 + rnd.nextInt(150));
                String area = ids.get(rnd.nextInt(ids.size())), unit = units.get(rnd.nextInt(units.size()));
                int incident = 1000 + rnd.nextInt(Math.max(1, next + 10 - 1000));
                String other = ids.get(rnd.nextInt(ids.size()));
                Object r = switch (rnd.nextInt(14)) {
                    case 0, 1 -> call(m, "updateOccupancy", area, rnd.nextInt(2500), sensor);
                    case 2 -> call(m, "reportIncident", categories.get(rnd.nextInt(categories.size())), area,
                            "check " + step, null, null);
                    case 3, 4 -> call(m, "acknowledge", unit);
                    case 5 -> call(m, "confirmOnScene", incident);
                    case 6 -> call(m, "resolve", incident, "done " + step);
                    case 7 -> rnd.nextInt(4) == 0 ? call(m, "sos", area, unit, "help " + step) : "nothing";
                    // gate counts: people in and out through OUTSIDE, or between two areas
                    case 9 -> {
                        String exit = exits.isEmpty() ? area : exits.get(rnd.nextInt(exits.size()));
                        yield switch (rnd.nextInt(4)) {
                            case 0 -> call(m, "movePeople", "OUTSIDE", exit, 1 + rnd.nextInt(400), sensor);
                            case 1 -> call(m, "movePeople", exit, "OUTSIDE", 1 + rnd.nextInt(400), sensor);
                            default -> call(m, "movePeople", area, other, 1 + rnd.nextInt(400), sensor);
                        };
                    }
                    case 10 -> Arrays.toString((long[]) call(m, "countCheck"))
                            + " " + Arrays.toString((long[]) call(m, "gateCounts"))
                            + (rnd.nextInt(5) == 0 ? " " + describe(call(m, "resetCountCheck", "check")) : "");
                    // stand by and take charge: nothing goes to the channels in between
                    case 11 -> {
                        if (rnd.nextBoolean()) call(m, "standBy", rnd.nextBoolean() ? null : "other server");
                        else call(m, "takeCharge");
                        yield call(m, "standingBy");
                    }
                    case 12 -> call(m, "announce", "Notice " + step, "check");
                    // a lost person found (by a unit, in an area, or the control room), or a person found first
                    case 13 -> {
                        Object[] lost = (Object[]) call(m, "lostCases");
                        if (lost.length == 0 || rnd.nextInt(4) == 0)
                            yield call(m, "foundPerson", area, "child " + step, "", rnd.nextBoolean() ? unit : null);
                        Object c = lost[rnd.nextInt(lost.length)];
                        yield call(m, "found", c.getClass().getField("id").getInt(c), rnd.nextBoolean() ? area : "",
                                rnd.nextBoolean() ? unit : null);
                    }
                    default -> "nothing";
                };
                out.add("step " + step + " " + describe(r));
                out.add("tick " + call(m, "tick"));
                call(m, "awaitListeners", 5000L); // channel deliveries and their failures, in a fixed order
            }
        }

        /** A report over two days of random minute frames and the monitor's incidents and alerts. */
        String report(Object m, List<String> ids, Random rnd) throws Exception {
            Class<?> frame = cl.loadClass("crowdwatch.core.Records$Frame"), list = cl.loadClass("crowdwatch.ds.LinkedList");
            java.lang.reflect.Constructor<?> fc = frame.getDeclaredConstructors()[0];
            fc.setAccessible(true);
            Object frames = list.getConstructor().newInstance(), incidents = list.getConstructor().newInstance();
            java.time.LocalDateTime t0 = java.time.LocalDateTime.of(2026, 5, 1, 0, 0);
            String[] idArr = ids.toArray(new String[0]);
            for (int k = 0; k < 2 * 24 * 60; k += 7) {
                int[] occ = new int[idArr.length];
                for (int a = 0; a < occ.length; a++) occ[a] = rnd.nextInt(3000);
                call(frames, "addLast", fc.newInstance(t0.plusMinutes(k), idArr, occ, new String[idArr.length]));
            }
            Class<?> reports = cl.loadClass("crowdwatch.core.Reports");
            for (Object i : (Iterable<?>) call(call(m, "incidentTree"), "inOrder")) {
                Object[] times = (Object[]) call(reports, "times", i);
                times[3] = t0.plusMinutes(rnd.nextInt(3 * 24 * 60)); // reported: some outside the period
                times[4] = rnd.nextBoolean() ? null : ((java.time.LocalDateTime) times[3]).plusMinutes(rnd.nextInt(20));
                times[5] = rnd.nextBoolean() ? null : ((java.time.LocalDateTime) times[3]).plusMinutes(rnd.nextInt(40));
                call(incidents, "addLast", (Object) times);
            }
            Object r = call(reports, "build", m, t0.toLocalDate(), t0.toLocalDate().plusDays(1), frames, incidents,
                    call(m, "alerts"));
            StringBuilder sb = new StringBuilder();
            for (java.lang.reflect.Field f : r.getClass().getFields()) {
                Object v = f.get(r);
                sb.append(f.getName()).append('=');
                if (v instanceof double[] d) sb.append(Arrays.toString(d));
                else if (v instanceof Iterable<?> it) for (Object x : it) sb.append(Arrays.deepToString((Object[]) x));
                else sb.append(v);
                sb.append(' ');
            }
            // the three ways the report is written out (times of day masked: html and csv carry the time written)
            for (String format : new String[] {"json", "csv", "html"})
                sb.append("\n").append(format).append(' ')
                        .append(((String) call(reports, format, r)).replaceAll("\\d\\d:\\d\\d(:\\d\\d)?", "hh:mm"));
            return sb.toString();
        }

        /** Public fields of an answer, or its text when it has none (an enum, a string). */
        static String describe(Object o) throws Exception {
            if (o == null) return "null";
            java.lang.reflect.Field[] fs = o.getClass().getFields();
            if (o instanceof Enum<?> || fs.length == 0) return String.valueOf(o);
            StringBuilder sb = new StringBuilder("{");
            for (java.lang.reflect.Field f : fs)
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()))
                    sb.append(f.getName()).append('=').append(f.get(o)).append(' ');
            return sb.append('}').toString();
        }

        /**
         * Venue files with one fault each (a line deleted or doubled, an area ID misspelt): what loading them gives,
         * the error message (the first check that fails) or the summary.
         */
        List<String> broken(String text, Random rnd) throws Exception {
            List<String> out = new ArrayList<>();
            String[] lines = text.split("\\n");
            for (int k = 0; k < 40; k++) {
                StringBuilder sb = new StringBuilder();
                int target = rnd.nextInt(lines.length), kind = rnd.nextInt(3);
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i];
                    if (i == target && kind == 0) continue;
                    if (i == target && kind == 1) sb.append(l).append('\n');
                    if (i == target && kind == 2) l = l.replaceFirst("\\b([A-Z]+-?[0-9A-Z]*)\\b(?=[^:]*$)", "$1X");
                    sb.append(l).append('\n');
                }
                Object p;
                try {
                    p = call(profile, "parse", sb.toString());
                } catch (java.lang.reflect.InvocationTargetException e) {
                    out.add("broken " + k + " not parsed: " + e.getCause().getMessage());
                    continue;
                }
                Object m = monitor.getConstructor(clock).newInstance(clock.getField("SYSTEM").get(null));
                try {
                    call(m, "loadVenue", p, true);
                    out.add("broken " + k + " loaded: " + ((String) call(m, "summary")).replaceAll("\\d+ min", "# min"));
                } catch (java.lang.reflect.InvocationTargetException e) {
                    out.add("broken " + k + " refused: " + e.getCause());
                }
            }
            return out;
        }

        /** Loads a venue, puts random crowds in, and records what the monitor answers. */
        List<String> scenario(String venueText, Random rnd) throws Exception {
            Object p = call(profile, "parse", venueText);
            // a clock the check moves forward, so both versions see the same times
            java.time.LocalDateTime[] time = {java.time.LocalDateTime.of(2026, 5, 1, 8, 0)};
            Object fixed = java.lang.reflect.Proxy.newProxyInstance(
                    cl, new Class<?>[] {clock}, (proxy, method, a) -> switch (method.getName()) {
                        case "now" -> time[0];
                        case "hashCode" -> 0;
                        case "equals" -> proxy == a[0];
                        default -> "clock";
                    });
            Object m = monitor.getConstructor(clock).newInstance(fixed);
            call(m, "loadVenue", p, true); // with the sample units and incidents
            List<String> ids = new ArrayList<>();
            for (Object a : (Iterable<?>) call(call(m, "areaTree"), "inOrder"))
                ids.add((String) a.getClass().getField("id").get(a));
            Object sensor = source.getField("SENSOR").get(null);
            List<String> out = new ArrayList<>();
            for (String id : ids) {
                Object area = call(m, "findArea", id);
                int cap = area.getClass().getField("capacity").getInt(area);
                int count = rnd.nextInt(4) == 0 ? 0 : rnd.nextInt(Math.max(1, cap * 12 / 10));
                if (rnd.nextInt(8) == 0) count = cap * 3; // a crowd big enough to be split over exits
                out.add("count " + id + " " + describe(call(m, "updateOccupancy", id, count, sensor)));
            }
            List<String> zones = new ArrayList<>(ids);
            for (Object a : (Iterable<?>) call(call(m, "areaTree"), "inOrder"))
                zones.add((String) a.getClass().getField("sector").get(a));
            zones.add("NOPE");
            for (String z : zones) {
                StringBuilder sb = new StringBuilder("plan " + z + ":");
                for (Object row : (Iterable<?>) call(m, "evacuationRows", z))
                    sb.append(' ').append(Arrays.toString((String[]) row));
                out.add(sb.toString());
            }
            for (int k = 0; k < 20 && ids.size() > 1; k++) {
                String from = ids.get(rnd.nextInt(ids.size())), to = ids.get(rnd.nextInt(ids.size()));
                Object r = call(m, "route", from, to, rnd.nextBoolean());
                out.add("route " + from + " " + to + " " + describe(r));
            }
            for (int k = 0; k < 3; k++) {
                String z = zones.get(rnd.nextInt(zones.size()));
                out.add("evacuate " + z + " " + describe(call(m, "evacuate", z, "check")));
                out.add("clear " + call(m, "evacuationClearMinutes") + " plan " + call(m, "evacuationPlan"));
                for (int r = 0; r < 5; r++) {
                    String from = ids.get(rnd.nextInt(ids.size())), to = ids.get(rnd.nextInt(ids.size()));
                    out.add("route during " + from + " " + to + " " + describe(call(m, "route", from, to, true)));
                }
                out.add("end " + describe(call(m, "endEvacuation", "check")));
            }
            // a radio channel that records what it is given and fails every seventh delivery
            List<String> radio = java.util.Collections.synchronizedList(new ArrayList<>());
            int[] sent = {0};
            Class<?> channel = cl.loadClass("crowdwatch.core.UnitChannel");
            Object recorder = java.lang.reflect.Proxy.newProxyInstance(
                    cl, new Class<?>[] {channel}, (proxy, method, a) -> switch (method.getName()) {
                        case "name" -> "radio";
                        case "hashCode" -> 1;
                        case "equals" -> proxy == a[0];
                        case "toString" -> "radio";
                        default -> {
                            if (++sent[0] % 7 == 0) throw new java.io.IOException("radio down");
                            radio.add(method.getName() + " " + (a.length > 1
                                    ? a[0].getClass().getField("id").get(a[0]) + " " + describe(a[1])
                                    : a[0]));
                            yield null;
                        }
                    });
            call(m, "addChannel", recorder);
            call(m, "awaitListeners", 5000L);
            simulate(m, ids, time, rnd, out);
            call(m, "removeChannel", recorder);
            out.add("radio " + radio);
            // delivery failures are alerted from the event thread, so where they fall in the list (and the
            // numbers after them) varies from run to run: the alerts are compared as a sorted list without numbers
            List<String> alerts = new ArrayList<>();
            for (Object al : (Iterable<?>) call(m, "alerts")) alerts.add(describe(al).replaceFirst("number=\\d+ ", ""));
            java.util.Collections.sort(alerts);
            out.add("alerts " + alerts);
            out.add("summary " + call(m, "summary"));
            // times of day are masked: the report is written at the time of the run
            out.add("handover " + ((String) call(m, "handoverReport")).replaceAll("\\d\\d:\\d\\d(:\\d\\d)?", "hh:mm"));
            out.add("report " + report(m, ids, rnd));
            return out;
        }
    }
}
