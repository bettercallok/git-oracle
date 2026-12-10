package ai.gitoracle.forensics.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Writes a repository's history into the Neo4j graph.
 *
 * <pre>
 * (:Developer)-[:AUTHORED]->(:Commit)-[:MODIFIED {added, deleted, change_type}]->(:File)
 * (:Commit)-[:PARENT_OF]->(:Commit)
 * (:Commit)-[:BUG_FIXED_BY {files, lines}]->(:Commit)      introducer -> fix (BugIntroducerFinder)
 * (:File)-[:CO_CHANGED_WITH {count}]-(:File)               files committed together, count >= min
 * (:Branch {repo, name, last_sha})                         where the next ingest resumes
 * </pre>
 *
 * <p>Everything is written with {@code MERGE}, in batches of {@code UNWIND} rows: one round trip
 * per batch rather than, as before, one query per commit and another per file. Each batch is
 * its own transaction, and the branch's {@code last_sha} only moves once every batch has been
 * written, so an ingest that fails part-way is redone in full next time; re-writing is harmless
 * because every write is a {@code MERGE}/{@code SET}, and co-change counts are recomputed from
 * the graph rather than incremented.
 *
 * <p>Commits are keyed by {@code (repo, sha)}, not by SHA alone: a fork shares its parent's
 * SHAs, and one node per SHA meant the second repository overwrote the first's {@code repo}
 * and both repositories' files hung off the same commit.
 */
@Service
public class Neo4jGraphService {

    private static final Logger logger = LoggerFactory.getLogger(Neo4jGraphService.class);
    static final int BATCH_SIZE = 200;

    /**
     * What an ingest writes. A branch ingested at a lower version is read in full again on its next
     * sync. 2: RENAMED_FROM edges and MODIFIED on renamed files. 3: is_release, and co-change
     * without release commits.
     */
    static final int GRAPH_VERSION = 3;

    /** Applied once per process before the first write: the graph must match what the writes MERGE on. */
    static final List<String> SCHEMA = List.of(
        // Commits used to be unique by SHA alone; MERGE on (repo, sha) would fail on a fork under it.
        "DROP CONSTRAINT constraint_commit_sha IF EXISTS",
        "CREATE CONSTRAINT constraint_commit_repo_sha IF NOT EXISTS FOR (c:Commit) REQUIRE (c.repo, c.sha) IS UNIQUE",
        "CREATE CONSTRAINT constraint_file_unique IF NOT EXISTS FOR (f:File) REQUIRE (f.path, f.repo) IS UNIQUE",
        "CREATE CONSTRAINT constraint_branch_unique IF NOT EXISTS FOR (b:Branch) REQUIRE (b.repo, b.name) IS UNIQUE",
        "CREATE CONSTRAINT constraint_job_attempt_unique IF NOT EXISTS FOR (a:JobAttempt) REQUIRE (a.job_id, a.pr_url) IS UNIQUE",
        "CREATE INDEX index_job_attempt_repo_tenant IF NOT EXISTS FOR (a:JobAttempt) ON (a.repo, a.tenant_id)",
        "CREATE INDEX index_commit_repo IF NOT EXISTS FOR (c:Commit) ON (c.repo)",
        "CREATE INDEX index_commit_timestamp IF NOT EXISTS FOR (c:Commit) ON (c.timestamp)",
        // Older ingests wrote camelCase isBugFix; everything else in the graph is snake_case.
        "MATCH (c:Commit) WHERE c.isBugFix IS NOT NULL SET c.is_bug_fix = c.isBugFix REMOVE c.isBugFix"
    );

    private static final String WRITE_COMMITS =
        "UNWIND $rows AS row " +
        "MERGE (c:Commit {repo: $repo, sha: row.sha}) " +
        "SET c.short_sha = row.shortSha, c.message = row.message, c.message_short = row.messageShort, " +
        "    c.author_name = row.authorName, c.author_email = row.authorEmail, " +
        "    c.timestamp = datetime({epochMillis: row.timestamp}), c.is_bug_fix = row.bugFix, " +
        "    c.is_merge = row.merge, c.files_changed = row.filesChanged, " +
        "    c.additions = row.additions, c.deletions = row.deletions, c.parents = row.parents, " +
        "    c.out_of_order = row.outOfOrder, c.is_release = row.release";

    // Developers are keyed by email (init.cypher's constraint). Without one, by name — rather than
    // merging every email-less author into a single "" node.
    private static final String WRITE_AUTHORS_BY_EMAIL =
        "UNWIND $rows AS row " +
        "MATCH (c:Commit {repo: $repo, sha: row.sha}) " +
        "MERGE (d:Developer {email: row.authorEmail}) SET d.name = row.authorName " +
        "MERGE (d)-[:AUTHORED]->(c)";

    private static final String WRITE_AUTHORS_BY_NAME =
        "UNWIND $rows AS row " +
        "MATCH (c:Commit {repo: $repo, sha: row.sha}) " +
        "MERGE (d:Developer {name: row.authorName}) " +
        "MERGE (d)-[:AUTHORED]->(c)";

    // MATCH, not MERGE, on the parent: a parent beyond what was read would otherwise become an
    // empty placeholder node (no author, no timestamp) counted as a commit. Run after every
    // batch of commits is written, so a parent in a later batch is already there.
    private static final String WRITE_PARENTS =
        "UNWIND $rows AS row " +
        "MATCH (c:Commit {repo: $repo, sha: row.sha}) " +
        "UNWIND row.parents AS parentSha " +
        "MATCH (p:Commit {repo: $repo, sha: parentSha}) " +
        "MERGE (p)-[:PARENT_OF]->(c)";

    // The other direction, for commits added out of order (older bug introducers): link the
    // children already in the graph that name them as a parent.
    private static final String WRITE_CHILDREN =
        "UNWIND $shas AS sha " +
        "MATCH (p:Commit {repo: $repo, sha: sha}) " +
        "MATCH (child:Commit {repo: $repo}) WHERE sha IN child.parents " +
        "MERGE (p)-[:PARENT_OF]->(child)";

    private static final String WRITE_FILES =
        "UNWIND $rows AS row " +
        "MATCH (c:Commit {repo: $repo, sha: row.sha}) " +
        "UNWIND row.files AS change " +
        "MERGE (f:File {repo: $repo, path: change.path}) " +
        "SET f.language = change.language " +
        "MERGE (c)-[m:MODIFIED]->(f) " +
        "SET m.added = change.added, m.deleted = change.deleted, m.change_type = change.changeType";

    // A move or rename links the file to its former path, so history under the old name still
    // counts for the new one. On psf/requests (requests/ -> src/requests/), 6 of 7 bug introducers
    // the graph-context missed had changed the file under its old path.
    private static final String WRITE_RENAMES =
        "UNWIND $rows AS row " +
        "UNWIND [change IN row.files WHERE change.changeType = 'RENAME' AND change.oldPath <> change.path] AS change " +
        "MATCH (f:File {repo: $repo, path: change.path}) " +
        "MERGE (old:File {repo: $repo, path: change.oldPath}) " +
        "MERGE (f)-[:RENAMED_FROM]->(old)";

    private static final String WRITE_BUG_LINKS =
        "UNWIND $links AS link " +
        "MATCH (introducer:Commit {repo: $repo, sha: link.introducer}) " +
        "MATCH (fix:Commit {repo: $repo, sha: link.fix}) " +
        "MERGE (introducer)-[r:BUG_FIXED_BY]->(fix) " +
        "SET r.files = link.files, r.lines = link.lines";

    // Recomputed (SET), never incremented, so re-ingesting the same commits can't inflate counts.
    // Bulk commits are left out: a 300-file reformat says nothing about which files belong together.
    // Cleared first, so a pair that no longer qualifies (now that release commits don't count)
    // disappears instead of keeping its old count.
    private static final String CLEAR_CO_CHANGES =
        "UNWIND $paths AS path " +
        "MATCH (:File {repo: $repo, path: path})-[r:CO_CHANGED_WITH]-() " +
        "DELETE r";

    private static final String WRITE_CO_CHANGES =
        "UNWIND $paths AS path " +
        "MATCH (f:File {repo: $repo, path: path})<-[:MODIFIED]-(c:Commit {repo: $repo})-[:MODIFIED]->(g:File) " +
        "WHERE c.files_changed <= $maxFiles AND g <> f AND NOT coalesce(c.is_release, false) " +
        "WITH f, g, count(DISTINCT c) AS together WHERE together >= $minCount " +
        "MERGE (f)-[r:CO_CHANGED_WITH]-(g) " +
        "SET r.count = together";

    private final Neo4jClient neo4jClient;
    private final int coChangeMaxFiles;
    private final int coChangeMinCount;
    private final AtomicBoolean schemaApplied = new AtomicBoolean(false);

    public Neo4jGraphService(
            Neo4jClient neo4jClient,
            @Value("${gitoracle.forensics.co-change.max-files-per-commit:30}") int coChangeMaxFiles,
            @Value("${gitoracle.forensics.co-change.min-count:2}") int coChangeMinCount) {
        this.neo4jClient = neo4jClient;
        this.coChangeMaxFiles = coChangeMaxFiles;
        this.coChangeMinCount = coChangeMinCount;
    }

    /** The last commit ingested for this branch, if any. */
    public Optional<String> lastIngestedSha(String repo, String branch) {
        ensureSchema();
        return neo4jClient.query("MATCH (b:Branch {repo: $repo, name: $branch}) " +
                "RETURN b.last_sha AS sha, coalesce(b.graph_version, 1) AS version")
            .bind(repo).to("repo")
            .bind(branch).to("branch")
            .fetch().one()
            // Ingested by an older version of this code: what it wrote lacks something the
            // queries now rely on (RENAMED_FROM, from version 2), so read the branch in full again.
            .filter(row -> ((Number) row.get("version")).intValue() >= GRAPH_VERSION)
            .map(row -> row.get("sha"))
            .map(String::valueOf);
    }

    /** Whether any branch of this repository has been ingested. */
    public boolean hasBeenIngested(String repo) {
        ensureSchema();
        return neo4jClient.query("MATCH (b:Branch {repo: $repo}) RETURN count(b) > 0 AS any")
            .bind(repo).to("repo").fetchAs(Boolean.class).one().orElse(false);
    }

    /** Which of these commits the graph already has for this repository. */
    public Set<String> existingShas(String repo, java.util.Collection<String> shas) {
        if (shas.isEmpty()) return Set.of();
        ensureSchema();
        return new java.util.HashSet<>(neo4jClient
            .query("UNWIND $shas AS sha MATCH (c:Commit {repo: $repo, sha: sha}) WHERE c.timestamp IS NOT NULL RETURN c.sha AS sha")
            .bind(repo).to("repo")
            .bind(List.copyOf(shas)).to("shas")
            .fetchAs(String.class).all());
    }

    /** Writes the commits and bug links, recomputes co-change for the files touched, then moves the branch cursor. */
    public void ingest(String repo, GitHistoryReader.History history, List<BugIntroducerFinder.BugLink> links) {
        ensureSchema();
        List<Map<String, Object>> rows = commitRows(history.commits(), history.outOfOrder());

        for (List<Map<String, Object>> batch : batches(rows)) {
            run(WRITE_COMMITS, repo, Map.of("rows", batch));
            List<Map<String, Object>> withEmail = batch.stream().filter(r -> !((String) r.get("authorEmail")).isBlank()).toList();
            List<Map<String, Object>> withoutEmail = batch.stream().filter(r -> ((String) r.get("authorEmail")).isBlank()).toList();
            if (!withEmail.isEmpty()) run(WRITE_AUTHORS_BY_EMAIL, repo, Map.of("rows", withEmail));
            if (!withoutEmail.isEmpty()) run(WRITE_AUTHORS_BY_NAME, repo, Map.of("rows", withoutEmail));
            run(WRITE_FILES, repo, Map.of("rows", batch));
            run(WRITE_RENAMES, repo, Map.of("rows", batch));
        }
        for (List<Map<String, Object>> batch : batches(rows)) {
            run(WRITE_PARENTS, repo, Map.of("rows", batch));
        }
        if (!history.outOfOrder().isEmpty()) {
            run(WRITE_CHILDREN, repo, Map.of("shas", List.copyOf(history.outOfOrder())));
        }

        List<Map<String, Object>> linkRows = bugLinkRows(links);
        for (List<Map<String, Object>> batch : batches(linkRows)) {
            run(WRITE_BUG_LINKS, repo, Map.of("links", batch));
        }

        List<String> touched = new ArrayList<>(coChangeCandidates(history.commits(), coChangeMaxFiles));
        for (int i = 0; i < touched.size(); i += BATCH_SIZE) {
            run(CLEAR_CO_CHANGES, repo, Map.of("paths", touched.subList(i, Math.min(touched.size(), i + BATCH_SIZE))));
        }
        for (int i = 0; i < touched.size(); i += BATCH_SIZE) {
            run(WRITE_CO_CHANGES, repo, Map.of(
                "paths", touched.subList(i, Math.min(touched.size(), i + BATCH_SIZE)),
                "maxFiles", coChangeMaxFiles,
                "minCount", coChangeMinCount));
        }

        if (history.headSha() != null) {
            neo4jClient.query("MERGE (b:Branch {repo: $repo, name: $branch}) " +
                    "SET b.last_sha = $sha, b.ingested_at = datetime(), b.graph_version = $version")
                .bind(GRAPH_VERSION).to("version")
                .bind(repo).to("repo")
                .bind(history.branch()).to("branch")
                .bind(history.headSha()).to("sha")
                .run();
        }
        logger.info("Ingested {} commit(s) and {} bug link(s) into the graph for {} ({}), {} file(s) re-checked for co-change",
            rows.size(), linkRows.size(), repo, history.branch(), touched.size());
    }

    private void run(String cypher, String repo, Map<String, Object> params) {
        Map<String, Object> all = new HashMap<>(params);
        all.put("repo", repo);
        neo4jClient.query(cypher).bindAll(all).run();
    }

    /** Best effort, retried on the next ingest if Neo4j refused it. */
    void ensureSchema() {
        if (schemaApplied.get()) {
            return;
        }
        synchronized (schemaApplied) {
            if (schemaApplied.get()) return;
            for (String statement : SCHEMA) {
                neo4jClient.query(statement).run();
            }
            schemaApplied.set(true);
        }
    }

    static List<Map<String, Object>> commitRows(List<GitHistoryReader.CommitData> commits, Set<String> outOfOrder) {
        List<Map<String, Object>> rows = new ArrayList<>(commits.size());
        for (GitHistoryReader.CommitData c : commits) {
            List<Map<String, Object>> files = new ArrayList<>(c.files().size());
            for (GitHistoryReader.FileChange f : c.files()) {
                files.add(Map.of(
                    "path", f.path(),
                    "oldPath", f.oldPath() == null ? f.path() : f.oldPath(),
                    "changeType", f.changeType(),
                    "added", f.added(),
                    "deleted", f.deleted(),
                    "language", languageOf(f.path())));
            }
            Map<String, Object> row = new HashMap<>();
            row.put("sha", c.sha());
            row.put("shortSha", c.sha().length() >= 7 ? c.sha().substring(0, 7) : c.sha());
            row.put("message", c.message() == null ? "" : c.message());
            row.put("messageShort", c.messageShort());
            row.put("authorName", c.authorName() == null ? "" : c.authorName());
            row.put("authorEmail", c.authorEmail() == null ? "" : c.authorEmail().strip());
            row.put("timestamp", c.timestampMillis());
            row.put("bugFix", c.bugFix());
            row.put("merge", c.merge());
            row.put("filesChanged", c.filesChanged());
            row.put("additions", c.additions());
            row.put("deletions", c.deletions());
            row.put("parents", c.parents());
            row.put("files", files);
            // Read only because a later fix blamed it (ForensicsOrchestrator.missingIntroducers):
            // its author's other commits of that time weren't read, so it can't count towards a
            // bug rate. A normal read of the same commit later sets this back to false.
            row.put("outOfOrder", outOfOrder.contains(c.sha()));
            row.put("release", ReleaseClassifier.isRelease(c.message()));
            rows.add(row);
        }
        return rows;
    }

    static List<Map<String, Object>> bugLinkRows(List<BugIntroducerFinder.BugLink> links) {
        return links.stream().<Map<String, Object>>map(l -> Map.of(
            "introducer", l.introducerSha(),
            "fix", l.fixSha(),
            "files", l.files(),
            "lines", l.lines())).toList();
    }

    /** Files of the new, non-bulk commits: only their co-change counts can have changed. */
    static Set<String> coChangeCandidates(List<GitHistoryReader.CommitData> commits, int maxFiles) {
        Set<String> paths = new LinkedHashSet<>();
        for (GitHistoryReader.CommitData c : commits) {
            if (c.files().size() >= 2 && c.filesChanged() <= maxFiles && !ReleaseClassifier.isRelease(c.message())) {
                c.files().forEach(f -> paths.add(f.path()));
            }
        }
        return paths;
    }

    static <T> List<List<T>> batches(List<T> items) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += BATCH_SIZE) {
            out.add(items.subList(i, Math.min(items.size(), i + BATCH_SIZE)));
        }
        return out;
    }

    static String languageOf(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot < path.lastIndexOf('/')) return "Other";
        return switch (path.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "java" -> "Java";
            case "kt", "kts" -> "Kotlin";
            case "py" -> "Python";
            case "js", "jsx", "mjs", "cjs" -> "JavaScript";
            case "ts", "tsx" -> "TypeScript";
            case "go" -> "Go";
            case "rs" -> "Rust";
            case "rb" -> "Ruby";
            case "cs" -> "C#";
            case "c", "h" -> "C";
            case "cc", "cpp", "hpp", "cxx" -> "C++";
            case "php" -> "PHP";
            case "swift" -> "Swift";
            case "scala" -> "Scala";
            default -> "Other";
        };
    }
}
