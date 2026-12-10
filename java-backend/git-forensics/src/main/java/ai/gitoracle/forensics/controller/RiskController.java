package ai.gitoracle.forensics.controller;

import ai.gitoracle.forensics.service.RepoAllowList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1")
public class RiskController {

    private static final Logger logger = LoggerFactory.getLogger(RiskController.class);

    /**
     * Files ranked by how many later bug fixes had to change lines written in them, counted from
     * {@code BUG_FIXED_BY} links (BugIntroducerFinder). This used to count bug-<em>fixing</em>
     * commits per file, i.e. where fixes landed, not where bugs came from.
     */
    static final String FILE_QUERY =
        "MATCH (introducer:Commit)-[r:BUG_FIXED_BY]->(fix:Commit) " +
        "WHERE toLower(introducer.repo) IN $repos " +
        "UNWIND r.files AS path " +
        "WITH introducer.repo AS repo, path, count(DISTINCT fix) AS bugs " +
        "RETURN path AS file, repo, bugs " +
        "ORDER BY bugs DESC, file LIMIT 20";

    /** Below this, one buggy commit reads as a 100% rate. */
    static final int MIN_COMMITS_FOR_RATE = 5;

    /**
     * Each author's share of commits that a later fix traced a bug back to. This used to be their
     * share of bug-<em>fixing</em> commits, which made the people who fix the most bugs look the
     * riskiest; it also grouped by display name, merging different people who share one. Commits
     * added only because a fix blamed them (out_of_order) are left out: every one of them is
     * "buggy", which put their authors at 100%. Authors with fewer than MIN_COMMITS_FOR_RATE
     * commits are not rated.
     */
    static final String DEVELOPER_QUERY =
        "MATCH (d:Developer)-[:AUTHORED]->(c:Commit) " +
        "WHERE toLower(c.repo) IN $repos AND coalesce(c.is_merge, false) = false " +
        "  AND coalesce(c.out_of_order, false) = false " +
        "WITH d, count(c) AS commits, " +
        "     count(CASE WHEN EXISTS { (c)-[:BUG_FIXED_BY]->(:Commit) } THEN 1 END) AS buggy " +
        "WHERE commits >= " + RiskController.MIN_COMMITS_FOR_RATE + " " +
        "RETURN d.name AS name, commits, toFloat(buggy) / commits AS bugRate " +
        "ORDER BY bugRate DESC, commits DESC LIMIT 20";

    private final Neo4jClient neo4jClient;
    private final RepoAllowList allowList;

    public RiskController(Neo4jClient neo4jClient, RepoAllowList allowList) {
        this.neo4jClient = neo4jClient;
        this.allowList = allowList;
    }

    /**
     * Bug hotspots and per-developer bug rates — for the caller's own repositories only. The
     * graph's Commit and File nodes carry their repo slug; the caller's allow-list comes from the
     * orchestrator (the gateway sets X-Tenant-ID from the API key).
     */
    @GetMapping("/risk")
    public ResponseEntity<Map<String, Object>> getRiskHeatmap(
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantId) {
        List<String> repos;
        try {
            repos = allowList.repos(tenantId);
        } catch (RestClientException e) {
            logger.warn("Could not fetch the repository allow-list for tenant {}: {}", tenantId, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", "The repository allow-list is unavailable; try again shortly."));
        }
        if (repos.isEmpty()) {
            return ResponseEntity.ok(Map.of("files", List.of(), "developers", List.of(), "repos", List.of()));
        }

        Collection<Map<String, Object>> files = neo4jClient.query(FILE_QUERY).bind(repos).to("repos").fetch().all()
            .stream().map(row -> {
                long bugs = ((Number) row.get("bugs")).longValue();
                String heat = bugs > 10 ? "critical" : bugs > 5 ? "high" : bugs > 2 ? "medium" : "low";
                return Map.<String, Object>of("file", row.get("file"), "repo", row.get("repo"), "bugs", bugs, "heat", heat);
            }).collect(Collectors.toList());

        Collection<Map<String, Object>> developers = neo4jClient.query(DEVELOPER_QUERY).bind(repos).to("repos").fetch().all()
            .stream().map(row -> Map.<String, Object>of(
                "name", row.get("name") == null ? "" : row.get("name"),
                "commits", row.get("commits"),
                "bugRate", row.get("bugRate")
            )).collect(Collectors.toList());

        return ResponseEntity.ok(Map.of("files", files, "developers", developers, "repos", repos));
    }
}
