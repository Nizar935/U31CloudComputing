package ids.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import java.util.BitSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class UnswLoaderTest {
    /** A tiny version of the raw files: same quirks (BOM, no header, hex port, blank/odd labels). */
    private static Path makeData(Path dir) throws Exception {
        Files.writeString(dir.resolve("NUSW-NB15_features.csv"), String.join("\n",
                "No.,Name,Type ,Description",
                "1,srcip,nominal,Source IP address",
                "2,dsport,integer,Destination port number",
                "3,proto,nominal,Transaction protocol",
                "4,ct_src_ ltm,integer,\"No. of connections, with a comma in the description\"",
                "5,attack_cat,nominal,The name of each attack category",
                "6,Label,binary,0 for normal and 1 for attack records"), StandardCharsets.ISO_8859_1);
        Files.writeString(dir.resolve("UNSW-NB15_1.csv"), "\uFEFF" + String.join("\n",
                "1.1.1.1,80,tcp,3,,0",
                "1.1.1.2,0xcc09,udp,4, Fuzzers ,1",
                "1.1.1.3,-,tcp,5,Backdoors,1") + "\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("UNSW-NB15_2.csv"), String.join("\n",
                "1.1.1.4,53,udp,6,Backdoor,1",
                "1.1.1.5,22,tcp,7,,0",
                "1.1.1.6,22,tcp,8,,0") + "\n", StandardCharsets.UTF_8);
        return dir;
    }

    @Test
    void loadsCleansLabelsAndDropsTheOtherLabelColumn(@TempDir Path tmp) throws Exception {
        Dataset ds = UnswLoader.load(makeData(tmp), new UnswLoader.Options("attack_cat", Set.of("srcip"), 1.0, 0, 1));
        assertEquals(6, ds.size());
        assertEquals(List.of("dsport", "proto", "ct_src_ltm"), Arrays.asList(ds.featureNames()),
                "srcip dropped as asked, Label dropped automatically, stray space removed from the name");
        assertEquals(List.of("Normal", "Backdoor", "Fuzzers"), Arrays.asList(ds.classNames()),
                "blank -> Normal, Backdoors merged into Backdoor, spaces trimmed; biggest class first");
        double[][] x = ds.x();
        assertEquals(80, x[0][0]);
        assertEquals(0xcc09, x[1][0], "hex port decoded");
        assertEquals(0, x[2][0], "'-' port becomes 0");
        assertTrue(Double.isNaN(x[0][1]), "text columns are not numbered while loading");
        assertEquals("tcp", ds.text()[1][0]);
        assertNull(ds.text()[0], "numeric columns keep no text");
    }

    @Test
    void textIsNumberedFromTheGivenTrainingRowsOnly(@TempDir Path tmp) throws Exception {
        Dataset ds = UnswLoader.load(makeData(tmp), new UnswLoader.Options("attack_cat", Set.of(), 1.0, 0, 1));
        int protoCol = Arrays.asList(ds.featureNames()).indexOf("proto");
        // train on the rows whose proto is tcp only; udp rows then act like unseen test rows
        java.util.List<Integer> tcp = new java.util.ArrayList<>();
        for (int r = 0; r < ds.size(); r++) if (ds.text()[protoCol][r].equals("tcp")) tcp.add(r);
        int[] train = tcp.stream().mapToInt(Integer::intValue).toArray();
        ds.encodeText(train);
        for (int r = 0; r < ds.size(); r++)
            assertEquals(ds.text()[protoCol][r].equals("tcp") ? 0 : -1, ds.x()[r][protoCol], 1e-12);
    }

    @Test
    void samplingKeepsAtLeastMinPerClass(@TempDir Path tmp) throws Exception {
        Dataset ds = UnswLoader.load(makeData(tmp), new UnswLoader.Options("attack_cat", Set.of(), 0.0001, 1, 3));
        int[] counts = new int[ds.classes()];
        for (int v : ds.y()) counts[v]++;
        for (int c : counts) assertEquals(1, c, "a tiny sample still keeps minPerClass records of every class");
        Dataset again = UnswLoader.load(tmp, new UnswLoader.Options("attack_cat", Set.of(), 0.0001, 1, 3));
        assertArrayEquals(ds.x(), again.x(), "same seed, same sample");
    }

    @Test
    void chooseIsExact() {
        BitSet b = UnswLoader.choose(1000, 137, new Random(1));
        assertEquals(137, b.cardinality());
        assertTrue(b.length() <= 1000);
    }

    @Test
    void binaryLabelModeUsesNormalAndAttack(@TempDir Path tmp) throws Exception {
        Dataset ds = UnswLoader.load(makeData(tmp), new UnswLoader.Options("Label", Set.of(), 1.0, 0, 1));
        assertEquals(List.of("Normal", "Attack"), Arrays.asList(ds.classNames()));
        assertFalse(Arrays.asList(ds.featureNames()).contains("attack_cat"), "attack_cat would give the answer away");
    }
}
