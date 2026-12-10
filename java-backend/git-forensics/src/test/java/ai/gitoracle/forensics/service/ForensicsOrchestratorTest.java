package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.ErrorIngestedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ForensicsOrchestratorTest {

    private final RepoSyncService sync = mock(RepoSyncService.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
    private final ForensicsOrchestrator forensics = new ForensicsOrchestrator(sync, kafka);

    private final ErrorIngestedEvent event = ErrorIngestedEvent.builder().tenantId(UUID.randomUUID()).jobId(UUID.randomUUID())
        .repoUrl("https://github.com/o/r").branch("main").build();

    @Test
    void aRefusedEventPublishesNothing() throws Exception {
        when(sync.sync(any(), anyString(), any(), any())).thenThrow(new RepoSyncService.RefusedException(
            RepoSyncService.Refusal.NOT_ALLOWED, "nope"));
        assertThat(forensics.ingest(event)).isEmpty();
        verifyNoInteractions(kafka);
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsWhatWasIngestedNotAHardcodedScore() throws Exception {
        when(sync.sync(event.getTenantId(), "https://github.com/o/r", "main", null))
            .thenReturn(new RepoSyncService.Result("o/r", "main", "abc", 12, 3, 1, true));

        Map<String, Object> summary = forensics.ingest(event).orElseThrow();

        assertThat(summary).containsEntry("commitsIngested", 12).containsEntry("bugLinks", 3)
            .containsEntry("olderIntroducersAdded", 1).containsEntry("jobId", event.getJobId().toString())
            .doesNotContainKey("forensicsScore");
        verify(kafka).send(eq(KafkaTopics.FORENSICS_COMPLETE), eq(event.getJobId().toString()), any(Map.class));
    }

    @Test
    void theListenerNeverThrows() throws Exception {
        when(sync.sync(any(), anyString(), any(), any())).thenThrow(new IllegalStateException("boom"));
        forensics.handleErrorIngested(event);
        verifyNoInteractions(kafka);
    }
}
