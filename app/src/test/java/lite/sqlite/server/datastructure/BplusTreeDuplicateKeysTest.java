package lite.sqlite.server.datastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import lite.sqlite.server.datastructure.BplusTree.BplusTree;

/** B07: a non-unique index finds every matching row, however often a key repeats (FR-018). */
@DisplayName("B+ tree with duplicate keys")
class BplusTreeDuplicateKeysTest {

    private static final int SEEDS = 300;

    @Test
    @DisplayName("B07: key 1 inserted 150 times, then key 3 inserted 50 times, at the engine's degree")
    void repeatedKeysAreAllFound() {
        BplusTree<Integer, Integer> tree = new BplusTree<>(100);
        for (int i = 0; i < 150; i++) {
            tree.insert(1, i);
        }
        for (int i = 0; i < 50; i++) {
            tree.insert(3, 1_000 + i);
        }

        assertEquals(150, tree.searchAll(1).size(), "matches for key 1");
        assertEquals(50, tree.searchAll(3).size(), "matches for key 3");
    }

    @Test
    @DisplayName("same matches as a TreeMap, with keys inserted in runs (uniform keys do not trigger B07)")
    void matchesTreeMap() {
        int[] degrees = {3, 4, 5, 7, 16, 100};
        for (int seed = 0; seed < SEEDS; seed++) {
            Random random = new Random(seed);
            int degree = degrees[seed % degrees.length];
            BplusTree<Integer, Integer> tree = new BplusTree<>(degree);
            Map<Integer, List<Integer>> model = new TreeMap<>();
            int keys = 2 + random.nextInt(12);
            int value = 0; // unique and growing, so each model list is already sorted
            for (int run = 0; run < 15; run++) {
                int key = random.nextInt(keys);
                int length = 1 + random.nextInt(2 * degree);
                for (int i = 0; i < length; i++) {
                    tree.insert(key, value);
                    model.computeIfAbsent(key, k -> new ArrayList<>()).add(value++);
                }
            }
            for (int key = -1; key <= keys; key++) {
                List<Integer> found = new ArrayList<>(tree.searchAll(key));
                found.sort(null);
                assertEquals(model.getOrDefault(key, List.of()), found,
                        "seed " + seed + ", degree " + degree + ", key " + key);
            }
        }
    }
}
