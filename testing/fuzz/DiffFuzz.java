import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.CircularBuffer;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.ds.MergeSort;
import crowdwatch.ds.MinHeap;
import crowdwatch.ds.Queue;
import java.nio.file.*;
import java.util.*;

/**
 * Differential fuzzing for CrowdWatch.
 *
 * Part 1 runs the same random operations on a CrowdWatch data structure and on a trusted reference
 * from the Java library, and stops at the first answer that differs (the two must always agree).
 * Part 2 mutates the venue file template (changes inputs) and checks the parser's contract:
 * a bad file is refused with an IllegalArgumentException that names the line, never a crash.
 *
 *   java DiffFuzz [seed] [rounds]      the same seed always gives the same inputs
 */
public class DiffFuzz {
    static Random rnd;
    static int checks, findings;
    static final Map<String, String> firstOf = new LinkedHashMap<>();
    static final Map<String, Integer> countOf = new LinkedHashMap<>();

    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 20261214L;
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 2000;
        rnd = new Random(seed);
        System.out.println("Differential fuzzing, seed " + seed + ", " + rounds + " rounds per target");
        run("AVLTree vs java.util.TreeMap", rounds, DiffFuzz::avl);
        run("MinHeap vs java.util.PriorityQueue", rounds, DiffFuzz::heap);
        run("MergeSort vs java.util.Arrays.sort (stable)", rounds, DiffFuzz::sort);
        run("Graph.shortestPaths (Dijkstra) vs Floyd-Warshall", rounds / 4, DiffFuzz::dijkstra);
        run("CircularBuffer vs ArrayDeque model", rounds, DiffFuzz::ring);
        run("Queue vs java.util.ArrayDeque", rounds, DiffFuzz::queue);
        run("LinkedList vs java.util.LinkedList", rounds, DiffFuzz::list);
        String template = Files.readString(Path.of(args.length > 2 ? args[2] : "../examples/template.venue"));
        run("VenueProfile.parse on mutated venue files", rounds * 5, () -> venue(template));
        System.out.println();
        System.out.println("checks: " + checks + ", distinct findings: " + firstOf.size());
        for (Map.Entry<String, String> e : firstOf.entrySet())
            System.out.println("FINDING x" + countOf.get(e.getKey()) + "  " + e.getKey() + "\n    first input: " + e.getValue());
    }

    interface Round { void run() throws Exception; }

    static void run(String name, int rounds, Round r) {
        int before = firstOf.size(), c0 = checks;
        long t = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            try { r.run(); }
            catch (Mismatch m) { finding(name + ": " + m.getMessage(), m.input); }
            catch (Throwable e) { finding(name + ": unexpected " + e.getClass().getSimpleName(), String.valueOf(e.getMessage())); }
        }
        System.out.printf("  %-52s %8d checks  %3d findings  %5d ms%n", name, checks - c0, firstOf.size() - before, (System.nanoTime() - t) / 1_000_000);
    }

    static void finding(String key, String input) {
        findings++;
        // group by kind: the same failure with another area name, number or line is the same finding
        key = key.replaceAll("'[^']*'", "'…'").replaceAll("\"[^\"]*\"", "\"…\"").replaceAll("\\d+", "N")
                 .replaceAll("(unknown area|area|unit|category|link|exit|zone|for) [A-Z][A-Z0-9_-]*", "$1 X");
        countOf.merge(key, 1, Integer::sum);
        firstOf.putIfAbsent(key, input.length() > 300 ? input.substring(0, 300) + "..." : input);
    }

    static final class Mismatch extends RuntimeException {
        final String input;
        Mismatch(String what, String input) { super(what); this.input = input; }
    }

    static void same(Object ours, Object ref, String what, Object input) {
        checks++;
        if (!Objects.equals(ours, ref)) throw new Mismatch(what + " differs: ours=" + ours + " reference=" + ref, String.valueOf(input));
    }

    // ---- Part 1: data structures against the Java library ------------------------------------
    static void avl() {
        AVLTree<Integer, Integer> t = new AVLTree<>(); TreeMap<Integer, Integer> ref = new TreeMap<>();
        List<String> ops = new ArrayList<>();
        int n = 1 + rnd.nextInt(200), range = 1 + rnd.nextInt(100);
        for (int i = 0; i < n; i++) {
            int k = rnd.nextInt(range) - range / 2, op = rnd.nextInt(3);
            if (op == 0) { ops.add("ins " + k); same(t.insert(k, i), ref.put(k, i) == null, "insert result", ops); }
            else if (op == 1) { ops.add("del " + k); same(t.delete(k), ref.remove(k) != null, "delete result", ops); }
            else { ops.add("get " + k); same(t.search(k), ref.get(k), "search", ops); }
            same(t.size(), ref.size(), "size", ops);
        }
        List<Integer> keys = new ArrayList<>(); for (Integer k : t.keysInOrder()) keys.add(k);
        same(keys, new ArrayList<>(ref.keySet()), "in-order keys", ops);
        double bound = 1.45 * Math.log(ref.size() + 2) / Math.log(2);
        checks++; if (t.height() > bound) throw new Mismatch("height " + t.height() + " above the AVL bound", ops.toString());
    }

    static void heap() {
        MinHeap<Integer> h = new MinHeap<>(Integer::compare); PriorityQueue<Integer> ref = new PriorityQueue<>();
        List<String> ops = new ArrayList<>();
        int n = 1 + rnd.nextInt(300);
        for (int i = 0; i < n; i++) {
            if (rnd.nextInt(3) > 0 || ref.isEmpty()) { int v = rnd.nextInt(50); ops.add("+" + v); h.insert(v); ref.add(v); }
            else { ops.add("poll"); same(h.poll(), ref.poll(), "poll", ops); }
            same(h.size(), ref.size(), "size", ops);
            if (!ref.isEmpty()) same(h.peek(), ref.peek(), "peek", ops);
        }
    }

    record Item(int key, int seq) {}

    static void sort() {
        int n = rnd.nextInt(120);
        Item[] a = new Item[n];
        for (int i = 0; i < n; i++) a[i] = new Item(rnd.nextInt(1 + rnd.nextInt(20)), i);
        Item[] ref = a.clone();
        String input = Arrays.toString(a);
        MergeSort.sort(a, (x, y) -> Integer.compare(x.key, y.key));
        Arrays.sort(ref, Comparator.comparingInt(Item::key));   // Arrays.sort on objects is stable
        same(Arrays.asList(a), Arrays.asList(ref), "sorted order (stability included)", input);
    }

    static void dijkstra() {
        int n = 2 + rnd.nextInt(14);
        Graph g = new Graph(); int[][] d = new int[n][n];
        for (int[] row : d) Arrays.fill(row, Graph.INF);
        for (int i = 0; i < n; i++) { g.addNode("N" + i); d[i][i] = 0; }
        StringBuilder edges = new StringBuilder();
        int m = rnd.nextInt(n * 3);
        for (int e = 0; e < m; e++) {
            int a = rnd.nextInt(n), b = rnd.nextInt(n), w = 1 + rnd.nextInt(20);
            if (g.connect("N" + a, "N" + b, w)) { d[a][b] = d[b][a] = Math.min(d[a][b], w); edges.append(a).append('-').append(b).append(':').append(w).append(' '); }
        }
        for (int k = 0; k < n; k++) for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
            if (d[i][k] < Graph.INF && d[k][j] < Graph.INF && d[i][k] + d[k][j] < d[i][j]) d[i][j] = d[i][k] + d[k][j];
        int s = rnd.nextInt(n);
        Graph.Paths p = g.shortestPaths("N" + s);
        for (int t = 0; t < n; t++) {
            same(p.distanceTo("N" + t), d[s][t], "distance N" + s + "->N" + t, edges);
            int walked = 0; String prev = null;
            for (String node : p.pathTo("N" + t)) { if (prev != null) walked += weight(g, prev, node); prev = node; }
            if (d[s][t] < Graph.INF) same(walked, d[s][t], "length of the returned path N" + s + "->N" + t, edges);
        }
    }

    static int weight(Graph g, String a, String b) {
        for (Graph.Edge e : g.neighbours(g.indexOf(a))) if (g.name(e.to).equals(b)) return e.weight;
        throw new Mismatch("path uses a link that does not exist: " + a + "-" + b, "");
    }

    static void ring() {
        int cap = 1 + rnd.nextInt(10);
        CircularBuffer<Integer> b = new CircularBuffer<>(cap); ArrayDeque<Integer> ref = new ArrayDeque<>();
        List<String> ops = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            int v = rnd.nextInt(1000);
            if (rnd.nextInt(4) == 0 && !ref.isEmpty()) { ops.add("replaceLast " + v); b.replaceLast(v); ref.pollLast(); ref.addLast(v); }
            else { ops.add("add " + v); b.add(v); ref.addLast(v); if (ref.size() > cap) ref.pollFirst(); }
            List<Integer> ours = new ArrayList<>(); for (int k = 0; k < b.size(); k++) ours.add(b.get(k));
            same(ours, new ArrayList<>(ref), "contents (cap " + cap + ")", ops);
            same(b.last(), ref.peekLast(), "last", ops);
        }
    }

    static void queue() {
        Queue<Integer> q = new Queue<>(); ArrayDeque<Integer> ref = new ArrayDeque<>();
        List<String> ops = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            int op = rnd.nextInt(4), v = rnd.nextInt(10);
            if (op < 2) { ops.add("enq " + v); q.enqueue(v); ref.addLast(v); }
            else if (op == 2 && !ref.isEmpty()) { ops.add("deq"); same(q.dequeue(), ref.pollFirst(), "dequeue", ops); }
            else { ops.add("remove " + v); same(q.remove(v), ref.removeFirstOccurrence(v), "remove", ops); }
            same(q.size(), ref.size(), "size", ops);
            List<Integer> ours = new ArrayList<>(); for (Integer x : q) ours.add(x);
            same(ours, new ArrayList<>(ref), "contents", ops);
        }
    }

    static void list() {
        LinkedList<Integer> l = new LinkedList<>(); java.util.LinkedList<Integer> ref = new java.util.LinkedList<>();
        List<String> ops = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            int op = rnd.nextInt(6), v = rnd.nextInt(8);
            switch (op) {
                case 0 -> { ops.add("addFirst " + v); l.addFirst(v); ref.addFirst(v); }
                case 1 -> { ops.add("addLast " + v); l.addLast(v); ref.addLast(v); }
                case 2 -> { if (!ref.isEmpty()) { ops.add("removeFirst"); same(l.removeFirst(), ref.removeFirst(), "removeFirst", ops); } }
                case 3 -> { if (!ref.isEmpty()) { ops.add("removeLast"); same(l.removeLast(), ref.removeLast(), "removeLast", ops); } }
                case 4 -> { ops.add("remove " + v); same(l.remove(v), ref.removeFirstOccurrence(v), "remove", ops); }
                default -> { if (!ref.isEmpty()) { int k = rnd.nextInt(ref.size()); ops.add("get " + k); same(l.get(k), ref.get(k), "get", ops); } }
            }
            same(l.size(), ref.size(), "size", ops);
            if (!ref.isEmpty()) { same(l.getFirst(), ref.getFirst(), "first", ops); same(l.getLast(), ref.getLast(), "last", ops); }
        }
    }

    // ---- Part 2: mutated venue files --------------------------------------------------------
    static final String[] JUNK = { "", " ", "|", "||", "-1", "0", "abc", "999999999999", "1e3", "NaN", "3.5", "x|y", "#", ":", "é", "GATE-A", "12:99" };

    static void venue(String template) {
        String[] lines = template.split("\n");
        List<String> body = new ArrayList<>();
        for (String l : lines) if (!l.isBlank() && !l.trim().startsWith("#")) body.add(l);
        int muts = 1 + rnd.nextInt(3);
        List<String> what = new ArrayList<>();
        for (int k = 0; k < muts; k++) {
            int i = rnd.nextInt(body.size());
            String line = body.get(i);
            int colon = line.indexOf(':');
            String key = colon < 0 ? line : line.substring(0, colon + 1);
            String[] f = (colon < 0 ? "" : line.substring(colon + 1)).split("\\|", -1);
            boolean pipes = f.length > 1;
            if (!pipes) f = (colon < 0 ? "" : line.substring(colon + 1)).trim().split("\\s+", -1);
            switch (rnd.nextInt(4)) {
                case 0 -> f[rnd.nextInt(f.length)] = " " + JUNK[rnd.nextInt(JUNK.length)] + " ";   // change one field
                case 1 -> f = Arrays.copyOf(f, rnd.nextInt(f.length + 1));                           // drop fields
                case 2 -> { f = Arrays.copyOf(f, f.length + 1); f[f.length - 1] = JUNK[rnd.nextInt(JUNK.length)]; } // extra field
                default -> { body.remove(i); what.add("removed line '" + line.trim() + "'"); continue; }
            }
            String mutated = key + " " + String.join(pipes ? "|" : " ", f);
            body.set(i, mutated);
            what.add("'" + line.trim() + "' -> '" + mutated.trim() + "'");
        }
        String text = String.join("\n", body);
        checks++;
        VenueProfile p;
        try { p = VenueProfile.parse(text); }
        catch (IllegalArgumentException e) {
            String msg = String.valueOf(e.getMessage());
            if (!(msg.startsWith("Line ") || msg.startsWith("A venue needs")))
                throw new Mismatch("refused without naming the line (" + e.getClass().getSimpleName() + ": " + msg + ")", what.toString());
            return;
        }
        checks++;
        try { new CrowdMonitor(() -> java.time.LocalDateTime.of(2026, 12, 14, 10, 0)).loadVenue(p, true); }
        catch (IllegalArgumentException e) { /* refused while loading, with a reason: fine */ }
        catch (RuntimeException e) { throw new Mismatch("parsed, then loading crashed: " + e, what.toString()); }
    }
}
