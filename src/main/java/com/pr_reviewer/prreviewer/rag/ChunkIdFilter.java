package com.pr_reviewer.prreviewer.rag;

import com.pr_reviewer.prreviewer.filter.CuckooFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@Slf4j
@Component
@RequiredArgsConstructor
public class ChunkIdFilter {

    private static final int PAGE_SIZE = 10_000;
    private static final long MIN_CAPACITY = 10_000;

    private final JdbcTemplate jdbcTemplate;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final AtomicBoolean rebuilding = new AtomicBoolean(false);

    private CuckooFilter filter;          // guarded by lock
    private volatile boolean ready;

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        startRebuild();
    }

    /** false = definitely not indexed. true = maybe (or filter not ready): confirm in the DB. */
    public boolean mightContain(String id) {
        if (!ready) return true;
        lock.readLock().lock();
        try {
            return filter.mightContain(id);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Call only AFTER the chunk is committed to the DB. */
    public void add(String id) {
        if (!ready) return;
        boolean ok;
        lock.writeLock().lock();
        try {
            ok = filter.add(id);
        } finally {
            lock.writeLock().unlock();
        }
        if (!ok) {
            log.warn("Chunk filter is full, rebuilding a larger one");
            startRebuild();
        }
    }

    /** Call only AFTER the chunk is deleted from the DB, and only for ids that were indexed. */
    public void remove(String id) {
        if (!ready) return;
        lock.writeLock().lock();
        try {
            filter.remove(id);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void startRebuild() {
        if (!rebuilding.compareAndSet(false, true)) return;   // one rebuild at a time
        CompletableFuture.runAsync(() -> {
            try {
                rebuild();
            } catch (Exception e) {
                log.warn("Chunk filter rebuild failed, DB will be used for every check: {}", e.toString());
            } finally {
                rebuilding.set(false);
            }
        });
    }

    private void rebuild() {
        long start = System.nanoTime();
        Long rows = jdbcTemplate.queryForObject("SELECT count(*) FROM vector_store", Long.class);
        long capacity = Math.max(MIN_CAPACITY, (long) ((rows == null ? 0 : rows) * 1.5));
        CuckooFilter fresh = new CuckooFilter(capacity);

        String last = "00000000-0000-0000-0000-000000000000";
        long loaded = 0;
        while (true) {
            List<String> page = jdbcTemplate.queryForList(
                    "SELECT id::text FROM vector_store WHERE id > ?::uuid ORDER BY id LIMIT " + PAGE_SIZE,
                    String.class, last);
            if (page.isEmpty()) break;
            for (String id : page) fresh.add(id);
            loaded += page.size();
            last = page.get(page.size() - 1);
        }

        lock.writeLock().lock();
        try {
            filter = fresh;
            ready = true;
        } finally {
            lock.writeLock().unlock();
        }
        log.info("Chunk filter ready: {} ids, capacity {}, {} ms",
                loaded, capacity, (System.nanoTime() - start) / 1_000_000);
    }
}