package com.pr_reviewer.prreviewer.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CuckooFilterTest {

    @Test
    void noFalseNegatives() {
        CuckooFilter f = new CuckooFilter(100_000);
        for (int i = 0; i < 100_000; i++) assertThat(f.add("chunk-" + i)).isTrue();
        for (int i = 0; i < 100_000; i++) assertThat(f.mightContain("chunk-" + i)).isTrue();
    }

    @Test
    void falsePositiveRateIsLow() {
        CuckooFilter f = new CuckooFilter(100_000);
        for (int i = 0; i < 100_000; i++) f.add("chunk-" + i);
        int hits = 0;
        for (int i = 0; i < 100_000; i++) if (f.mightContain("other-" + i)) hits++;
        assertThat(hits / 100_000.0).isLessThan(0.001);   // expect ~0.01%
    }

    @Test
    void removedKeyIsGone() {
        CuckooFilter f = new CuckooFilter(1_000);
        f.add("a");
        f.add("b");
        assertThat(f.remove("a")).isTrue();
        assertThat(f.mightContain("a")).isFalse();
        assertThat(f.mightContain("b")).isTrue();
        assertThat(f.size()).isEqualTo(1);
    }

    @Test
    void fullFilterKeepsEveryAddedKeyAndRecoversAfterRemoves() {
        CuckooFilter f = new CuckooFilter(64);
        List<String> added = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            String k = "k-" + i;
            if (!f.add(k)) break;                // filter reported full
            added.add(k);
        }
        assertThat(added).isNotEmpty();
        for (String k : added) assertThat(f.mightContain(k)).isTrue();   // no false negatives even when full
        for (String k : added) assertThat(f.remove(k)).isTrue();
        assertThat(f.size()).isZero();
        assertThat(f.add("fresh")).isTrue();     // usable again
    }
}