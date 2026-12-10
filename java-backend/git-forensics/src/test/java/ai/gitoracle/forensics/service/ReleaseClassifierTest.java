package ai.gitoracle.forensics.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReleaseClassifierTest {

    @ParameterizedTest
    @ValueSource(strings = {"v2.32.4", "2.31.0", "Release v2.32.4", "release 3.0", "Bump version to 1.2",
        "chore(release): 1.4.0", "Bump urllib3 from 1.26.5 to 2.0.0", "chore(deps): update lockfile",
        "Prepare release 2.0"})
    void releases(String message) {
        assertThat(ReleaseClassifier.isRelease(message)).as(message).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"fix: release the lock before retrying", "Add release notes link to README",
        "Refactor version parsing", "v2 API: add pagination", ""})
    void notReleases(String message) {
        assertThat(ReleaseClassifier.isRelease(message)).as(message).isFalse();
    }

    @org.junit.jupiter.api.Test
    void filesAreReadFromAPatchsHeaders() {
        String patch = "--- a/src/cart.py\n+++ b/src/cart.py\n@@ -1 +1 @@\n-x\n+y\n"
            + "--- a/old.py\n+++ /dev/null\n--- a/../../etc/passwd\n+++ b/../../etc/passwd\n";
        assertThat(RepoPaths.filesInPatch(patch, 10)).containsExactly("src/cart.py", "old.py");
        assertThat(RepoPaths.filesInPatch(null, 10)).isEmpty();
    }

    @org.junit.jupiter.api.Test
    void releaseCommitsDontCountForCoChange() {
        var files = List.of(new GitHistoryReader.FileChange("pyproject.toml", "pyproject.toml", "MODIFY", 1, 1),
            new GitHistoryReader.FileChange("src/__init__.py", "src/__init__.py", "MODIFY", 1, 1));
        var release = new GitHistoryReader.CommitData("a", List.of(), "A", "a@x", 0, "v2.32.4", false, false, false, 2, 2, 2, files);
        var feature = new GitHistoryReader.CommitData("b", List.of(), "A", "a@x", 0, "Add retries", false, false, false, 2, 2, 2, files);
        assertThat(Neo4jGraphService.coChangeCandidates(List.of(release), 30)).isEmpty();
        assertThat(Neo4jGraphService.coChangeCandidates(List.of(feature), 30)).hasSize(2);
        assertThat(Neo4jGraphService.commitRows(List.of(release), java.util.Set.of()).get(0)).containsEntry("release", true);
    }
}
