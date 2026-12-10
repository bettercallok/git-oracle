package ai.gitoracle.orchestrator;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.JobOutcomeEvent;
import ai.gitoracle.core.model.postgres.AgentJob;
import ai.gitoracle.orchestrator.repository.JobEventRepository;
import ai.gitoracle.orchestrator.service.JobOutcomePublisher;
import ai.gitoracle.orchestrator.service.JobStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** job-outcome feeds the repository graph what each job blamed, changed, and how it ended. */
class JobOutcomePublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
    private final JobStateService states = new JobStateService(TestJobRepository.create(), mock(JobEventRepository.class),
        Clock.fixed(NOW, ZoneOffset.UTC));

    {
        states.setOutcomePublisher(new JobOutcomePublisher(kafka));
    }

    @AfterEach
    void noTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static AgentJob job(String state) {
        AgentJob job = new AgentJob();
        job.setId(UUID.randomUUID());
        job.setTenantId(UUID.randomUUID());
        job.setRepo("https://github.com/o/r");
        job.setErrorId("err-1");
        job.setRootCommit("abc1234");
        job.setBaseCommit("def5678");
        job.setPrUrl("https://github.com/o/r/pull/7");
        job.setFixPatch("--- a/x.py\n+++ b/x.py\n" + "+x\n".repeat(5000));
        job.setState(state);
        return job;
    }

    @Test
    void anOutcomeStateIsPublishedWithWhatTheJobBlamedAndChanged() {
        AgentJob job = job("TESTING");

        states.transition(job, "PR_OPENED", "PR opened", "github-bot");

        ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(eq(KafkaTopics.JOB_OUTCOME), eq(job.getId().toString()), sent.capture());
        JobOutcomeEvent event = (JobOutcomeEvent) sent.getValue();
        assertThat(event.getState()).isEqualTo("PR_OPENED");
        assertThat(event.getRootCommit()).isEqualTo("abc1234");
        assertThat(event.getPrUrl()).isEqualTo("https://github.com/o/r/pull/7");
        assertThat(event.getTenantId()).isEqualTo(job.getTenantId());
        assertThat(event.getChangedAtMillis()).isEqualTo(NOW.toEpochMilli());
        assertThat(event.getPatch()).startsWith("--- a/x.py").hasSize(JobOutcomeEvent.MAX_PATCH_CHARS);
    }

    @Test
    void workingStatesAndRefusedTransitionsPublishNothing() {
        states.transition(job("QUEUED"), "INVESTIGATING", "", "orchestrator");
        states.transition(job("PR_MERGED"), "FAILED", "", "watchdog");   // terminal: refused
        verify(kafka, never()).send(anyString(), anyString(), any());
    }

    @Test
    void insideATransactionItWaitsForTheCommit() {
        TransactionSynchronizationManager.initSynchronization();
        states.transition(job("PR_OPENED"), "PR_MERGED", "merged", "reconciler");
        verify(kafka, never()).send(anyString(), anyString(), any());

        for (TransactionSynchronization s : TransactionSynchronizationManager.getSynchronizations()) {
            s.afterCommit();
        }
        verify(kafka).send(eq(KafkaTopics.JOB_OUTCOME), anyString(), any());
    }

    @Test
    void aFailedSendDoesNotFailTheTransition() {
        when(kafka.send(anyString(), anyString(), any())).thenThrow(new IllegalStateException("broker down"));
        AgentJob job = job("TESTING");
        assertThat(states.transition(job, "FAILED", "tests failed", "test-runner")).isTrue();
        assertThat(job.getState()).isEqualTo("FAILED");
    }
}
