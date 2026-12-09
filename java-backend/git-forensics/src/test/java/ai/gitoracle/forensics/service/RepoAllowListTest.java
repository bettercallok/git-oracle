package ai.gitoracle.forensics.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RepoAllowListTest {

    private final RestTemplate rest = mock(RestTemplate.class);
    private final RepoAllowList allowList = new RepoAllowList(rest, "http://orchestrator", "token");

    @SuppressWarnings("unchecked")
    private void orchestratorReturns(Object repos) {
        when(rest.exchange(any(String.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
            .thenReturn(ResponseEntity.ok(Map.of("repos", repos)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void asksWithTheTenantAndInternalTokenAndLowerCases() {
        orchestratorReturns(List.of("Owner/Repo"));

        assertThat(allowList.repos("tenant-a")).containsExactly("owner/repo");

        ArgumentCaptor<HttpEntity<?>> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(rest).exchange(eq("http://orchestrator/api/v1/repos"), eq(HttpMethod.GET), request.capture(), eq(Map.class));
        assertThat(request.getValue().getHeaders().getFirst("X-Tenant-ID")).isEqualTo("tenant-a");
        assertThat(request.getValue().getHeaders().getFirst("X-Internal-Token")).isEqualTo("token");
    }

    @Test
    void allowsMatchesAnyFormOfTheRepositoryUrl() {
        orchestratorReturns(List.of("owner/repo"));
        UUID tenant = UUID.randomUUID();

        assertThat(allowList.allows(tenant, "https://github.com/Owner/Repo.git")).isTrue();
        assertThat(allowList.allows(tenant, "https://github.com/owner/other")).isFalse();
        assertThat(allowList.allows(tenant, "file:///owner/repo")).isFalse();
    }
}
