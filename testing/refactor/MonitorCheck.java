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

        /** Loads a venue, puts random crowds in, and records what the monitor answers. */
        List<String> scenario(String venueText, Random rnd) throws Exception {
            Object p = call(profile, "parse", venueText);
            Object m = monitor.getConstructor(clock).newInstance(clock.getField("SYSTEM").get(null));
            call(m, "loadVenue", p, false);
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
            out.add("summary " + call(m, "summary"));
            return out;
        }
    }
}
