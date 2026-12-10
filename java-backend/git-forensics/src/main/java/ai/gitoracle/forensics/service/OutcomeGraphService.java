package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.JobOutcomeEvent;
import ai.gitoracle.core.security.RepoNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Records what each job did and how it ended (orchestrator: {@code job-outcome}).
 *
 * <pre>
 * (:JobAttempt {job_id, pr_url, tenant_id, repo, state, reason, root_commit, patch, changed_at})
 *     -[:BLAMED]->(:Commit)      the commit the investigator ranked first
 *     -[:CHANGED]->(:File)       the files its patch changed
 * </pre>
 *
 * <p>One node per attempt, keyed by (job, PR URL): when a closed PR is regenerated, the closed
 * attempt keeps its patch and state, so the next cycle can see what was rejected. An event older
 * than what the node already holds is ignored (the outcome topic has several partitions, and the
 * PR reconciler and the webhook can both report a merge). Git history can't show any of this:
 * which commit was blamed, which attempts a human closed. Attempts carry the tenant, and are only
 * ever read for that tenant.
 */
@Service
public class OutcomeGraphService {

    private static final Logger logger = LoggerFactory.getLogger(OutcomeGraphService.class);
    static final int MAX_FILES = 50;

    static final String WRITE_ATTEMPT =
        "MERGE (a:JobAttempt {job_id: $jobId, pr_url: $prUrl}) " +
        "WITH a WHERE a.changed_at IS NULL OR a.changed_at <= $changedAt " +
        "SET a.tenant_id = $tenantId, a.repo = $repo, a.error_id = $errorId, a.state = $state, a.reason = $reason, " +
        "    a.root_commit = $rootCommit, a.base_commit = $baseCommit, a.changed_at = $changedAt, " +
        "    a.patch = coalesce($patch, a.patch) " +
        "RETURN count(a) AS written";

    static final String WRITE_BLAME =
        "MATCH (a:JobAttempt {job_id: $jobId, pr_url: $prUrl}) " +
        "OPTIONAL MATCH (a)-[old:BLAMED]->() DELETE old " +
        "WITH DISTINCT a " +
        "MATCH (c:Commit {repo: $repo, sha: $rootCommit}) " +
        "MERGE (a)-[:BLAMED]->(c)";

    static final String WRITE_CHANGED =
        "MATCH (a:JobAttempt {job_id: $jobId, pr_url: $prUrl}) " +
        "OPTIONAL MATCH (a)-[old:CHANGED]->() DELETE old " +
        "WITH DISTINCT a " +
        "UNWIND $files AS path " +
        "MERGE (f:File {repo: $repo, path: path}) " +
        "MERGE (a)-[:CHANGED]->(f)";

    private final Neo4jClient neo4jClient;
    private final Neo4jGraphService graph;

    public OutcomeGraphService(Neo4jClient neo4jClient, Neo4jGraphService graph) {
        this.neo4jClient = neo4jClient;
        this.graph = graph;
    }

    @KafkaListener(topics = KafkaTopics.JOB_OUTCOME, groupId = "git-forensics-group")
    public void handleJobOutcome(JobOutcomeEvent event) {
        try {
            record(event);
        } catch (RuntimeException e) {   // one lost outcome must not stop the listener
            logger.warn("Could not record outcome {} of job {}: {}", event.getState(), event.getJobId(), e.getMessage());
        }
    }

    /** Returns false when the event was unusable or older than what the graph has. */
    boolean record(JobOutcomeEvent event) {
        String repo = RepoNames.slug(event.getRepoUrl());
        if (event.getJobId() == null || repo == null || event.getState() == null) {
            logger.info("Ignoring job-outcome without a job, a GitHub repository or a state: {}", event.getJobId());
            return false;
        }
        graph.ensureSchema();
        Map<String, Object> p = new HashMap<>();
        p.put("jobId", event.getJobId().toString());
        p.put("prUrl", event.getPrUrl() == null ? "" : event.getPrUrl());
        p.put("tenantId", event.getTenantId() == null ? null : event.getTenantId().toString());
        p.put("repo", repo);
        p.put("errorId", event.getErrorId());
        p.put("state", event.getState());
        p.put("reason", event.getReason());
        p.put("rootCommit", event.getRootCommit() == null ? null : event.getRootCommit().toLowerCase());
        p.put("baseCommit", event.getBaseCommit());
        p.put("changedAt", event.getChangedAtMillis());
        String patch = event.getPatch();
        p.put("patch", patch == null || patch.isBlank() ? null
            : patch.substring(0, Math.min(patch.length(), JobOutcomeEvent.MAX_PATCH_CHARS)));

        Long written = neo4jClient.query(WRITE_ATTEMPT).bindAll(p).fetchAs(Long.class).one().orElse(0L);
        if (written == 0) {
            logger.info("Outcome {} of job {} is older than the graph's; ignored", event.getState(), event.getJobId());
            return false;
        }
        if (p.get("rootCommit") != null) {
            neo4jClient.query(WRITE_BLAME).bindAll(p).run();
        }
        List<String> files = RepoPaths.filesInPatch(patch, MAX_FILES);
        if (!files.isEmpty()) {
            p.put("files", files);
            neo4jClient.query(WRITE_CHANGED).bindAll(p).run();
        }
        logger.info("Recorded {} for job {} on {} ({} file(s))", event.getState(), event.getJobId(), repo, files.size());
        return true;
    }
}
