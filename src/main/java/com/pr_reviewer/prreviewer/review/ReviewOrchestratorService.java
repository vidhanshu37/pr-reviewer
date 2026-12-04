package com.pr_reviewer.prreviewer.review;

import com.pr_reviewer.prreviewer.agent.AgentCommentFormatter;
import org.springframework.beans.factory.annotation.Value;
import com.fasterxml.jackson.databind.JsonNode;
import com.pr_reviewer.prreviewer.agent.AgentClient;
import com.pr_reviewer.prreviewer.agent.AgentReviewResponse;
import com.pr_reviewer.prreviewer.dto.FileDiff;
import com.pr_reviewer.prreviewer.dto.Review;
import com.pr_reviewer.prreviewer.github.GitHubClientService;
import com.pr_reviewer.prreviewer.llm.LLMReviewService;
import com.pr_reviewer.prreviewer.mcp.security.McpJwtService;
import com.pr_reviewer.prreviewer.rag.RepoIndexingService;
import com.pr_reviewer.prreviewer.rag.RetrievalService;
import com.pr_reviewer.prreviewer.review.repository.ReviewRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReviewOrchestratorService {

    private final GitHubClientService gitHubClientService;
    private final LLMReviewService llmReviewService;
    private final DiffFilterService diffFilterService;
    private final DiffChunkingService diffChunkingService;
    private final ReviewCacheService reviewCacheService;
    private final RepoIndexingService repoIndexingService;
    private final RetrievalService retrievalService;
    private final DiffCompressionService diffCompressionService;
    private final ReviewRepository reviewRepository;
    private final McpJwtService mcpJwtService;
    private final AgentClient agentClient;
    @Value("${agent.enabled:false}")
    private boolean agentEnabled;

    @Async("reviewTaskExecutor")
    public void processPullRequestAsync(JsonNode webhookPayload, String deliveryId) {
        String owner = webhookPayload.at("/repository/owner/login").asText();
        String repo = webhookPayload.at("/repository/name").asText();
        int prNumber = webhookPayload.at("/pull_request/number").asInt();
        long installationId = webhookPayload.at("/installation/id").asLong();

//        if(!reviewCacheService.markDeliveryProcessed(deliveryId)) {
//            return;
//        }

        try {
            List<FileDiff> allFiles = gitHubClientService.fetchPullRequestFiles(owner, repo, prNumber, installationId); // fetch file and max 100 in 1 page
            List<FileDiff> relevantFiles = diffFilterService.filterRelevantFiles(allFiles); // remove irrelevant file

            if (relevantFiles.isEmpty()) {
                log.info("No relevant files to review for PR #{} on {}/{} — skipping review", prNumber, owner, repo);
                return;
            }

            String repoFullName = owner + "/" + repo;
            String headSha = webhookPayload.at("/pull_request/head/sha").asText();

            // Indexing always runs, whichever reviewer posts the comment (keeps the RAG index fresh).
            for (FileDiff file : relevantFiles) {
                if ("removed".equals(file.getStatus())) {
                    repoIndexingService.deleteFileAsync(repoFullName, file.getFilename());
                    continue;
                }
                if ("renamed".equals(file.getStatus()) && file.getPreviousFilename() != null) {
                    repoIndexingService.deleteFileAsync(repoFullName, file.getPreviousFilename());
                }
                repoIndexingService.indexFileAsync(owner, repo, repoFullName, headSha, installationId, file);
            }

            // Agent first. If it posted its review, skip the old single-LLM pipeline.
            String agentComment = runAgentStage(webhookPayload);
            if (agentComment != null) {
                Review agentRecord = new Review();
                agentRecord.setRepoFullName(repoFullName);
                agentRecord.setPrNumber(prNumber);
                agentRecord.setSummary(agentComment);
                agentRecord.setRetrievedChunkCount(0);
                agentRecord.setCreatedAt(Instant.now());
                reviewRepository.save(agentRecord);
                return;
            }

            String diff = diffCompressionService.buildCompressedDiff(relevantFiles);
//            String diffHash = reviewCacheService.hashDiff(diff);

            Set<String> fileInThisPr = relevantFiles.stream()
                    .map(FileDiff::getFilename)
                    .collect(Collectors.toSet());

            List<Document> retrievedChunks = retrievalService.retrieveRelevantChunks(diff, fileInThisPr, repoFullName);
            log.info("vidhanshu ::: first retrieved chunk = {}",
                    retrievedChunks.isEmpty() ? "NONE" : retrievedChunks.get(0));

//            String summary = reviewCacheService.getCachedSummary(diffHash);

//            if(summary == null) {
            String summary = llmReviewService.generateSummary(diff, retrievedChunks);

//                reviewCacheService.putSummary(diffHash, summary);
//            }

//            this will send the summary as a comment to the PR

            if(summary.isBlank()) {
                log.error("LLM returned blank summary for PR #{} on {} - skipping comment post", prNumber, repoFullName);
                return;
            }

            gitHubClientService.postComment(owner, repo, prNumber, summary, installationId);
            log.info("Review posted for PR #{} on {}/{}", prNumber, owner, repo);

            Review reviewRecord = new Review();
            reviewRecord.setRepoFullName(repoFullName);
            reviewRecord.setPrNumber(prNumber);
            reviewRecord.setSummary(summary);
            reviewRecord.setRetrievedChunkCount(retrievedChunks.size());
            reviewRecord.setCreatedAt(Instant.now());
            reviewRepository.save(reviewRecord);
        } catch (Exception e) {
            log.error("Failed to process PR #{} on {}/{}: {}", prNumber, owner, repo, e.getMessage(), e);
        }
    }

    /** @return the markdown comment the agent posted to GitHub, or null (caller then runs the old pipeline). */
    private String runAgentStage(JsonNode webhookPayload) {
        if (!agentEnabled) {
            return null;
        }
        try {
            ReviewJob job = ReviewJob.fromWebhook(webhookPayload);
            String jobToken = mcpJwtService.issue(
                    job.jobId(), job.repoFullName(), job.prNumber(), job.installationId(), job.headSha());
            log.info("Issued MCP job token jobId={} repo={} pr={} (token not logged)",
                    job.jobId(), job.repoFullName(), job.prNumber());

            AgentReviewResponse result = agentClient.review(job, jobToken);
            log.info("Agent result jobId={} status={} findings={} trace={} error={}",
                    job.jobId(), result.status(), result.findings().size(), result.trace(), result.error());

            if (!AgentCommentFormatter.isPostable(result)) {
                log.warn("Agent did not finish (status={}), falling back to single-LLM pipeline", result.status());
                return null;
            }

            String body = AgentCommentFormatter.format(result);
            String[] repo = job.repoFullName().split("/", 2);
            gitHubClientService.postComment(repo[0], repo[1], job.prNumber(), body, job.installationId());
            log.info("Agent review posted jobId={} status={} findings={}",
                    job.jobId(), result.status(), result.findings().size());
            return body;
        } catch (Exception e) {
            log.warn("Agent stage failed, falling back to single-LLM pipeline: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    public Review reviewPullRequestNow(String owner, String repo, int prNumber, long installationId, boolean postComment) {
        String repoFullName = owner + "/" + repo;

        List<FileDiff> relevantFiles = diffFilterService.filterRelevantFiles(
                gitHubClientService.fetchPullRequestFiles(owner, repo, prNumber, installationId));

        if (relevantFiles.isEmpty()) {
            throw new IllegalStateException("This pull request has no reviewable files.");
        }

        String diff = diffCompressionService.buildCompressedDiff(relevantFiles);
        Set<String> names = relevantFiles.stream().map(FileDiff::getFilename).collect(Collectors.toSet());
        List<Document> chunks = retrievalService.retrieveRelevantChunks(diff, names, repoFullName);

        String summary = llmReviewService.generateSummary(diff, chunks);
        if (summary.isBlank()) {
            throw new IllegalStateException("The reviewer returned an empty response. Try again.");
        }
        if (postComment) {
            gitHubClientService.postComment(owner, repo, prNumber, summary, installationId);
        }
        Review review = new Review();
        review.setRepoFullName(repoFullName);
        review.setPrNumber(prNumber);
        review.setSummary(summary);
        review.setRetrievedChunkCount(chunks.size());
        review.setCreatedAt(Instant.now());

        return reviewRepository.save(review);
    }
}