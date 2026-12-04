package com.pr_reviewer.prreviewer.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@EnabledIfSystemProperty(named = "bench", matches = "true")
class CuckooFilterBenchmarkTest {

    private static final int N = 900_000;   // ~86% load on the filter, a realistic case

    private interface Lookup {
        boolean test(String key);
    }

    private static String key(String prefix, int i) {
        return UUID.nameUUIDFromBytes((prefix + i).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static long usedHeap() {
        for (int i = 0; i < 3; i++) System.gc();
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static double nsPerLookup(String[] keys, Lookup f) {
        double best = Double.MAX_VALUE;
        for (int pass = 0; pass < 5; pass++) {          // first passes warm up the JIT, keep the best
            long t0 = System.nanoTime();
            int sink = 0;
            for (String k : keys) if (f.test(k)) sink++;
            long ns = System.nanoTime() - t0;
            if (sink < 0) throw new IllegalStateException();   // keeps the loop from being optimised away
            best = Math.min(best, (double) ns / keys.length);
        }
        return best;
    }

    @Test
    void compare() {
        // exact set: measure everything needed to hold the keys
        long before = usedHeap();
        String[] present = new String[N];
        Set<String> exact = new HashSet<>(N * 2);
        for (int i = 0; i < N; i++) {
            present[i] = key("chunk-", i);
            exact.add(present[i]);
        }
        long exactBytes = usedHeap() - before;

        String[] absent = new String[N];
        for (int i = 0; i < N; i++) absent[i] = key("other-", i);

        CuckooFilter cuckoo = new CuckooFilter(N);
        long t0 = System.nanoTime();
        for (String k : present) {
            if (!cuckoo.add(k)) throw new IllegalStateException("filter full");
        }
        double addNs = (double) (System.nanoTime() - t0) / N;

        int falseNegatives = 0;
        for (String k : present) if (!cuckoo.mightContain(k)) falseNegatives++;
        int falsePositives = 0;
        for (String k : absent) if (cuckoo.mightContain(k)) falsePositives++;

        double cuckooPresent = nsPerLookup(present, cuckoo::mightContain);
        double cuckooAbsent = nsPerLookup(absent, cuckoo::mightContain);
        double setPresent = nsPerLookup(present, exact::contains);
        double setAbsent = nsPerLookup(absent, exact::contains);

        long slots = cuckoo.memoryBytes() / Character.BYTES;
        System.out.printf("%n=== %,d keys ===%n", N);
        System.out.printf("Cuckoo : %,d bytes (%.1f bytes/key, %.1f bits/key), load %.0f%%%n",
                cuckoo.memoryBytes(), (double) cuckoo.memoryBytes() / N, 8.0 * cuckoo.memoryBytes() / N, 100.0 * N / slots);
        System.out.printf("HashSet: ~%,d bytes (~%.0f bytes/key, measured as heap delta)%n", exactBytes, (double) exactBytes / N);
        System.out.printf("Memory : HashSet uses ~%.0fx more%n", (double) exactBytes / cuckoo.memoryBytes());
        System.out.printf("Add    : Cuckoo %.0f ns/key%n", addNs);
        System.out.printf("Lookup present: Cuckoo %.0f ns, HashSet %.0f ns%n", cuckooPresent, setPresent);
        System.out.printf("Lookup absent : Cuckoo %.0f ns, HashSet %.0f ns%n", cuckooAbsent, setAbsent);
        System.out.printf("False negatives: %d, false positives: %d (%.4f%%)%n",
                falseNegatives, falsePositives, 100.0 * falsePositives / N);

        assertThat(falseNegatives).isZero();
        assertThat(falsePositives / (double) N).isLessThan(0.001);
    }
}