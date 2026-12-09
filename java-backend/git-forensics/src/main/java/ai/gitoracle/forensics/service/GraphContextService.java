package ai.gitoracle.forensics.service;

import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads what the investigator needs from the graph: candidate commits for the files an error
 * points at (scored by {@link CandidateScorer}), those files' bug history, and the files that
 * usually change with them.
 */
@Service
public class GraphContextService {

    /** Candidates fetched before scoring; the newest commits touching the files, or the repository. */
    static final int POOL = 40;

    /** Earlier fixes returned per file. */
    static final int PAST_FIXES_PER_FILE = 3;

    // Only commits in the job's history: ancestors of its commit along PARENT_OF (the commit
    // included). A timestamp cut-off alone offered other branches' commits: on the golden eval,
    // case5's candidates were mostly the other cases' bug commits, all on sibling branches of the
    // same repository, and the model picked one. When the job's commit isn't in the graph,
    // $ancestors is null and the timestamp is all there is.
    static final String ANCESTORS =
        "MATCH (h:Commit {repo: $repo, sha: $head})<-[:PARENT_OF*0..]-(c:Commit) " +
        "RETURN DISTINCT c.sha AS sha";

    private static final String CANDIDATE_SUFFIX =
        "CALL { " +
        "  WITH c " +
        "  OPTIONAL MATCH (d:Developer)-[:AUTHORED]->(c) " +
        "  OPTIONAL MATCH (d)-[:AUTHORED]->(o:Commit {repo: c.repo}) " +
        "  WHERE NOT coalesce(o.out_of_order, false) AND NOT coalesce(o.is_merge, false) " +
        "  RETURN count(DISTINCT o) AS authorCommits, " +
        "         count(DISTINCT CASE WHEN EXISTS { (o)-[:BUG_FIXED_BY]->(:Commit) } THEN o END) AS authorBuggy " +
        "} " +
        "RETURN c.sha AS sha, c.message_short AS message, c.author_name AS author, " +
        "       toString(c.timestamp) AS timestamp, c.timestamp.epochMillis AS millis, " +
        "       coalesce(c.is_bug_fix, false) AS bugFix, coalesce(c.files_changed, 0) AS filesChanged, " +
        "       touched, churn, COUNT { (c)-[:BUG_FIXED_BY]->(:Commit) } AS laterFixes, authorCommits, authorBuggy";

    // Each requested file together with the paths it had before a move (RENAMED_FROM), so a commit
    // that changed it under an earlier name counts; `touched` reports the name asked about.
    private static final String LINEAGE =
        "UNWIND $files AS asked " +
        "MATCH (current:File {repo: $repo, path: asked}) " +
        "OPTIONAL MATCH (current)-[:RENAMED_FROM*1..10]->(former:File) " +
        "WITH asked, current, collect(DISTINCT former) AS formers " +
        "WITH asked, [current] + formers AS lineage " +
        "UNWIND lineage AS f ";

    static final String CANDIDATES_FOR_FILES =
        LINEAGE +
        "MATCH (c:Commit {repo: $repo})-[m:MODIFIED]->(f) " +
        "WHERE NOT coalesce(c.is_merge, false) AND c.timestamp IS NOT NULL AND c.timestamp.epochMillis <= $before " +
        "  AND ($ancestors IS NULL OR c.sha IN $ancestors) " +
        "WITH c, collect(DISTINCT asked) AS touched, sum(coalesce(m.added, 0) + coalesce(m.deleted, 0)) AS churn " +
        "ORDER BY c.timestamp DESC LIMIT $pool " + CANDIDATE_SUFFIX;

    static final String RECENT_CANDIDATES =
        "MATCH (c:Commit {repo: $repo}) " +
        "WHERE NOT coalesce(c.is_merge, false) AND c.timestamp IS NOT NULL AND c.timestamp.epochMillis <= $before " +
        "  AND coalesce(c.files_changed, 0) > 0 AND ($ancestors IS NULL OR c.sha IN $ancestors) " +
        "WITH c ORDER BY c.timestamp DESC LIMIT $pool " +
        "OPTIONAL MATCH (c)-[m:MODIFIED]->(:File) " +
        "WITH c, [] AS touched, sum(coalesce(m.added, 0) + coalesce(m.deleted, 0)) AS churn " + CANDIDATE_SUFFIX;

    /**
     * Earlier bug fixes to each file (under any of its former paths): fix commits that a traced bug
     * links to (BUG_FIXED_BY), newest first, only from the job's history. The fixer shows how they
     * were fixed, so a patch follows the codebase's own conventions for that kind of change.
     */
    static final String PAST_FIXES =
        LINEAGE +
        "MATCH (fix:Commit {repo: $repo})-[:MODIFIED]->(f) " +
        "WHERE EXISTS { (:Commit)-[:BUG_FIXED_BY]->(fix) } AND fix.timestamp IS NOT NULL " +
        "  AND fix.timestamp.epochMillis <= $before AND ($ancestors IS NULL OR fix.sha IN $ancestors) " +
        "WITH asked, fix, f.path AS pathThen ORDER BY fix.timestamp DESC " +
        "WITH asked, collect({sha: fix.sha, message: fix.message_short, timestamp: toString(fix.timestamp), path: pathThen})[0..$perFile] AS fixes " +
        "UNWIND fixes AS fix " +
        "RETURN asked AS file, fix.sha AS sha, fix.message AS message, fix.timestamp AS timestamp, fix.path AS pathThen";

    static final String FILE_HISTORY =
        "UNWIND $files AS path " +
        "OPTIONAL MATCH (f:File {repo: $repo, path: path}) " +
        "OPTIONAL MATCH (f)-[:RENAMED_FROM*1..10]->(former:File) " +
        "WITH path, f, collect(DISTINCT former.path) AS formerNames " +
        "WITH path, f, [path] + formerNames AS names " +
        "OPTIONAL MATCH (:Commit {repo: $repo})-[r:BUG_FIXED_BY]->(fix:Commit) " +
        "WHERE f IS NOT NULL AND any(n IN names WHERE n IN r.files) " +
        "WITH path, f, names, count(DISTINCT fix) AS bugs " +
        "OPTIONAL MATCH (c:Commit {repo: $repo})-[:MODIFIED]->(x:File {repo: $repo}) WHERE f IS NOT NULL AND x.path IN names " +
        "RETURN path, f IS NOT NULL AS known, bugs, count(DISTINCT c) AS commits, toString(max(c.timestamp)) AS lastChanged";

    static final String CO_CHANGED =
        "UNWIND $files AS path " +
        "MATCH (:File {repo: $repo, path: path})-[r:CO_CHANGED_WITH]-(g:File) " +
        "WHERE NOT g.path IN $files " +
        "RETURN path AS file, g.path AS changesWith, r.count AS count " +
        "ORDER BY count DESC, changesWith LIMIT 15";

    private final Neo4jClient neo4jClient;

    public GraphContextService(Neo4jClient neo4jClient) {
        this.neo4jClient = neo4jClient;
    }

    /**
     * @param files   repository-relative paths the error points at (may be empty)
     * @param headSha the job's commit; candidates are no newer than it (null = no limit)
     */
    public Map<String, Object> context(String repo, List<String> files, String headSha, int limit) {
        long before = Long.MAX_VALUE;
        if (headSha != null) {
            Long headMillis = neo4jClient.query(
                    "MATCH (h:Commit {repo: $repo, sha: $sha}) WHERE h.timestamp IS NOT NULL RETURN h.timestamp.epochMillis AS millis")
                .bind(repo).to("repo").bind(headSha).to("sha")
                .fetchAs(Long.class).one().orElse(null);
            if (headMillis != null) before = headMillis;
        }

        List<Map<String, Object>> fileHistory = files.isEmpty() ? List.of() : rows(FILE_HISTORY, Map.of("repo", repo, "files", files));
        List<String> known = fileHistory.stream().filter(r -> Boolean.TRUE.equals(r.get("known")))
            .map(r -> (String) r.get("path")).toList();

        List<String> ancestors = before == Long.MAX_VALUE ? null : neo4jClient.query(ANCESTORS)
            .bind(repo).to("repo").bind(headSha).to("head")
            .fetchAs(String.class).all().stream().toList();

        Map<String, Object> params = new java.util.HashMap<>();   // HashMap: $ancestors may be null
        params.put("repo", repo);
        params.put("before", before);
        params.put("pool", POOL);
        params.put("ancestors", ancestors);
        if (!known.isEmpty()) params.put("files", known);
        List<Map<String, Object>> raw = rows(known.isEmpty() ? RECENT_CANDIDATES : CANDIDATES_FOR_FILES, params);
        List<CandidateScorer.Scored> ranked = CandidateScorer.rank(raw.stream().map(GraphContextService::toCommit).toList(), known.size(), limit);

        List<Map<String, Object>> candidates = new ArrayList<>();
        for (CandidateScorer.Scored s : ranked) {
            CandidateScorer.Commit c = s.commit();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sha", c.sha());
            m.put("message", c.message());
            m.put("author", c.author());
            m.put("timestamp", c.timestamp());
            m.put("touchedFiles", c.touched());
            m.put("linesChanged", c.churn());
            m.put("filesChanged", c.filesChanged());
            m.put("score", s.score());
            m.put("reasons", s.reasons());
            candidates.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("repo", repo);
        out.put("headInGraph", before != Long.MAX_VALUE);
        out.put("matchedFiles", known);
        out.put("unmatchedFiles", files.stream().filter(f -> !known.contains(f)).toList());
        out.put("candidates", candidates);
        out.put("fileHistory", fileHistory.stream().filter(r -> Boolean.TRUE.equals(r.get("known"))).map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("file", r.get("path"));
            m.put("commits", r.get("commits"));
            m.put("bugsTracedHere", r.get("bugs"));
            m.put("lastChanged", r.get("lastChanged"));
            return m;
        }).toList());
        out.put("coChanged", known.isEmpty() ? List.of() : rows(CO_CHANGED, Map.of("repo", repo, "files", known)));
        if (known.isEmpty()) {
            out.put("pastFixes", List.of());
        } else {
            Map<String, Object> fixParams = new java.util.HashMap<>(params);
            fixParams.put("perFile", PAST_FIXES_PER_FILE);
            out.put("pastFixes", rows(PAST_FIXES, fixParams));
        }
        return out;
    }

    private List<Map<String, Object>> rows(String cypher, Map<String, Object> params) {
        Collection<Map<String, Object>> all = neo4jClient.query(cypher).bindAll(params).fetch().all();
        return new ArrayList<>(all);
    }

    @SuppressWarnings("unchecked")
    static CandidateScorer.Commit toCommit(Map<String, Object> r) {
        return new CandidateScorer.Commit(
            (String) r.get("sha"),
            r.get("message") == null ? "" : (String) r.get("message"),
            r.get("author") == null ? "" : (String) r.get("author"),
            (String) r.get("timestamp"),
            num(r.get("millis")),
            Boolean.TRUE.equals(r.get("bugFix")),
            (int) num(r.get("filesChanged")),
            r.get("touched") == null ? List.of() : List.copyOf((Collection<String>) r.get("touched")),
            num(r.get("churn")),
            num(r.get("laterFixes")),
            num(r.get("authorCommits")),
            num(r.get("authorBuggy")));
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
