package com.pr_reviewer.prreviewer.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class CodebaseIndexingService {
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;

    public void indexChunks(String repoFullName, String filename, List<Document> chunks) {
        Set<String> existing = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT id::text FROM vector_store WHERE metadata->>'repo' = ? AND metadata->>'filename' = ?",
                String.class, repoFullName, filename));

        // identical chunks in one file share an id, keep only one
        Map<String, Document> wanted = new LinkedHashMap<>();
        for (Document d : chunks) wanted.putIfAbsent(d.getId(), d);

        List<String> toDelete = existing.stream().filter(id -> !wanted.containsKey(id)).toList();
        List<Document> toAdd = wanted.values().stream().filter(d -> !existing.contains(d.getId())).toList();

        if (!toDelete.isEmpty()) vectorStore.delete(toDelete);
        if (!toAdd.isEmpty()) vectorStore.add(toAdd);

        log.info("Indexed {}: {} unchanged, {} added, {} removed",
                filename, wanted.size() - toAdd.size(), toAdd.size(), toDelete.size());
    }
}
