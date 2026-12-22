package ids.data;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SplitterTest {
    @Test
    void stratifiedSplitIsDisjointCompleteAndKeepsClassProportions() {
        int[] y = new int[1000];
        for (int i = 0; i < y.length; i++) y[i] = i < 900 ? 0 : (i < 980 ? 1 : 2); // 900 / 80 / 20
        Splitter.Split s = Splitter.stratified(y, 3, 0.25, 1);

        Set<Integer> a = new HashSet<>(), b = new HashSet<>();
        for (int i : s.first()) a.add(i);
        for (int i : s.second()) b.add(i);
        assertEquals(1000, a.size() + b.size(), "every record lands in exactly one part");
        a.retainAll(b);
        assertTrue(a.isEmpty(), "the parts must not overlap (no test record in training)");

        int[] counts = new int[3];
        for (int i : s.second()) counts[y[i]]++;
        assertEquals(225, counts[0]);
        assertEquals(20, counts[1]);
        assertEquals(5, counts[2]);
    }

    @Test
    void sameSeedGivesSameSplit() {
        int[] y = new int[200];
        for (int i = 0; i < y.length; i++) y[i] = i % 4;
        assertArrayEquals(Splitter.stratified(y, 4, 0.3, 9).second(), Splitter.stratified(y, 4, 0.3, 9).second());
    }
}
