package ai.gitoracle.forensics.controller;

import ai.gitoracle.core.security.RepoRefValidator;
import ai.gitoracle.forensics.service.GraphContextService;
import ai.gitoracle.forensics.service.Neo4jGraphService;
import ai.gitoracle.forensics.service.RepoSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Graph context for the investigator: {@code POST /internal/graph/context}.
 *
 * <p>Internal only. The gateway routes nothing under {@code /internal} here, and the
 * InternalAuthFilter requires the internal token, so only services (the investigator agent) can
 * call it. It still checks the tenant's allow-list itself, like every other path into the graph.
 *
 * <p>If the job's commit isn't in the graph yet (the {@code error-ingested} listener is usually
 * still ingesting, or never saw this repository) it syncs first, waiting for an ingest already
 * running. A failed sync is reported, not fatal: the answer is then whatever the graph has.
 */
@RestController
public class GraphContextController {

    private static final Logger logger = LoggerFactory.getLogger(GraphContextController.class);

    static final int MAX_FILES = 50;
    static final int MAX_LIMIT = 25;

    public record Request(String tenantId, String repoUrl, String branch, String headSha,
                          List<String> files, Integer limit) {}

    private final RepoSyncService sync;
    private final Neo4jGraphService graph;
    private final GraphContextService context;

    public GraphContextController(RepoSyncService sync, Neo4jGraphService graph, GraphContextService context) {
        this.sync = sync;
        this.graph = graph;
        this.context = context;
    }

    @PostMapping("/internal/graph/context")
    public ResponseEntity<Map<String, Object>> graphContext(@RequestBody Request request) {
        UUID tenantId;
        String headSha;
        List<String> files;
        try {
            tenantId = request.tenantId() == null || request.tenantId().isBlank() ? null : UUID.fromString(request.tenantId());
            headSha = RepoRefValidator.validateSha(request.headSha());
            headSha = headSha == null ? null : headSha.toLowerCase(Locale.ROOT);
            files = cleanFiles(request.files());
        } catch (IllegalArgumentException e) {   // a malformed tenant id or file path
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (RepoRefValidator.InvalidRepoRefException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        int limit = request.limit() == null ? 10 : Math.max(1, Math.min(MAX_LIMIT, request.limit()));

        String repo;
        try {
            repo = sync.authorize(tenantId, request.repoUrl(), request.branch());
        } catch (RepoSyncService.RefusedException e) {
            return switch (e.reason()) {
                case INVALID_REPO -> error(HttpStatus.BAD_REQUEST, e.getMessage());
                case NOT_ALLOWED -> error(HttpStatus.FORBIDDEN, e.getMessage());
                case ALLOW_LIST_UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
            };
        }

        try {
            boolean covered = headSha != null
                ? !graph.existingShas(repo, List.of(headSha)).isEmpty()
                : graph.hasBeenIngested(repo);
            boolean synced = false;
            String syncError = null;
            if (!covered) {
                try {
                    sync.sync(tenantId, request.repoUrl(), request.branch(), headSha);
                    synced = true;
                } catch (Exception e) {
                    logger.warn("On-demand sync of {} failed: {}", repo, e.getMessage());
                    syncError = e.getMessage();
                }
            }
            Map<String, Object> body = new LinkedHashMap<>(context.context(repo, files, headSha, limit));
            body.put("synced", synced);
            if (syncError != null) body.put("syncError", syncError);
            return ResponseEntity.ok(body);
        } catch (RuntimeException e) {   // Neo4j unreachable or a query failed
            logger.warn("Graph context for {} failed: {}", repo, e.getMessage());
            return error(HttpStatus.SERVICE_UNAVAILABLE, "the repository graph is unavailable");
        }
    }

    /** Repository-relative paths only, deduplicated; at most MAX_FILES. They are only compared, never opened. */
    static List<String> cleanFiles(List<String> files) {
        if (files == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String raw : files) {
            if (raw == null) continue;
            String f = raw.strip();
            while (f.startsWith("./")) f = f.substring(2);
            if (f.isEmpty() || f.length() > 500 || f.startsWith("/") || f.contains("\\")
                    || f.equals("..") || f.startsWith("../") || f.contains("/../") || f.endsWith("/..")
                    || f.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("not a repository-relative path: " + raw);
            }
            if (!out.contains(f)) out.add(f);
            if (out.size() >= MAX_FILES) break;
        }
        return out;
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message == null ? status.getReasonPhrase() : message));
    }
}
