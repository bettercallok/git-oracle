package ai.gitoracle.forensics.controller;

import ai.gitoracle.forensics.service.GraphContextService;
import ai.gitoracle.forensics.service.Neo4jGraphService;
import ai.gitoracle.forensics.service.RepoSyncService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class GraphContextControllerTest {

    private static final String TENANT = UUID.randomUUID().toString();
    private static final String SHA = "a".repeat(40);

    private final RepoSyncService sync = mock(RepoSyncService.class);
    private final Neo4jGraphService graph = mock(Neo4jGraphService.class);
    private final GraphContextService context = mock(GraphContextService.class);
    private final GraphContextController controller = new GraphContextController(sync, graph, context);

    private ResponseEntity<Map<String, Object>> call(List<String> files) {
        return controller.graphContext(new GraphContextController.Request(TENANT, "https://github.com/o/r", "main", SHA, files, null));
    }

    @Test
    void refusalsMapToStatusCodes() throws Exception {
        for (var c : List.of(
                new Object[]{RepoSyncService.Refusal.INVALID_REPO, 400},
                new Object[]{RepoSyncService.Refusal.NOT_ALLOWED, 403},
                new Object[]{RepoSyncService.Refusal.ALLOW_LIST_UNAVAILABLE, 503})) {
            reset(sync);
            when(sync.authorize(any(), anyString(), any())).thenThrow(
                new RepoSyncService.RefusedException((RepoSyncService.Refusal) c[0], "x"));
            assertThat(call(List.of()).getStatusCode().value()).isEqualTo(c[1]);
        }
        verifyNoInteractions(graph, context);
    }

    @Test
    void aCommitAlreadyInTheGraphIsAnsweredWithoutSyncing() throws Exception {
        when(sync.authorize(any(), anyString(), any())).thenReturn("o/r");
        when(graph.existingShas("o/r", List.of(SHA))).thenReturn(Set.of(SHA));
        when(context.context(UUID.fromString(TENANT), "o/r", List.of("src/a.py"), SHA, 10)).thenReturn(Map.of("candidates", List.of()));

        ResponseEntity<Map<String, Object>> response = call(List.of("./src/a.py", "src/a.py"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("synced", false);
        verify(sync, never()).sync(any(), anyString(), any(), any());
    }

    @Test
    void anUnknownCommitSyncsFirstAndAFailedSyncIsReportedNotFatal() throws Exception {
        when(sync.authorize(any(), anyString(), any())).thenReturn("o/r");
        when(graph.existingShas(anyString(), anyList())).thenReturn(Set.of());
        when(sync.sync(any(), anyString(), any(), eq(SHA))).thenThrow(new java.io.IOException("clone failed"));
        when(context.context(any(), anyString(), anyList(), any(), anyInt())).thenReturn(Map.of("candidates", List.of()));

        ResponseEntity<Map<String, Object>> response = call(List.of());

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("synced", false).containsEntry("syncError", "clone failed");
    }

    @Test
    void anUnreachableGraphIs503() throws Exception {
        when(sync.authorize(any(), anyString(), any())).thenReturn("o/r");
        when(graph.existingShas(anyString(), anyList())).thenThrow(new IllegalStateException("bolt down"));
        assertThat(call(List.of()).getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void badInputIs400() throws Exception {
        assertThat(controller.graphContext(new GraphContextController.Request("not-a-uuid", "https://github.com/o/r", null, SHA, List.of(), null))
            .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.graphContext(new GraphContextController.Request(TENANT, "https://github.com/o/r", null, "--option", List.of(), null))
            .getStatusCode().value()).isEqualTo(400);
        assertThat(call(List.of("../etc/passwd")).getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(sync);
    }

    @Test
    void filesAreCleanedAndCapped() {
        assertThat(GraphContextController.cleanFiles(List.of("./a.py", "a.py", " b/c.py "))).containsExactly("a.py", "b/c.py");
        for (String bad : List.of("/etc/passwd", "a/../../b", "..", "a\\b", "x\u0000y")) {
            assertThatThrownBy(() -> GraphContextController.cleanFiles(List.of(bad))).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        List<String> many = java.util.stream.IntStream.range(0, 80).mapToObj(i -> "f" + i + ".py").toList();
        assertThat(GraphContextController.cleanFiles(many)).hasSize(GraphContextController.MAX_FILES);
    }
}
