package ai.gitoracle.forensics.controller;

import ai.gitoracle.forensics.service.RepoAllowList;
import org.junit.jupiter.api.Test;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Security audit D3: /api/v1/risk returned the whole graph — every analysed
 * repository's hotspots and developers — to any tenant. It now asks the
 * orchestrator for the caller's allow-list and shows only those repositories.
 */
class RiskControllerTest {

    private final Neo4jClient neo4j = mock(Neo4jClient.class);
    private final RepoAllowList allowList = mock(RepoAllowList.class);
    private final RiskController controller = new RiskController(neo4j, allowList);

    @Test
    void aTenantWithNoAllowedReposSeesNothingAndTheGraphIsNotQueried() {
        when(allowList.repos("tenant-a")).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> response = controller.getRiskHeatmap("tenant-a");

        assertThat(response.getBody()).containsEntry("files", List.of()).containsEntry("developers", List.of());
        verifyNoInteractions(neo4j);
    }

    @Test
    void anUnreachableOrchestratorIsA503NotTheWholeGraph() {
        when(allowList.repos("tenant-a")).thenThrow(new ResourceAccessException("connection refused"));

        assertThat(controller.getRiskHeatmap("tenant-a").getStatusCode().value()).isEqualTo(503);
        verifyNoInteractions(neo4j);
    }

    @Test
    void hotspotsCountWhereBugsCameFromNotWhereFixesLanded() {
        assertThat(RiskController.FILE_QUERY).contains("BUG_FIXED_BY").doesNotContain("isBugFix");
        assertThat(RiskController.DEVELOPER_QUERY).contains("BUG_FIXED_BY").contains("WITH d,");
    }
}
