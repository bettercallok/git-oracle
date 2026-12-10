package ai.gitoracle.orchestrator.service;

import ai.gitoracle.core.model.postgres.AgentJob;
import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.JobOutcomeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * Publishes {@code job-outcome} when a job reaches a state worth learning from, so git-forensics
 * can record in the graph which commit the job blamed, which files its patch changed, and what a
 * human did with its PR.
 *
 * <p>Sent after the surrounding transaction commits (or at once outside one): a state change
 * that rolls back must not reach the graph. Best effort: a failed send is logged and the job
 * carries on; the graph only misses one outcome.
 */
@Component
public class JobOutcomePublisher {

    private static final Logger logger = LoggerFactory.getLogger(JobOutcomePublisher.class);

    /** The states that say something about a job's result. */
    public static final Set<String> OUTCOMES = Set.of("PR_OPENED", "PR_MERGED", "PR_CLOSED", "FAILED", "ESCALATED");

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public JobOutcomePublisher(KafkaTemplate<String, Object> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    /** Called by JobStateService after a successful transition. */
    public void stateChanged(AgentJob job, String to, String reason, OffsetDateTime at) {
        if (!OUTCOMES.contains(to) || job.getId() == null) {
            return;
        }
        JobOutcomeEvent event = toEvent(job, to, reason, at);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send(event);
                }
            });
        } else {
            send(event);
        }
    }

    static JobOutcomeEvent toEvent(AgentJob job, String to, String reason, OffsetDateTime at) {
        String patch = job.getFixPatch();
        if (patch != null && patch.length() > JobOutcomeEvent.MAX_PATCH_CHARS) {
            patch = patch.substring(0, JobOutcomeEvent.MAX_PATCH_CHARS);
        }
        return JobOutcomeEvent.builder()
            .jobId(job.getId())
            .tenantId(job.getTenantId())
            .repoUrl(job.getRepo())
            .errorId(job.getErrorId())
            .state(to)
            .reason(reason == null ? null : reason.substring(0, Math.min(reason.length(), 500)))
            .rootCommit(job.getRootCommit())
            .baseCommit(job.getBaseCommit())
            .prUrl(job.getPrUrl())
            .patch(patch)
            .changedAtMillis(at.toInstant().toEpochMilli())
            .build();
    }

    private void send(JobOutcomeEvent event) {
        try {
            kafkaTemplate.send(KafkaTopics.JOB_OUTCOME, event.getJobId().toString(), event);
        } catch (RuntimeException e) {   // the graph misses one outcome; the job itself is fine
            logger.warn("Could not publish job-outcome for job {}: {}", event.getJobId(), e.getMessage());
        }
    }
}
