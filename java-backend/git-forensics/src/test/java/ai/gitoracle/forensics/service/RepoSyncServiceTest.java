package ai.gitoracle.forensics.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Both paths into the graph (the error-ingested listener and the graph-context endpoint) act on
 * their own, so they apply the orchestrator's refusals before cloning anything.
 */
class RepoSyncServiceTest {

    private final GitHistoryReader reader = mock(GitHistoryReader.class);
    private final BugIntroducerFinder finder = mock(BugIntroducerFinder.class);
    private final Neo4jGraphService graph = mock(Neo4jGraphService.class);
    private final RepoAllowList allowList = mock(RepoAllowList.class);
    private final RepoSyncService sync = new RepoSyncService(reader, finder, graph, allowList, 500, 2000);
    private final UUID tenant = UUID.randomUUID();

    private void nothingCloned() throws Exception {
        verify(reader, never()).clone(anyString(), any(), anyInt());
        verify(graph, never()).ingest(any(), any(), any());
    }

    private RepoSyncService.Refusal refusal(String url, String branch) {
        try {
            sync.sync(tenant, url, branch, null);
        } catch (RepoSyncService.RefusedException e) {
            return e.reason();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("not refused");
    }

    @Test
    void aRepositoryOffTheTenantsAllowListIsNotCloned() throws Exception {
        when(allowList.allows(tenant, "https://github.com/someone/else")).thenReturn(false);
        assertThat(refusal("https://github.com/someone/else", null)).isEqualTo(RepoSyncService.Refusal.NOT_ALLOWED);
        nothingCloned();
    }

    @Test
    void anUnreachableAllowListFailsClosed() throws Exception {
        when(allowList.allows(any(), anyString())).thenThrow(new ResourceAccessException("down"));
        assertThat(refusal("https://github.com/o/r", null)).isEqualTo(RepoSyncService.Refusal.ALLOW_LIST_UNAVAILABLE);
        nothingCloned();
    }

    @Test
    void invalidUrlsAndBranchesAreRefusedBeforeAskingAnyone() throws Exception {
        assertThat(refusal("file:///etc/passwd", null)).isEqualTo(RepoSyncService.Refusal.INVALID_REPO);
        assertThat(refusal("https://github.com/o/r", "--upload-pack=x")).isEqualTo(RepoSyncService.Refusal.INVALID_REPO);
        assertThat(refusal("https://gitlab.com/o/r", null)).isEqualTo(RepoSyncService.Refusal.INVALID_REPO);
        verifyNoInteractions(allowList);
        nothingCloned();
    }

    @Test
    void anAllowedRepositoryIsClonedAtTheJobsBranch() throws Exception {
        when(allowList.allows(tenant, "https://github.com/Owner/Repo")).thenReturn(true);
        when(reader.clone(anyString(), any(), anyInt())).thenThrow(new java.io.IOException("offline"));

        assertThatThrownBy(() -> sync.sync(tenant, "https://github.com/Owner/Repo", "release/1.2", null))
            .isInstanceOf(java.io.IOException.class);
        verify(reader).clone(eq("https://github.com/Owner/Repo"), eq("release/1.2"), eq(500));
        verify(graph, never()).ingest(any(), any(), any());
    }

    @Test
    void aCommitAlreadyInTheGraphOnceTheLockIsHeldSkipsTheClone() throws Exception {
        when(allowList.allows(any(), anyString())).thenReturn(true);
        when(graph.existingShas("o/r", List.of("abcdef1234567"))).thenReturn(Set.of("abcdef1234567"));

        RepoSyncService.Result result = sync.sync(tenant, "https://github.com/o/r", null, "ABCDEF1234567");

        assertThat(result.commitsIngested()).isZero();
        nothingCloned();
    }

    @Test
    void syncsRunOneAtATimeEvenForDifferentRepositories() throws Exception {
        when(allowList.allows(any(), anyString())).thenReturn(true);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        when(reader.clone(anyString(), any(), anyInt())).thenAnswer(inv -> {
            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            Thread.sleep(100);
            inside.decrementAndGet();
            throw new java.io.IOException("stop here");
        });

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        for (int i = 0; i < 3; i++) {
            String url = "https://github.com/o/r" + i;   // three repositories: memory, not just duplicate work
            pool.submit(() -> {
                start.await();
                try { sync.sync(tenant, url, "main", null); } catch (Exception ignored) { }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(maxInside.get()).isEqualTo(1);
        verify(reader, times(3)).clone(anyString(), any(), anyInt());
    }
}
