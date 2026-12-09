package ai.gitoracle.forensics.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class Neo4jGraphServiceTest {

    private static GitHistoryReader.CommitData commit(String sha, String email, int filesChanged, String... paths) {
        List<GitHistoryReader.FileChange> files = java.util.Arrays.stream(paths)
            .map(p -> new GitHistoryReader.FileChange(p, p, "MODIFY", 1, 1)).toList();
        return new GitHistoryReader.CommitData(sha, List.of("p" + sha), "Ada", email, 1_700_000_000_000L,
            "fix: thing\n\nbody", true, false, false, filesChanged, 1, 1, files);
    }

    @Test
    void commitRowsCarryEverythingTheCypherReads() {
        Map<String, Object> row = Neo4jGraphService.commitRows(List.of(commit("abcdef0123", null, 1, "src/A.java")), java.util.Set.of("abcdef0123")).get(0);

        assertThat(row).containsEntry("shortSha", "abcdef0").containsEntry("messageShort", "fix: thing")
            .containsEntry("authorEmail", "").containsEntry("timestamp", 1_700_000_000_000L)
            .containsEntry("bugFix", true).containsEntry("parents", List.of("pabcdef0123"))
            .containsEntry("outOfOrder", true);
        assertThat((List<?>) row.get("files")).singleElement()
            .isEqualTo(Map.of("path", "src/A.java", "oldPath", "src/A.java", "changeType", "MODIFY", "added", 1, "deleted", 1, "language", "Java"));
    }

    @Test
    void coChangeIgnoresSingleFileAndBulkCommits() {
        var commits = List.of(
            commit("1", "a@x", 2, "a.py", "b.py"),
            commit("2", "a@x", 1, "c.py"),
            commit("3", "a@x", 31, "d.py", "e.py"));

        assertThat(Neo4jGraphService.coChangeCandidates(commits, 30)).containsExactly("a.py", "b.py");
    }

    @Test
    void batchesSplitAtTheBatchSize() {
        List<Integer> items = IntStream.range(0, Neo4jGraphService.BATCH_SIZE * 2 + 1).boxed().toList();
        assertThat(Neo4jGraphService.batches(items)).extracting(List::size)
            .containsExactly(Neo4jGraphService.BATCH_SIZE, Neo4jGraphService.BATCH_SIZE, 1);
        assertThat(Neo4jGraphService.batches(List.of())).isEmpty();
    }

    @Test
    void languageComesFromTheExtension() {
        assertThat(Neo4jGraphService.languageOf("src/app.tsx")).isEqualTo("TypeScript");
        assertThat(Neo4jGraphService.languageOf("Makefile")).isEqualTo("Other");
        assertThat(Neo4jGraphService.languageOf("dir.v2/README")).isEqualTo("Other");
    }

    @Test
    void theSchemaReplacesTheShaOnlyCommitConstraint() {
        assertThat(Neo4jGraphService.SCHEMA.get(0)).isEqualTo("DROP CONSTRAINT constraint_commit_sha IF EXISTS");
        assertThat(Neo4jGraphService.SCHEMA).anyMatch(s -> s.contains("REQUIRE (c.repo, c.sha) IS UNIQUE"));
    }
}
