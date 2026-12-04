package com.pr_reviewer.prreviewer.filter;

import java.util.concurrent.ThreadLocalRandom;

public class CuckooFilter implements MembershipFilter {

    private static final int SLOTS_PER_BUCKET = 4;
    private static final int MAX_KICKS = 500;
    private static final double TARGET_LOAD = 0.95;

    private final char[] table;     // 16-bit fingerprints, 0 = empty slot
    private final int numBuckets;   // always a power of two
    private final int bucketMask;   // numBuckets - 1
    private long count;

    // set when a kick chain fails: holds one displaced fingerprint so it is never lost
    private boolean hasVictim;
    private char victimFp;
    private int victimIndex;

    public CuckooFilter(long expectedItems) {
        if (expectedItems <= 0 || expectedItems > 100_000_000L) {
            throw new IllegalArgumentException("expectedItems out of range");
        }
        long needed = (long) Math.ceil(expectedItems / (SLOTS_PER_BUCKET * TARGET_LOAD));
        int n = (int) Math.max(needed, 2);
        this.numBuckets = Integer.highestOneBit(n - 1) << 1; // next power of two
        this.bucketMask = numBuckets - 1;
        this.table = new char[numBuckets * SLOTS_PER_BUCKET];
    }

    @Override
    public boolean add(String key) {
        if (hasVictim) return false;             // already full

        long h = hash64(key);
        char fp = fingerprint(h);
        int i1 = index(h);
        int i2 = altIndex(i1, fp);

        if (insertIntoBucket(i1, fp) || insertIntoBucket(i2, fp)) {
            count++;
            return true;
        }

        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int i = rnd.nextBoolean() ? i1 : i2;
        for (int kick = 0; kick < MAX_KICKS; kick++) {
            int pos = i * SLOTS_PER_BUCKET + rnd.nextInt(SLOTS_PER_BUCKET);
            char evicted = table[pos];
            table[pos] = fp;                     // take the slot
            fp = evicted;                        // now re-home the one we kicked out
            i = altIndex(i, fp);
            if (insertIntoBucket(i, fp)) {
                count++;
                return true;
            }
        }
        hasVictim = true;                        // keep the last displaced fingerprint
        victimFp = fp;
        victimIndex = i;
        count++;                                 // our key is in; filter is now full
        return true;
    }

    @Override
    public boolean mightContain(String key) {
        long h = hash64(key);
        char fp = fingerprint(h);
        int i1 = index(h);
        int i2 = altIndex(i1, fp);
        if (bucketContains(i1, fp) || bucketContains(i2, fp)) return true;
        return hasVictim && victimFp == fp && (victimIndex == i1 || victimIndex == i2);
    }

    @Override
    public boolean remove(String key) {
        long h = hash64(key);
        char fp = fingerprint(h);
        int i1 = index(h);
        int i2 = altIndex(i1, fp);

        if (removeFromBucket(i1, fp) || removeFromBucket(i2, fp)) {
            count--;
            reinsertVictim();                    // a slot just opened up
            return true;
        }
        if (hasVictim && victimFp == fp && (victimIndex == i1 || victimIndex == i2)) {
            hasVictim = false;
            count--;
            return true;
        }
        return false;
    }

    @Override
    public long size() {
        return count;
    }

    public long memoryBytes() {
        return (long) table.length * Character.BYTES;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static long hash64(String key) {
        long h = 0xcbf29ce484222325L;            // FNV-1a, then a strong final mix
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x100000001b3L;
        }
        return mix64(h);
    }

    private static char fingerprint(long h) {
        char fp = (char) (h & 0xFFFF);
        return fp == 0 ? 1 : fp;                 // 0 is reserved for "empty"
    }

    private int index(long h) {
        return (int) (h >>> 32) & bucketMask;
    }

    private int altIndex(int index, char fp) {
        return (index ^ (int) mix64(fp)) & bucketMask;
    }

    private boolean insertIntoBucket(int bucket, char fp) {
        int base = bucket * SLOTS_PER_BUCKET;
        for (int s = 0; s < SLOTS_PER_BUCKET; s++) {
            if (table[base + s] == 0) {
                table[base + s] = fp;
                return true;
            }
        }
        return false;
    }

    private boolean bucketContains(int bucket, char fp) {
        int base = bucket * SLOTS_PER_BUCKET;
        for (int s = 0; s < SLOTS_PER_BUCKET; s++) {
            if (table[base + s] == fp) return true;
        }
        return false;
    }

    private boolean removeFromBucket(int bucket, char fp) {
        int base = bucket * SLOTS_PER_BUCKET;
        for (int s = 0; s < SLOTS_PER_BUCKET; s++) {
            if (table[base + s] == fp) {
                table[base + s] = 0;
                return true;
            }
        }
        return false;
    }

    private void reinsertVictim() {
        if (!hasVictim) return;
        if (insertIntoBucket(victimIndex, victimFp)
                || insertIntoBucket(altIndex(victimIndex, victimFp), victimFp)) {
            hasVictim = false;
        }
    }
}