package ai.gitoracle.forensics.service;

import ai.gitoracle.core.security.RepoNames;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * A tenant's repository allow-list, read from the orchestrator ({@code GET /api/v1/repos}),
 * which owns it. Used by the risk heatmap (which repositories a caller may see) and by the
 * ingest (which repositories may be cloned into the graph at all).
 */
@Component
public class RepoAllowList {

    private final RestTemplate restTemplate;
    private final String orchestratorUrl;
    private final String internalToken;

    @Autowired
    public RepoAllowList(@Value("${gitoracle.orchestrator-url:http://localhost:8083}") String orchestratorUrl,
                         @Value("${gitoracle.internal-token:}") String internalToken) {
        this(new RestTemplate(), orchestratorUrl, internalToken);
    }

    RepoAllowList(RestTemplate restTemplate, String orchestratorUrl, String internalToken) {
        this.restTemplate = restTemplate;
        this.orchestratorUrl = orchestratorUrl;
        this.internalToken = internalToken;
    }

    /**
     * The tenant's allowed repositories as lower-cased {@code owner/name}. A blank tenant means
     * the default one, as at the orchestrator.
     *
     * @throws RestClientException when the orchestrator can't be asked
     */
    @SuppressWarnings("unchecked")
    public List<String> repos(String tenantId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Token", internalToken);
        if (tenantId != null && !tenantId.isBlank()) {
            headers.set("X-Tenant-ID", tenantId);
        }
        Map<String, Object> body = restTemplate.exchange(orchestratorUrl + "/api/v1/repos", HttpMethod.GET,
            new HttpEntity<>(headers), Map.class).getBody();
        Object repos = body == null ? null : body.get("repos");
        if (!(repos instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(r -> String.valueOf(r).toLowerCase(Locale.ROOT)).toList();
    }

    /** Whether the tenant may use this repository. A URL that isn't a GitHub repository never is. */
    public boolean allows(UUID tenantId, String repoUrl) {
        String slug = RepoNames.slug(repoUrl);
        return slug != null && repos(tenantId == null ? null : tenantId.toString()).contains(slug);
    }
}
