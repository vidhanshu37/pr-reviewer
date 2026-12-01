package com.pr_reviewer.prreviewer.filter;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;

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
}