package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.ErrorIngestedEvent;
import ai.gitoracle.core.security.RepoNames;
import ai.gitoracle.core.security.RepoRefValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Brings a repository's graph up to date whenever an error is ingested for it.
 *
 * <p>What changed from the first version, and why:
 * <ul>
 *   <li>The repository must be on the tenant's allow-list. The orchestrator FAILs a job for a
 *       repository that isn't, but this listener reads the same event independently and used to
 *       clone it and write it into the graph regardless.</li>
 *   <li>The URL and branch are validated like every other git-invoking call site, and the job's
 *       branch is cloned rather than always the default.</li>
 *   <li>The temporary clone is deleted afterwards; every error used to leave one behind.</li>
 *   <li>Only commits newer than the branch's last ingested commit are read, and bug-fixing
 *       commits are traced back to the commits that introduced the bugs.</li>
 *   <li>{@code forensics-complete} reports what was ingested. It used to carry a hardcoded
 *       {@code forensicsScore: 0.95}. Nothing consumes it yet.</li>
 * </ul>
 */
@Service
public class ForensicsOrchestrator {

    private static final Logger logger = LoggerFactory.getLogger(ForensicsOrchestrator.class);

    private final GitHistoryReader historyReader;
    private final BugIntroducerFinder bugIntroducers;
    private final Neo4jGraphService graph;
    private final RepoAllowList allowList;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final int historyDepth;
    private final int maxCommits;

    @Autowired
    public ForensicsOrchestrator(GitHistoryReader historyReader, BugIntroducerFinder bugIntroducers,
                                 Neo4jGraphService graph, RepoAllowList allowList,
                                 KafkaTemplate<String, Object> kafkaTemplate,
                                 @Value("${gitoracle.forensics.history-depth:500}") int historyDepth,
                                 @Value("${gitoracle.forensics.max-commits-per-ingest:2000}") int maxCommits) {
        this.historyReader = historyReader;
        this.bugIntroducers = bugIntroducers;
        this.graph = graph;
        this.allowList = allowList;
        this.kafkaTemplate = kafkaTemplate;
        this.historyDepth = historyDepth;
        this.maxCommits = maxCommits;
    }

    @KafkaListener(topics = KafkaTopics.ERROR_INGESTED, groupId = "git-forensics-group")
    public void handleErrorIngested(ErrorIngestedEvent event) {
        logger.info("Forensics received ERROR_INGESTED for job {}", event.getJobId());
        try {
            ingest(event);
        } catch (Exception e) {   // a failed ingest must not stop the listener; the next error retries
            logger.error("Git forensics failed for job {}: {}", event.getJobId(), e.getMessage(), e);
        }
    }

    /**
     * Bug introducers that are neither in this read nor already in the graph: blame can reach
     * past the walk's commit cap, and an incremental read's introducers are usually older commits
     * ingested before (those are fine, they already have nodes).
     */
    java.util.Set<String> missingIntroducers(String repo, GitHistoryReader.History history,
                                              List<BugIntroducerFinder.BugLink> links) {
        java.util.Set<String> read = new java.util.HashSet<>();
        history.commits().forEach(c -> read.add(c.sha()));
        java.util.Set<String> wanted = new java.util.LinkedHashSet<>();
        for (BugIntroducerFinder.BugLink link : links) {
            if (!read.contains(link.introducerSha())) wanted.add(link.introducerSha());
        }
        wanted.removeAll(graph.existingShas(repo, wanted));
        return wanted;
    }

    /** Returns what was published, or empty when the event was refused. Package-private for tests. */
    Optional<Map<String, Object>> ingest(ErrorIngestedEvent event) throws Exception {
        String repoUrl = event.getRepoUrl();
        String repo = RepoNames.slug(repoUrl);
        String branch;
        try {
            RepoRefValidator.validateRepoUrl(repoUrl);
            branch = RepoRefValidator.validateBranch(event.getBranch());
        } catch (RepoRefValidator.InvalidRepoRefException e) {
            logger.warn("Not ingesting job {}: {}", event.getJobId(), e.getMessage());
            return Optional.empty();
        }
        if (repo == null) {
            logger.warn("Not ingesting job {}: {} is not a GitHub repository", event.getJobId(), repoUrl);
            return Optional.empty();
        }

        boolean allowed;
        try {
            allowed = allowList.allows(event.getTenantId(), repoUrl);
        } catch (RestClientException e) {
            // Fail closed: without the allow-list we can't tell whether this tenant may use the repository.
            logger.warn("Not ingesting job {}: the repository allow-list is unavailable ({})", event.getJobId(), e.getMessage());
            return Optional.empty();
        }
        if (!allowed) {
            logger.warn("Not ingesting job {}: {} is not on tenant {}'s allow-list", event.getJobId(), repo, event.getTenantId());
            return Optional.empty();
        }

        try (GitHistoryReader.Checkout checkout = historyReader.clone(repoUrl, branch, historyDepth)) {
            String actualBranch = checkout.git().getRepository().getBranch();
            String lastSha = graph.lastIngestedSha(repo, actualBranch).orElse(null);
            GitHistoryReader.History history = historyReader.readHistory(checkout.git(), lastSha, maxCommits);

            List<BugIntroducerFinder.BugLink> links = history.commits().isEmpty()
                ? List.of()
                : bugIntroducers.find(checkout.git(), history.commits(), history.shallowBoundary());
            if (!history.commits().isEmpty()) {
                history = history.withOlder(historyReader.readCommits(checkout.git(),
                    missingIntroducers(repo, history, links)));
                graph.ingest(repo, history, links);
            }

            Map<String, Object> summary = new HashMap<>();
            summary.put("jobId", event.getJobId() == null ? null : event.getJobId().toString());
            summary.put("tenantId", event.getTenantId() == null ? null : event.getTenantId().toString());
            summary.put("repo", repo);
            summary.put("branch", history.branch());
            summary.put("headSha", history.headSha());
            summary.put("commitsIngested", history.commits().size());
            summary.put("olderIntroducersAdded", history.outOfOrder().size());
            summary.put("bugLinks", links.size());
            summary.put("incremental", history.incremental());
            kafkaTemplate.send(KafkaTopics.FORENSICS_COMPLETE,
                event.getJobId() == null ? repo : event.getJobId().toString(), summary);
            logger.info("Forensics for job {}: {} new commit(s) on {}@{}, {} bug link(s)",
                event.getJobId(), history.commits().size(), repo, history.branch(), links.size());
            return Optional.of(summary);
        }
    }
}
