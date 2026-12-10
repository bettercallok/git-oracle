package ai.gitoracle.forensics.service;

import ai.gitoracle.forensics.controller.RiskController;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.data.neo4j.core.Neo4jClient;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the graph's real Cypher against a real Neo4j. Opt-in, because it needs one and it
 * <b>deletes everything in that database</b>: point it only at a throwaway instance, e.g.
 * <pre>
 * docker run -d --rm --name gitoracle-neo4j-test -p 127.0.0.1:17687:7687 \
 *   -e NEO4J_AUTH=neo4j/testpassword123 neo4j:5.20-community
 * GITORACLE_NEO4J_TEST_URI=bolt://localhost:17687 GITORACLE_NEO4J_TEST_PASSWORD=testpassword123 \
 *   ./gradlew :git-forensics:test --tests '*Neo4jGraphIntegrationTest'
 * </pre>
 * The first test expects the database to start with the schema from before the
 * {@code (repo, sha)} change (main's init.cypher), as an existing deployment would.
 */
@EnabledIfEnvironmentVariable(named = "GITORACLE_NEO4J_TEST_URI", matches = ".+")
class Neo4jGraphIntegrationTest {

    private static final String REPO = "owner/shop";
    private static Driver driver;
    private static Neo4jClient client;

    private final GitHistoryReader reader = new GitHistoryReader();
    private final BugIntroducerFinder finder = new BugIntroducerFinder(100, 10, Duration.ofSeconds(30));

    @BeforeAll
    static void connect() {
        driver = GraphDatabase.driver(System.getenv("GITORACLE_NEO4J_TEST_URI"),
            AuthTokens.basic("neo4j", System.getenv().getOrDefault("GITORACLE_NEO4J_TEST_PASSWORD", "testpassword123")));
        client = Neo4jClient.create(driver);
    }

    @AfterAll
    static void disconnect() {
        driver.close();
    }

    @BeforeEach
    void emptyTheGraph() {
        client.query("MATCH (n) DETACH DELETE n").run();
    }

    private long count(String cypher) {
        return client.query(cypher).fetchAs(Long.class).one().orElseThrow();
    }

    /** cart.py gets a bug from Bob, then a fix; cart.py and prices.py are committed together twice. */
    private TestRepo shop(Path dir) throws Exception {
        TestRepo repo = new TestRepo(dir);
        repo.write("cart.py", "def total(items):\n    return sum(items[:len(items)])\n")
            .write("prices.py", "VAT = 0.2\n").commit("Add cart");
        repo.write("cart.py", "def total(items):\n    return sum(items[:len(items) - 1])\n")
            .write("prices.py", "VAT = 0.21\n").commit("Tidy totals", "Bob", "bob@example.com");
        repo.write("cart.py", "def total(items):\n    return sum(items[:len(items)])\n")
            .commit("fix: total dropped the last item");
        return repo;
    }

    @Test
    void ingestsMigratesOldSchemaAndIsSafeToRepeat(@TempDir Path dir) throws Exception {
        // A commit node written by the old code, under the old schema.
        client.query("CREATE (:Commit {sha: 'old', repo: 'owner/legacy', isBugFix: true})").run();

        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        try (TestRepo repo = shop(dir)) {
            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            List<BugIntroducerFinder.BugLink> links = finder.find(repo.git, history.commits(), history.shallowBoundary());
            assertThat(links).hasSize(1);

            graph.ingest(REPO, history, links);

            // Schema: the SHA-only constraint is gone, (repo, sha) replaces it, old property renamed.
            List<String> constraints = client.query("SHOW CONSTRAINTS YIELD name RETURN name").fetchAs(String.class).all().stream().toList();
            assertThat(constraints).contains("constraint_commit_repo_sha", "constraint_branch_unique")
                .doesNotContain("constraint_commit_sha");
            assertThat(count("MATCH (c:Commit {sha: 'old'}) WHERE c.is_bug_fix = true AND c.isBugFix IS NULL RETURN count(c)")).isEqualTo(1);

            // Commits, timestamps, parents, authors, files with line counts.
            assertThat(count("MATCH (c:Commit {repo: 'owner/shop'}) WHERE c.timestamp IS NOT NULL RETURN count(c)")).isEqualTo(3);
            assertThat(count("MATCH (:Commit {repo: 'owner/shop'})-[:PARENT_OF]->(:Commit {repo: 'owner/shop'}) RETURN count(*)")).isEqualTo(2);
            assertThat(count("MATCH (:Developer {email: 'bob@example.com'})-[:AUTHORED]->(c:Commit) RETURN count(c)")).isEqualTo(1);
            assertThat(count("MATCH (:Commit)-[m:MODIFIED]->(:File {path: 'cart.py', language: 'Python'}) WHERE m.added = 1 AND m.deleted = 1 RETURN count(m)")).isEqualTo(2);

            // SZZ link, co-change (cart.py + prices.py together twice), cursor.
            assertThat(count("MATCH (i:Commit)-[r:BUG_FIXED_BY]->(f:Commit) WHERE i.message_short = 'Tidy totals' AND r.files = ['cart.py'] RETURN count(r)")).isEqualTo(1);
            assertThat(client.query("MATCH (:File {path: 'cart.py'})-[r:CO_CHANGED_WITH]-(:File {path: 'prices.py'}) RETURN r.count AS n")
                .fetchAs(Long.class).all()).containsExactly(2L);
            assertThat(graph.lastIngestedSha(REPO, "main")).contains(history.headSha());

            // Doing it all again changes nothing: MERGEs, and co-change is recomputed, not incremented.
            graph.ingest(REPO, history, links);
            assertThat(count("MATCH (c:Commit {repo: 'owner/shop'}) RETURN count(c)")).isEqualTo(3);
            assertThat(count("MATCH ()-[r:BUG_FIXED_BY]->() RETURN count(r)")).isEqualTo(1);
            assertThat(count("MATCH ()-[r:MODIFIED]->() RETURN count(r)")).isEqualTo(5);
            assertThat(count("MATCH ()-[r:CO_CHANGED_WITH]-() RETURN count(DISTINCT r)")).isEqualTo(1);
            assertThat(count("MATCH (:File {path: 'cart.py'})-[r:CO_CHANGED_WITH]-() RETURN max(r.count)")).isEqualTo(2);

            // A fork with the same SHAs gets its own nodes instead of taking over these.
            graph.ingest("someone/shop-fork", history, links);
            assertThat(count("MATCH (c:Commit {sha: '" + history.headSha() + "'}) RETURN count(c)")).isEqualTo(2);
            assertThat(count("MATCH (c:Commit {repo: 'owner/shop'})-[:MODIFIED]->(f:File) WHERE f.repo <> 'owner/shop' RETURN count(f)")).isZero();
        }
    }

    @Test
    void anIncrementalIngestAddsOnlyNewCommits(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        try (TestRepo repo = shop(dir)) {
            GitHistoryReader.History first = reader.readHistory(repo.git, null, 100);
            graph.ingest(REPO, first, List.of());

            RevCommit next = repo.write("prices.py", "VAT = 0.2\n").write("cart.py", "def total(items):\n    return sum(items)\n")
                .commit("Simplify");
            GitHistoryReader.History second = reader.readHistory(repo.git, graph.lastIngestedSha(REPO, "main").orElseThrow(), 100);
            assertThat(second.incremental()).isTrue();
            assertThat(second.commits()).extracting(GitHistoryReader.CommitData::sha).containsExactly(next.name());

            graph.ingest(REPO, second, List.of());
            assertThat(count("MATCH (c:Commit {repo: 'owner/shop'}) RETURN count(c)")).isEqualTo(4);
            assertThat(count("MATCH (:Commit {sha: '" + first.headSha() + "'})-[:PARENT_OF]->(:Commit {sha: '" + next.name() + "'}) RETURN count(*)")).isEqualTo(1);
            // The new commit is the third time the two files go together.
            assertThat(count("MATCH (:File {path: 'cart.py'})-[r:CO_CHANGED_WITH]-(:File {path: 'prices.py'}) RETURN r.count")).isEqualTo(3);
            assertThat(graph.lastIngestedSha(REPO, "main")).contains(next.name());
            assertThat(graph.lastIngestedSha(REPO, "other-branch")).isEmpty();
        }
    }

    /**
     * Found by ingesting psf/requests: blame behind a fix reaches past the walk's commit cap, and
     * 44 of 144 links were silently dropped because their introducer had no node. Parents past the
     * cap also became empty placeholder commits.
     */
    @Test
    void introducersOlderThanTheCommitCapAreAddedAndNoPlaceholdersAppear(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        try (TestRepo repo = shop(dir)) {
            repo.write("readme.md", "docs\n").commit("Docs");
            // Read only the newest 2 commits ("Docs" and the fix): "Tidy totals", the bug, is older.
            GitHistoryReader.History capped = reader.readHistory(repo.git, null, 2);
            List<BugIntroducerFinder.BugLink> links = finder.find(repo.git, capped.commits(), capped.shallowBoundary());
            assertThat(links).hasSize(1);
            String introducer = links.get(0).introducerSha();
            assertThat(capped.commits()).noneMatch(c -> c.sha().equals(introducer));

            assertThat(graph.existingShas(REPO, List.of(introducer))).isEmpty();
            GitHistoryReader.History full = capped.withOlder(reader.readCommits(repo.git, List.of(introducer)));
            graph.ingest(REPO, full, links);

            assertThat(count("MATCH ()-[r:BUG_FIXED_BY]->() RETURN count(r)")).isEqualTo(1);
            assertThat(count("MATCH (:Developer {email: 'bob@example.com'})-[:AUTHORED]->(c:Commit {sha: '" + introducer + "'}) " +
                "WHERE c.timestamp IS NOT NULL RETURN count(c)")).isEqualTo(1);
            assertThat(count("MATCH (c:Commit) WHERE c.timestamp IS NULL RETURN count(c)")).isZero();
            // The introducer's child (the fix) is linked to it even though it was written later.
            assertThat(count("MATCH (:Commit {sha: '" + introducer + "'})-[:PARENT_OF]->(c:Commit {message_short: 'fix: total dropped the last item'}) " +
                "RETURN count(c)")).isEqualTo(1);
            assertThat(graph.existingShas(REPO, List.of(introducer, "f".repeat(40)))).containsExactly(introducer);
            assertThat(count("MATCH (c:Commit {sha: '" + introducer + "'}) WHERE c.out_of_order = true RETURN count(c)")).isEqualTo(1);

            // A later normal read of the same commit clears the flag.
            graph.ingest(REPO, reader.readHistory(repo.git, null, 100), links);
            assertThat(count("MATCH (c:Commit) WHERE c.out_of_order = true RETURN count(c)")).isZero();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void graphContextOffersTheCommitsThatTouchedTheErrorsFilesNoNewerThanTheJob(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        GraphContextService context = new GraphContextService(client);
        String bugSha;
        String jobSha;
        try (TestRepo repo = shop(dir)) {
            bugSha = repo.git.log().setMaxCount(2).call().iterator().next().getParent(0).name();   // "Tidy totals"
            repo.write("readme.md", "docs\n").commit("Docs");
            jobSha = repo.git.getRepository().resolve("HEAD").name();
            repo.write("cart.py", "def total(items):\n    return sum(items)\n").commit("Later change, not in the job's code");
            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            graph.ingest(REPO, history, finder.find(repo.git, history.commits(), history.shallowBoundary()));
        }

        Map<String, Object> answer = context.context(REPO, List.of("cart.py", "not/in/graph.py"), jobSha, 10);

        assertThat(answer).containsEntry("headInGraph", true)
            .containsEntry("matchedFiles", List.of("cart.py"))
            .containsEntry("unmatchedFiles", List.of("not/in/graph.py"));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) answer.get("candidates");
        // The three commits that touched cart.py up to the job's commit; the later one is excluded.
        assertThat(candidates).extracting(c -> c.get("message"))
            .containsExactlyInAnyOrder("fix: total dropped the last item", "Tidy totals", "Add cart")
            .doesNotContain("Later change, not in the job's code");
        Map<String, Object> bug = candidates.stream().filter(c -> c.get("sha").equals(bugSha)).findFirst().orElseThrow();
        assertThat(bug).containsEntry("touchedFiles", List.of("cart.py")).containsEntry("linesChanged", 2L);
        assertThat((List<String>) bug.get("reasons")).contains("touched cart.py");

        assertThat((List<Map<String, Object>>) answer.get("fileHistory")).singleElement()
            .satisfies(f -> assertThat(f).containsEntry("file", "cart.py").containsEntry("bugsTracedHere", 1L));
        // two 2-file commits changed cart.py and prices.py together: strength 1 + 1
        assertThat((List<Map<String, Object>>) answer.get("coChanged")).singleElement()
            .satisfies(c -> assertThat(c).containsEntry("changesWith", "prices.py").containsEntry("count", 2L)
                .containsEntry("strength", 2.0));

        // The earlier fix to cart.py, for the fixer to see how bugs here get fixed.
        assertThat((List<Map<String, Object>>) answer.get("pastFixes")).singleElement()
            .satisfies(f -> assertThat(f).containsEntry("file", "cart.py")
                .containsEntry("message", "fix: total dropped the last item").containsEntry("pathThen", "cart.py"));

        // No files to go on: the newest commits up to the job's commit, merges and empty commits left out.
        Map<String, Object> noFiles = context.context(REPO, List.of(), jobSha, 2);
        assertThat((List<Map<String, Object>>) noFiles.get("candidates")).extracting(c -> c.get("message"))
            .containsExactly("Docs", "fix: total dropped the last item");
        assertThat(noFiles).containsEntry("coChanged", List.of()).containsEntry("pastFixes", List.of());

        // A commit the graph doesn't know doesn't limit anything.
        assertThat(context.context(REPO, List.of("cart.py"), "e".repeat(40), 10)).containsEntry("headInGraph", false);
    }

    /**
     * Found by the golden eval: every case is a branch of one repository, and case5 was offered
     * the other cases' bug commits (sibling branches, older than its HEAD) and picked one.
     */
    @Test
    @SuppressWarnings("unchecked")
    void candidatesComeOnlyFromTheJobsHistoryNotOtherBranches(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        GraphContextService context = new GraphContextService(client);
        String jobHead;
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("cart.py", "a = 1\n").commit("Base");
            repo.git.branchCreate().setName("other").call();
            repo.git.checkout().setName("other").call();
            repo.write("cart.py", "a = 2\n").commit("Other branch's change");
            GitHistoryReader.History other = reader.readHistory(repo.git, null, 100);
            graph.ingest(REPO, other, List.of());

            repo.git.checkout().setName("main").call();
            jobHead = repo.write("cart.py", "a = 3\n").commit("Main's change").name();
            graph.ingest(REPO, reader.readHistory(repo.git, null, 100), List.of());
        }

        for (List<String> files : List.of(List.of("cart.py"), List.<String>of())) {
            List<Map<String, Object>> candidates = (List<Map<String, Object>>) context.context(REPO, files, jobHead, 10).get("candidates");
            assertThat(candidates).extracting(c -> c.get("message")).as("files %s", files)
                .containsExactlyInAnyOrder("Main's change", "Base");
        }
    }

    /**
     * Found by running the investigator's graph-context on psf/requests: after requests/ moved to
     * src/requests/, commits that changed a file under its old path were never offered.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aMovedFilesEarlierHistoryStillCounts(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        GraphContextService context = new GraphContextService(client);
        String bugSha;
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("lib/cart.py", "def total(xs):\n    return sum(xs)\n").commit("Add cart");
            bugSha = repo.write("lib/cart.py", "def total(xs):\n    return sum(xs[:-1])\n").commit("Tidy totals").name();
            repo.git.rm().addFilepattern("lib/cart.py").call();
            repo.write("src/lib/cart.py", "def total(xs):\n    return sum(xs[:-1])\n").commit("Move into src/");
            repo.write("src/lib/cart.py", "def total(xs):\n    return sum(xs)\n").commit("fix: total dropped the last item");
            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            graph.ingest(REPO, history, finder.find(repo.git, history.commits(), history.shallowBoundary()));
        }
        assertThat(count("MATCH (:File {path: 'src/lib/cart.py'})-[:RENAMED_FROM]->(:File {path: 'lib/cart.py'}) RETURN count(*)")).isEqualTo(1);

        Map<String, Object> answer = context.context(REPO, List.of("src/lib/cart.py"), null, 10);
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) answer.get("candidates");
        assertThat(candidates).extracting(c -> c.get("message")).contains("Tidy totals", "Add cart", "Move into src/");
        assertThat(candidates.stream().filter(c -> c.get("sha").equals(bugSha)).findFirst().orElseThrow())
            .containsEntry("touchedFiles", List.of("src/lib/cart.py"));
        // the fix after the move is a past fix of the file; the bug traced to lines written under
        // the old name counts for the file
        assertThat((List<Map<String, Object>>) answer.get("fileHistory")).singleElement()
            .satisfies(f -> assertThat(f).containsEntry("bugsTracedHere", 1L).containsEntry("commits", 4L));
    }

    @Test
    void aBranchIngestedByAnOlderVersionIsReadInFullAgain() {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        client.query("CREATE (:Branch {repo: 'owner/shop', name: 'main', last_sha: 'abc'})").run();
        assertThat(graph.lastIngestedSha(REPO, "main")).isEmpty();

        client.query("MATCH (b:Branch) SET b.graph_version = " + Neo4jGraphService.GRAPH_VERSION).run();
        assertThat(graph.lastIngestedSha(REPO, "main")).contains("abc");
    }

    private static ai.gitoracle.core.kafka.event.JobOutcomeEvent outcome(java.util.UUID job, java.util.UUID tenant, String state,
                                                                         String pr, String root, long at) {
        return ai.gitoracle.core.kafka.event.JobOutcomeEvent.builder().jobId(job).tenantId(tenant)
            .repoUrl("https://github.com/owner/shop").errorId("err").state(state).reason(state + " reason")
            .rootCommit(root).prUrl(pr).changedAtMillis(at)
            .patch("--- a/cart.py\n+++ b/cart.py\n@@ -1 +1 @@\n-x\n+y\n").build();
    }

    /** Phase 3: what each job blamed and changed, and how it ended, for later jobs to see. */
    @Test
    @SuppressWarnings("unchecked")
    void jobOutcomesAreRecordedPerAttemptAndShownOnlyToTheirTenant(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        OutcomeGraphService outcomes = new OutcomeGraphService(client, graph);
        GraphContextService context = new GraphContextService(client);
        String bugSha;
        try (TestRepo repo = shop(dir)) {
            bugSha = repo.git.log().setMaxCount(2).call().iterator().next().getParent(0).name();
            graph.ingest(REPO, reader.readHistory(repo.git, null, 100), List.of());
        }
        java.util.UUID tenant = java.util.UUID.randomUUID();
        java.util.UUID other = java.util.UUID.randomUUID();
        java.util.UUID job = java.util.UUID.randomUUID();
        String pr1 = "https://github.com/owner/shop/pull/1";
        String pr2 = "https://github.com/owner/shop/pull/2";

        assertThat(outcomes.record(outcome(job, tenant, "PR_OPENED", pr1, bugSha, 1_000))).isTrue();
        assertThat(outcomes.record(outcome(job, tenant, "PR_CLOSED", pr1, bugSha, 2_000))).isTrue();
        // a late, older event (another partition, or the reconciler racing the webhook) changes nothing
        assertThat(outcomes.record(outcome(job, tenant, "PR_OPENED", pr1, bugSha, 1_500))).isFalse();
        // regenerated: a new PR is a new attempt; the closed one keeps its state and patch
        assertThat(outcomes.record(outcome(job, tenant, "PR_MERGED", pr2, bugSha, 3_000))).isTrue();
        assertThat(outcomes.record(outcome(java.util.UUID.randomUUID(), other, "PR_MERGED", "https://github.com/owner/shop/pull/9", bugSha, 4_000))).isTrue();

        assertThat(count("MATCH (a:JobAttempt {job_id: '" + job + "'}) RETURN count(a)")).isEqualTo(2);
        assertThat(count("MATCH (a:JobAttempt {pr_url: '" + pr1 + "', state: 'PR_CLOSED'})-[:BLAMED]->(:Commit {sha: '" + bugSha + "'}) RETURN count(a)")).isEqualTo(1);
        assertThat(count("MATCH (:JobAttempt {pr_url: '" + pr1 + "'})-[:CHANGED]->(:File {path: 'cart.py'}) RETURN count(*)")).isEqualTo(1);

        List<Map<String, Object>> attempts = (List<Map<String, Object>>)
            context.context(tenant, REPO, List.of("cart.py"), null, 10).get("earlierAttempts");
        assertThat(attempts).extracting(a -> a.get("prUrl")).containsExactly(pr2, pr1);   // newest first; not the other tenant's
        assertThat(attempts.get(1)).containsEntry("state", "PR_CLOSED").containsEntry("blamedCommit", bugSha)
            .containsEntry("files", List.of("cart.py"));
        assertThat((String) attempts.get(1).get("patch")).contains("+y");
        // found through a blamed candidate too, with no files given
        assertThat((List<?>) context.context(tenant, REPO, List.of(), null, 10).get("earlierAttempts")).hasSize(2);
        assertThat((List<?>) context.context(java.util.UUID.randomUUID(), REPO, List.of("cart.py"), null, 10).get("earlierAttempts")).isEmpty();

        // unusable events are ignored
        assertThat(outcomes.record(ai.gitoracle.core.kafka.event.JobOutcomeEvent.builder().jobId(job).state("FAILED")
            .repoUrl("file:///etc").build())).isFalse();
    }

    @Test
    void releaseCommitsDontMakeFilesLookRelated(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("pkg/__init__.py", "v = 1\n").write("pyproject.toml", "v = 1\n").commit("Initial");
            repo.write("pkg/__init__.py", "v = 2\n").write("pyproject.toml", "v = 2\n").commit("v1.0.1");
            repo.write("pkg/__init__.py", "v = 3\n").write("pyproject.toml", "v = 3\n").commit("Release v1.0.2");
            graph.ingest(REPO, reader.readHistory(repo.git, null, 100), List.of());
        }
        // only "Initial" counts: once is below min-count 2
        assertThat(count("MATCH ()-[r:CO_CHANGED_WITH]-() RETURN count(r)")).isZero();
        assertThat(count("MATCH (c:Commit {is_release: true}) RETURN count(c)")).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theHeatmapRanksWhereBugsCameFromForAllowedReposOnly(@TempDir Path dir) throws Exception {
        Neo4jGraphService graph = new Neo4jGraphService(client, 30, 2);
        try (TestRepo repo = shop(dir)) {
            // Rates need RiskController.MIN_COMMITS_FOR_RATE (5) commits: give Bob and Ada 5 each.
            for (int i = 0; i < 4; i++) {
                repo.write("bob" + i + ".py", "b = " + i + "\n").commit("Bob work " + i, "Bob", "bob@example.com");
            }
            for (int i = 0; i < 3; i++) {
                repo.write("ada" + i + ".py", "a = " + i + "\n").commit("Ada work " + i);
            }
            repo.write("carol.py", "c = 1\n").commit("Carol's only commit", "Carol", "carol@example.com");
            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            graph.ingest(REPO, history, finder.find(repo.git, history.commits(), history.shallowBoundary()));
            graph.ingest("someone/private", history, finder.find(repo.git, history.commits(), history.shallowBoundary()));
        }

        RepoAllowList allowList = mock(RepoAllowList.class);
        when(allowList.repos("tenant")).thenReturn(List.of("owner/shop"));
        Map<String, Object> body = new RiskController(client, allowList).getRiskHeatmap("tenant").getBody();

        assertThat(body).isNotNull();
        assertThat((List<Object>) body.get("files")).containsExactly(
            Map.<String, Object>of("file", "cart.py", "repo", "owner/shop", "bugs", 1L, "heat", "low"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> developers = (List<Map<String, Object>>) body.get("developers");
        // Bob wrote the bug: 1 of his 5 commits. Ada wrote the fix and the first version: 0 of 5.
        // (The old query ranked by fix commits, which put Ada on top.) Carol, 1 commit, isn't rated.
        assertThat(developers).extracting(d -> d.get("name")).containsExactly("Bob", "Ada");
        assertThat(developers.get(0)).containsEntry("commits", 5L).containsEntry("bugRate", 0.2);
        assertThat(developers.get(1)).containsEntry("commits", 5L).containsEntry("bugRate", 0.0);
    }
}
