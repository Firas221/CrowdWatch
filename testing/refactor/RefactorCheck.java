import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

/**
 * Behaviour check for a refactoring: loads VenueProfile from the build before the refactoring and from
 * the build after it (two class loaders side by side), feeds both the same venue files, and compares
 * the outcome field by field: the same profile, or the same exception with the same message.
 *
 *   java RefactorCheck <classes-before> <classes-after> <seed> <mutated-files> <venue files...>
 */
public class RefactorCheck {
    public static void main(String[] a) throws Exception {
        Method before = parser(a[0]), after = parser(a[1]);
        Random rnd = new Random(Long.parseLong(a[2]));
        int n = Integer.parseInt(a[3]);
        List<String> corpus = new ArrayList<>();
        for (int k = 4; k < a.length; k++) corpus.add(Files.readString(Path.of(a[k])));
        int same = 0, accepted = 0, refused = 0, checked = 0;
        List<String> inputs = new ArrayList<>(corpus);
        for (int r = 0; r < n; r++) inputs.add(mutate(corpus.get(rnd.nextInt(corpus.size())), rnd));
        for (String text : inputs) {
            String x = outcome(before, text), y = outcome(after, text);
            checked++;
            if (x.equals(y)) { same++; if (x.startsWith("REFUSED")) refused++; else accepted++; }
            else { System.out.println("DIFFERENT for input:\n" + text + "\n--- before: " + x.substring(0, Math.min(300, x.length())) + "\n--- after:  " + y.substring(0, Math.min(300, y.length()))); System.exit(1); }
        }
        System.out.printf("%d venue files, %d identical outcomes (%d accepted, %d refused with the same message), 0 differences%n", checked, same, accepted, refused);
    }

    static Method parser(String dir) throws Exception {
        URLClassLoader l = new URLClassLoader(new URL[] { Path.of(dir).toUri().toURL() }, ClassLoader.getPlatformClassLoader());
        return l.loadClass("crowdwatch.core.VenueProfile").getMethod("parse", String.class);
    }

    static String outcome(Method parse, String text) {
        try { return "ACCEPTED " + dump(parse.invoke(null, text)); }
        catch (InvocationTargetException e) { return "REFUSED " + e.getCause().getClass().getName() + ": " + e.getCause().getMessage(); }
        catch (Exception e) { return "HARNESS " + e; }
    }

    /** Every field of the profile, with lists and arrays written out, so two profiles can be compared as text. */
    static String dump(Object p) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Field f : p.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            sb.append(f.getName()).append('=').append(value(f.get(p))).append(';');
        }
        return sb.toString();
    }

    static String value(Object v) {
        if (v == null) return "null";
        if (v.getClass().isArray()) {
            if (v instanceof Object[] o) { StringBuilder s = new StringBuilder("["); for (Object x : o) s.append(value(x)).append(','); return s + "]"; }
            int len = Array.getLength(v); StringBuilder s = new StringBuilder("[");
            for (int i = 0; i < len; i++) s.append(Array.get(v, i)).append(','); return s + "]";
        }
        if (v instanceof Iterable<?> it) { StringBuilder s = new StringBuilder("("); for (Object x : it) s.append(value(x)).append(','); return s + ")"; }
        return v.toString();
    }

    static final String[] JUNK = { "", " ", "|", "-1", "0", "abc", "999999999999", "1e3", "NaN", "3.5", "x|y", ":", "off", "12:99", "7:30", "http://x", "GATE-A" };

    /** Changes, drops or adds fields on one to three lines, or removes a line: the same mutations as DiffFuzz. */
    static String mutate(String template, Random rnd) {
        List<String> body = new ArrayList<>();
        for (String l : template.split("\n")) if (!l.isBlank() && !l.trim().startsWith("#")) body.add(l);
        for (int m = 1 + rnd.nextInt(3); m > 0 && !body.isEmpty(); m--) {
            int i = rnd.nextInt(body.size());
            String line = body.get(i); int colon = line.indexOf(':');
            String key = colon < 0 ? line : line.substring(0, colon + 1), rest = colon < 0 ? "" : line.substring(colon + 1);
            boolean pipes = rest.contains("|");
            String[] f = pipes ? rest.split("\\|", -1) : rest.trim().split("\\s+", -1);
            switch (rnd.nextInt(4)) {
                case 0 -> f[rnd.nextInt(f.length)] = " " + JUNK[rnd.nextInt(JUNK.length)] + " ";
                case 1 -> f = Arrays.copyOf(f, rnd.nextInt(f.length + 1));
                case 2 -> { f = Arrays.copyOf(f, f.length + 1); f[f.length - 1] = JUNK[rnd.nextInt(JUNK.length)]; }
                default -> { body.remove(i); continue; }
            }
            body.set(i, key + " " + String.join(pipes ? "|" : " ", f));
        }
        return String.join("\n", body);
    }
}
