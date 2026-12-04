package com.pr_reviewer.prreviewer.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class CodebaseIndexingService {
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;
    private final ChunkIdFilter chunkIdFilter;

    @Value("${chunk.filter.enabled:true}")
    private boolean filterEnabled;

    @Value("${rag.max-chunks-per-repo:20000}")
    private int maxChunksPerRepo;

    private final ConcurrentMap<String, Object> repoLocks = new ConcurrentHashMap<>();


//    This is testing comment from vidhanshu
    public void indexChunks(String repoFullName, String filename, List<Document> chunks) {
        // identical chunks in one file share an id, keep one
        Map<String, Document> wanted = new LinkedHashMap<>();
        for (Document d : chunks) wanted.putIfAbsent(d.getId(), d);

        // one indexed query: everything currently stored for this file
        Set<String> existing = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT id::text FROM vector_store WHERE metadata->>'repo' = ? AND metadata->>'filename' = ?",
                String.class, repoFullName, filename));

        List<Document> toAdd = wanted.values().stream()
                .filter(d -> !existing.contains(d.getId())).toList();
        List<String> stale = existing.stream()
                .filter(id -> !wanted.containsKey(id)).toList();

        // shadow check: how right was the filter, before we change anything?
        int missed = 0;
        int falsePositive = 0;
        if (filterEnabled) {
            for (String id : wanted.keySet()) {
                boolean said = chunkIdFilter.mightContain(id);
                boolean truth = existing.contains(id);
                if (truth && !said) missed++;
                if (!truth && said) falsePositive++;
            }
        }

        // add first, delete second: a crash in between leaves extra chunks, never a missing file
        long embedMs = 0;
        if (!toAdd.isEmpty()) {
            long t0 = System.nanoTime();
            vectorStore.add(toAdd);                                   // embeds, then writes to the DB
            embedMs = (System.nanoTime() - t0) / 1_000_000;
            log.info("Indexed {} new chunks for {}/{} in {} ms", toAdd.size(), repoFullName, filename, embedMs);
            for (Document d : toAdd) chunkIdFilter.add(d.getId());    // filter only AFTER the DB write
        }
        if (!stale.isEmpty()) {
            vectorStore.delete(stale);
            for (String id : stale) chunkIdFilter.remove(id);         // these ids were really indexed
        }

        enforceCap(repoFullName);

        log.info("Indexed {}: {} chunks, {} added, {} unchanged, {} stale removed | filter: {} missed, {} false positives",
                filename, wanted.size(), toAdd.size(), wanted.size() - toAdd.size(), stale.size(), missed, falsePositive);
    }

    public void deleteFile(String repoFullName, String filename) {
        List<String> ids = jdbcTemplate.queryForList(
                "SELECT id::text FROM vector_store WHERE metadata->>'repo' = ? AND metadata->>'filename' = ?",
                String.class, repoFullName, filename);
        if (ids.isEmpty()) return;
        vectorStore.delete(ids);                                     // DB first
        for (String id : ids) chunkIdFilter.remove(id);              // then the filter
        log.info("Deleted {} chunks of removed file {}", ids.size(), filename);
    }

    private void enforceCap(String repoFullName) {
        synchronized (repoLocks.computeIfAbsent(repoFullName, k -> new Object())) {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM vector_store WHERE metadata->>'repo' = ?", Long.class, repoFullName);
            if (count == null || count <= maxChunksPerRepo) return;

            int target = (int) (maxChunksPerRepo * 0.9);
            int toEvict = (int) (count - target);
            List<String> ids = jdbcTemplate.queryForList(
                    "SELECT id::text FROM vector_store WHERE metadata->>'repo' = ? "
                            + "ORDER BY (metadata->>'indexedAt')::bigint ASC NULLS FIRST LIMIT ?",
                    String.class, repoFullName, toEvict);
            if (ids.isEmpty()) return;

            vectorStore.delete(ids);                                  // DB first
            for (String id : ids) chunkIdFilter.remove(id);           // then the filter
            log.warn("Repo {} over cap ({} > {}): evicted {} oldest chunks",
                    repoFullName, count, maxChunksPerRepo, ids.size());
        }
    }

}