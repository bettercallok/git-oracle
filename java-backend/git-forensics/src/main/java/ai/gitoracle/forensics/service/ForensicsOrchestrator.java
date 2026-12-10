package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.ErrorIngestedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Brings a repository's graph up to date whenever an error is ingested for it, so it is usually
 * ready by the time the investigator asks for context (which syncs on demand otherwise).
 *
 * <p>The refusals (invalid URL or branch, repository off the tenant's allow-list, allow-list
 * unreachable) and the ingest itself are {@link RepoSyncService}'s. {@code forensics-complete}
 * reports what was ingested; it used to carry a hardcoded {@code forensicsScore: 0.95}.
 * Nothing consumes it yet.
 */
@Service
public class ForensicsOrchestrator {

    private static final Logger logger = LoggerFactory.getLogger(ForensicsOrchestrator.class);

    private final RepoSyncService sync;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    public ForensicsOrchestrator(RepoSyncService sync, KafkaTemplate<String, Object> kafkaTemplate) {
        this.sync = sync;
        this.kafkaTemplate = kafkaTemplate;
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

    /** Returns what was published, or empty when the event was refused. Package-private for tests. */
    Optional<Map<String, Object>> ingest(ErrorIngestedEvent event) throws Exception {
        RepoSyncService.Result result;
        try {
            result = sync.sync(event.getTenantId(), event.getRepoUrl(), event.getBranch(), null);
        } catch (RepoSyncService.RefusedException e) {
            logger.warn("Not ingesting job {}: {}", event.getJobId(), e.getMessage());
            return Optional.empty();
        }

        Map<String, Object> summary = new HashMap<>();
        summary.put("jobId", event.getJobId() == null ? null : event.getJobId().toString());
        summary.put("tenantId", event.getTenantId() == null ? null : event.getTenantId().toString());
        summary.put("repo", result.repo());
        summary.put("branch", result.branch());
        summary.put("headSha", result.headSha());
        summary.put("commitsIngested", result.commitsIngested());
        summary.put("olderIntroducersAdded", result.olderIntroducersAdded());
        summary.put("bugLinks", result.bugLinks());
        summary.put("incremental", result.incremental());
        kafkaTemplate.send(KafkaTopics.FORENSICS_COMPLETE,
            event.getJobId() == null ? result.repo() : event.getJobId().toString(), summary);
        return Optional.of(summary);
    }
}
