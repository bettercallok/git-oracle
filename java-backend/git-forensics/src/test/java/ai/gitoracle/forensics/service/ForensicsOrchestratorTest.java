package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.event.ErrorIngestedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The listener reads error-ingested on its own, so it has to apply the same refusals the
 * orchestrator does before cloning anything into the graph.
 */
class ForensicsOrchestratorTest {

    private final GitHistoryReader reader = mock(GitHistoryReader.class);
    private final BugIntroducerFinder finder = mock(BugIntroducerFinder.class);
    private final Neo4jGraphService graph = mock(Neo4jGraphService.class);
    private final RepoAllowList allowList = mock(RepoAllowList.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
    private final ForensicsOrchestrator forensics = new ForensicsOrchestrator(reader, finder, graph, allowList, kafka, 500, 2000);

    private static ErrorIngestedEvent event(String repoUrl, String branch) {
        return ErrorIngestedEvent.builder().tenantId(UUID.randomUUID()).jobId(UUID.randomUUID())
            .repoUrl(repoUrl).branch(branch).build();
    }

    private void nothingHappened() throws Exception {
        verify(reader, never()).clone(anyString(), any(), anyInt());
        verifyNoInteractions(graph, kafka);
    }

    @Test
    void aRepositoryOffTheTenantsAllowListIsNotCloned() throws Exception {
        ErrorIngestedEvent e = event("https://github.com/someone/else", null);
        when(allowList.allows(e.getTenantId(), e.getRepoUrl())).thenReturn(false);

        assertThat(forensics.ingest(e)).isEmpty();
        nothingHappened();
    }

    @Test
    void anUnreachableAllowListFailsClosed() throws Exception {
        when(allowList.allows(any(), anyString())).thenThrow(new ResourceAccessException("down"));

        assertThat(forensics.ingest(event("https://github.com/o/r", null))).isEmpty();
        nothingHappened();
    }

    @Test
    void invalidUrlsAndBranchesAreRefusedBeforeAskingAnyone() throws Exception {
        assertThat(forensics.ingest(event("file:///etc/passwd", null))).isEmpty();
        assertThat(forensics.ingest(event("https://github.com/o/r", "--upload-pack=x"))).isEmpty();
        assertThat(forensics.ingest(event("https://gitlab.com/o/r", null))).isEmpty();
        verifyNoInteractions(allowList);
        nothingHappened();
    }

    @Test
    void theListenerNeverThrows() {
        when(allowList.allows(any(), anyString())).thenThrow(new IllegalStateException("boom"));
        forensics.handleErrorIngested(event("https://github.com/o/r", null));
        verifyNoInteractions(graph, kafka);
    }

    @Test
    void anAllowedRepositoryIsClonedAtTheJobsBranch() throws Exception {
        ErrorIngestedEvent e = event("https://github.com/Owner/Repo", "release/1.2");
        when(allowList.allows(e.getTenantId(), e.getRepoUrl())).thenReturn(true);
        when(reader.clone(anyString(), any(), anyInt())).thenThrow(new java.io.IOException("offline"));

        try {
            forensics.ingest(e);
        } catch (java.io.IOException expected) {
            // the clone failing is the listener's to log
        }
        verify(reader).clone(eq("https://github.com/Owner/Repo"), eq("release/1.2"), eq(500));
        verifyNoInteractions(graph, kafka);
    }
}
