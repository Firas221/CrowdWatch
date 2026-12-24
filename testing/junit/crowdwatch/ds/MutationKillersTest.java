package crowdwatch.ds;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Tests written after the first PIT run, one group per cluster of surviving mutants
 * (see the testing report). Each checks behaviour the first tests left open.
 */
class MutationKillersTest {

    static <T> List<T> list(Iterable<T> it) { List<T> l = new ArrayList<>(); for (T t : it) l.add(t); return l; }

    // ---- Queue.remove / dequeue: the rear pointer after removing the last item ----
    @Test void queueRemoveLastThenEnqueue() {
        Queue<String> q = new Queue<>();
        q.enqueue("a"); q.enqueue("b"); q.enqueue("c");
        assertTrue(q.remove("c"));           // rear must move back to "b"
        q.enqueue("d");
        assertEquals(List.of("a", "b", "d"), list(q));
        assertTrue(q.remove("a"));           // front
        assertEquals("b", q.peek());
        assertFalse(q.remove("zz"));
        assertEquals(2, q.size());
    }

    @Test void queueEmptiedThenReused() {
        Queue<Integer> q = new Queue<>();
        q.enqueue(1); assertFalse(q.isEmpty());
        assertEquals(1, q.dequeue());
        assertTrue(q.isEmpty());
        q.enqueue(2); q.enqueue(3);           // rear was reset when the queue emptied
        assertEquals(List.of(2, 3), list(q));
        assertThrows(NoSuchElementException.class, () -> { q.dequeue(); q.dequeue(); q.dequeue(); });
        Queue<String> n = new Queue<>(); n.enqueue(null); n.enqueue("x");
        assertTrue(n.remove(null)); assertEquals(List.of("x"), list(n));
    }

    // ---- LinkedList: tail after remove/removeLast, index bounds, iterator end ----
    @Test void linkedListTailStaysRight() {
        LinkedList<Integer> l = new LinkedList<>();
        l.addLast(1); l.addLast(2); l.addLast(3);
        assertTrue(l.remove(3));
        l.addLast(4);
        assertEquals(List.of(1, 2, 4), list(l));
        assertEquals(4, l.getLast());
        assertTrue(l.remove(1)); assertEquals(2, l.getFirst());
        assertEquals(4, l.removeLast()); assertEquals(2, l.removeLast());
        assertTrue(l.isEmpty());
        l.addFirst(9); assertEquals(9, l.getLast());
        assertFalse(l.isEmpty());
    }

    @Test void linkedListBoundsAndIterator() {
        LinkedList<Integer> l = new LinkedList<>();
        l.addLast(5); l.addLast(6);
        assertThrows(IndexOutOfBoundsException.class, () -> l.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> l.get(2));
        assertEquals(6, l.get(1));
        var it = l.iterator(); it.next(); it.next();
        assertFalse(it.hasNext());
        assertThrows(NoSuchElementException.class, it::next);
    }

    // ---- AVL: each rotation case gives an exact shape; the search trace; height ----
    static AVLTree<Integer, Integer> tree(int... keys) {
        AVLTree<Integer, Integer> t = new AVLTree<Integer, Integer>().traced(); for (int k : keys) t.insert(k, k); return t;
    }

    @Test void avlFourRotationCases() {
        AVLTree<Integer, Integer> ll = tree(3, 2, 1), rr = tree(1, 2, 3), lr = tree(3, 1, 2), rl = tree(1, 3, 2);
        for (AVLTree<Integer, Integer> t : List.of(ll, rr, lr, rl)) {
            assertEquals(2, t.height(), "balanced to height 2");
            t.search(2); assertEquals("[2 (found)]", t.lastPath().toString(), "2 is the root");
        }
        assertEquals(1, ll.rotations()); assertEquals(1, rr.rotations());
        assertEquals(2, lr.rotations()); assertEquals(2, rl.rotations());
    }

    @Test void avlNoRotationWhenBalanced() {
        AVLTree<Integer, Integer> t = tree(2, 1, 3, 4);   // factor -1 at the root: no rotation
        assertEquals(0, t.rotations());
        assertEquals(3, t.height());
        assertEquals(0, tree().height());
        assertEquals(1, tree(7).height());
    }

    @Test void avlSearchAndInsertTraces() {
        AVLTree<Integer, Integer> t = tree(20, 10, 30);
        assertNull(t.search(25));
        assertEquals("[20 go right -> 30 go left -> null (not found)]", t.lastPath().toString());
        t.search(10);
        assertEquals("[20 go left -> 10 (found)]", t.lastPath().toString());
        t.insert(30, 99);
        assertEquals("[20 go right -> 30 (replaced)]", t.lastPath().toString());
        t.insert(5, 5);
        assertEquals("[20 go left -> 10 go left -> 5 (inserted)]", t.lastPath().toString());
    }

    @Test void avlDeleteTracesAndRebalance() {
        AVLTree<Integer, Integer> t = tree(20, 10, 30, 25, 40);
        assertTrue(t.delete(20));
        assertEquals("[20 (two children: replaced by successor 25) -> 30 go left -> 25 (removed)]", t.lastPath().toString());
        assertFalse(t.delete(99));
        assertTrue(t.lastPath().toString().endsWith("null (not found)]"));
        AVLTree<Integer, Integer> r = tree(2, 1, 3, 4);
        r.delete(1);                          // right-heavy now: rotate left at 2
        assertEquals(2, r.height());
        r.search(3); assertEquals("[3 (found)]", r.lastPath().toString());
    }

    @Test void anOrdinaryTreeWritesNoPathDown() {
        AVLTree<Integer, Integer> t = new AVLTree<>();
        for (int k = 0; k < 100; k++) t.insert(k, k);
        assertEquals(50, t.search(50)); assertTrue(t.delete(50)); assertNull(t.search(50));
        assertTrue(t.lastPath().isEmpty(), "every search wrote its whole path down, which took longer than searching");
        t.traced().search(63);
        assertEquals("[63 (found)]", t.lastPath().toString());
    }

    // ---- MinHeap and MergeSort against the Java library, and the merge trace ----
    @Test void heapForgetsWhatWasPolled() throws Exception {
        MinHeap<Object> h = new MinHeap<>((x, y) -> Integer.compare(x.hashCode(), y.hashCode()));
        java.lang.ref.WeakReference<Object> gone = new java.lang.ref.WeakReference<>(addAndPoll(h));
        for (int i = 0; i < 200 && gone.get() != null; i++) { System.gc(); Thread.sleep(10); }
        assertNull(gone.get(), "a finished search must not keep its last item in memory");
    }

    private static Object addAndPoll(MinHeap<Object> h) {
        h.insert(new Object());
        return h.poll();
    }

    @Test void heapMatchesPriorityQueueOnRandomInput() {
        Random rnd = new Random(42);
        for (int round = 0; round < 50; round++) {
            MinHeap<Integer> h = new MinHeap<>(Integer::compare); PriorityQueue<Integer> ref = new PriorityQueue<>();
            for (int i = 0; i < 200; i++) {
                if (rnd.nextInt(3) > 0 || ref.isEmpty()) { int v = rnd.nextInt(100); h.insert(v); ref.add(v); }
                else assertEquals(ref.poll(), h.poll());
            }
            while (!ref.isEmpty()) assertEquals(ref.poll(), h.poll());
        }
    }

    @Test void mergeSortTraceAndOddSizes() {
        LinkedList<String> trace = new LinkedList<>();
        Integer[] a = {3, 1, 2};
        MergeSort.sort(a, Integer::compare, trace);
        assertArrayEquals(new Integer[] {1, 2, 3}, a);
        assertEquals("[  merge [0..1]: 1, 3 -> merge [0..2]: 1, 2, 3]", trace.toString());
        Integer[] two = {2, 1}; MergeSort.sort(two, Integer::compare); assertArrayEquals(new Integer[] {1, 2}, two);
        Integer[] rev = {9, 8, 7, 6, 5, 4, 3}; MergeSort.sort(rev, Integer::compare);
        assertArrayEquals(new Integer[] {3, 4, 5, 6, 7, 8, 9}, rev);
    }

    // ---- Graph: growing past 16 nodes, re-adding a node, a path to the source itself ----
    @Test void graphGrowsAndReusesNodes() {
        Graph g = new Graph();
        for (int i = 0; i < 40; i++) assertEquals(i, g.addNode("N" + i));
        assertEquals(7, g.addNode("N7"), "an existing node keeps its index");
        assertEquals(40, g.size());
        for (int i = 1; i < 40; i++) assertTrue(g.connect("N" + (i - 1), "N" + i, 1));
        assertFalse(g.connect("N0", "N1", -3));
        Graph.Paths p = g.shortestPaths("N0");
        assertEquals(39, p.distanceTo("N39"));
        assertEquals(40, p.pathTo("N39").size());
        assertEquals("[N0]", p.pathTo("N0").toString());
        assertEquals("N0 (0)", p.visitOrder.getFirst());
        assertEquals(-1, g.indexOf(null));
    }

    @Test void dijkstraPrefersTheCheaperOfTwoEqualHopRoutes() {
        Graph g = new Graph();
        for (String s : new String[] {"S", "A", "B", "T"}) g.addNode(s);
        g.connect("S", "A", 5); g.connect("A", "T", 5); g.connect("S", "B", 4); g.connect("B", "T", 5);
        Graph.Paths p = g.shortestPaths("S");
        assertEquals(9, p.distanceTo("T"));
        assertEquals("[S -> B -> T]", p.pathTo("T").toString());
        g.connect("S", "T", 9);              // a tie: the first route found (via B) is kept
        assertEquals(9, g.shortestPaths("S").distanceTo("T"));
    }

    // ---- CircularBuffer edges ----
    @Test void ringBufferEdges() {
        CircularBuffer<Integer> b = new CircularBuffer<>(2);
        assertNull(b.last());
        assertThrows(IndexOutOfBoundsException.class, () -> b.get(-1));
        b.add(1);
        assertEquals(1, b.last());
        assertThrows(IndexOutOfBoundsException.class, () -> b.get(1));
    }
}
