package crowdwatch.ds;

import static org.junit.jupiter.api.Assertions.*;

import java.util.NoSuchElementException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for the hand-written data structures (crowdwatch.ds). */
class DataStructuresTest {

    @Nested @DisplayName("AVL tree")
    class AVL {
        @Test void insertSearchAndReplace() {
            AVLTree<String, Integer> t = new AVLTree<>();
            assertTrue(t.insert("GATE-A", 1));
            assertTrue(t.insert("GATE-B", 2));
            assertFalse(t.insert("GATE-A", 10), "a second insert of a key replaces its value");
            assertEquals(10, t.search("GATE-A"));
            assertEquals(2, t.size());
            assertNull(t.search("GATE-Z"));
        }

        @Test void deleteLeafInnerAndRoot() {
            AVLTree<Integer, Integer> t = new AVLTree<>();
            for (int k : new int[] {50, 30, 70, 20, 40, 60, 80}) t.insert(k, k);
            assertTrue(t.delete(20));   // leaf
            assertTrue(t.delete(30));   // one child
            assertTrue(t.delete(50));   // root, two children
            assertFalse(t.delete(99));
            assertEquals("[40 -> 60 -> 70 -> 80]", t.keysInOrder().toString());
            assertEquals(4, t.size());
        }

        @ParameterizedTest(name = "{0} ascending keys stay balanced")
        @ValueSource(ints = {1, 2, 7, 100, 1000, 10000})
        void staysBalanced(int n) {
            AVLTree<Integer, Integer> t = new AVLTree<>();
            for (int i = 0; i < n; i++) t.insert(i, i);  // worst case for a plain binary search tree
            double bound = 1.45 * Math.log(n + 2) / Math.log(2);
            assertTrue(t.height() <= bound, "height " + t.height() + " > AVL bound " + bound);
            assertEquals(n, t.size());
        }

        @Test void inOrderIsSorted() {
            AVLTree<Integer, String> t = new AVLTree<>();
            for (int k : new int[] {5, 3, 9, 1, 7}) t.insert(k, "v" + k);
            assertEquals("[v1 -> v3 -> v5 -> v7 -> v9]", t.inOrder().toString());
        }
    }

    @Nested @DisplayName("Min-heap")
    class Heap {
        @Test void pollsInAscendingOrder() {
            MinHeap<Integer> h = new MinHeap<>(Integer::compare);
            for (int v : new int[] {5, 1, 4, 1, 9, 2, 6}) h.insert(v);
            StringBuilder out = new StringBuilder();
            while (!h.isEmpty()) out.append(h.poll()).append(' ');
            assertEquals("1 1 2 4 5 6 9 ", out.toString());
        }

        @Test void growsPastItsFirstArray() {
            MinHeap<Integer> h = new MinHeap<>(Integer::compare);
            for (int i = 500; i > 0; i--) h.insert(i);
            assertEquals(500, h.size());
            assertEquals(1, h.peek());
        }

        @Test void emptyHeapThrows() {
            MinHeap<Integer> h = new MinHeap<>(Integer::compare);
            assertThrows(NoSuchElementException.class, h::poll);
            assertThrows(NoSuchElementException.class, h::peek);
        }
    }

    @Nested @DisplayName("Graph and Dijkstra")
    class Dijkstra {
        Graph g() {
            Graph g = new Graph();
            for (String s : new String[] {"A", "B", "C", "D", "E"}) g.addNode(s);
            g.connect("A", "B", 4); g.connect("A", "C", 1); g.connect("C", "B", 2);
            g.connect("B", "D", 5); g.connect("C", "D", 8);
            return g;
        }

        @Test void shortestDistancesAndPath() {
            Graph.Paths p = g().shortestPaths("A");
            assertEquals(0, p.distanceTo("A"));
            assertEquals(3, p.distanceTo("B"), "A-C-B (1+2) beats A-B (4)");
            assertEquals(8, p.distanceTo("D"), "A-C-B-D (1+2+5) beats A-C-D (9)");
            assertEquals("[A -> C -> B -> D]", p.pathTo("D").toString());
        }

        @Test void unreachableAndUnknown() {
            Graph.Paths p = g().shortestPaths("A");
            assertEquals(Graph.INF, p.distanceTo("E"));
            assertTrue(p.pathTo("E").isEmpty());
            assertEquals(Graph.INF, p.distanceTo("NOPE"));
        }

        @Test void connectRefusesBadLinks() {
            Graph g = g();
            assertFalse(g.connect("A", "A", 1), "self link");
            assertFalse(g.connect("A", "B", 2), "duplicate");
            assertFalse(g.connect("A", "E", 0), "zero weight");
            assertFalse(g.connect("A", "X", 1), "unknown node");
            assertEquals(5, g.edgeCount());
        }
    }

    @Nested @DisplayName("Circular buffer")
    class Ring {
        @Test void overwritesTheOldest() {
            CircularBuffer<Integer> b = new CircularBuffer<>(3);
            for (int i = 1; i <= 5; i++) b.add(i);
            assertEquals(3, b.size());
            assertEquals(3, b.get(0));
            assertEquals(5, b.last());
            b.replaceLast(50);
            assertEquals(50, b.get(2));
            assertThrows(IndexOutOfBoundsException.class, () -> b.get(3));
        }

        @Test void replaceLastOnEmptyThrows() {
            assertThrows(IllegalStateException.class, () -> new CircularBuffer<Integer>(2).replaceLast(1));
        }
    }

    @Nested @DisplayName("Queue and linked list")
    class Lists {
        @Test void queueIsFirstInFirstOut() {
            Queue<String> q = new Queue<>();
            q.enqueue("a"); q.enqueue("b"); q.enqueue("c");
            assertTrue(q.remove("b"));
            assertEquals("a", q.dequeue());
            assertEquals("c", q.dequeue());
            assertTrue(q.isEmpty());
        }

        @Test void linkedListEnds() {
            LinkedList<Integer> l = new LinkedList<>();
            l.addLast(2); l.addFirst(1); l.addLast(3);
            assertEquals(1, l.getFirst());
            assertEquals(3, l.removeLast());
            assertEquals(2, l.get(1));
            assertTrue(l.remove(1));
            assertEquals(1, l.size());
            assertThrows(NoSuchElementException.class, () -> new LinkedList<Integer>().getFirst());
        }
    }

    @Nested @DisplayName("Merge sort")
    class Sort {
        record P(String name, int k) {}

        @Test void sortsAndIsStable() {
            P[] a = {new P("x", 2), new P("a", 1), new P("y", 2), new P("b", 1), new P("z", 0)};
            MergeSort.sort(a, (p, q) -> Integer.compare(p.k, q.k));
            StringBuilder s = new StringBuilder();
            for (P p : a) s.append(p.name);
            assertEquals("zabxy", s.toString(), "equal keys keep their order");
        }

        @Test void emptyAndSingle() {
            Integer[] e = {}; MergeSort.sort(e, Integer::compare); assertEquals(0, e.length);
            Integer[] one = {7}; MergeSort.sort(one, Integer::compare); assertEquals(7, one[0]);
        }
    }
}
