package ai.gitoracle.forensics.service;

import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class BugIntroducerFinderTest {

    private final GitHistoryReader reader = new GitHistoryReader();
    private final BugIntroducerFinder finder = new BugIntroducerFinder(100, 10, Duration.ofSeconds(30));

    @Test
    void tracesAFixBackToTheCommitThatWroteTheLinesItChanged(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("cart.py", "def total(items):\n    s = 0\n    for i in range(len(items)):\n        s += items[i]\n    return s\n")
                .commit("Add cart total");
            RevCommit bug = repo.write("cart.py", "def total(items):\n    s = 0\n    for i in range(len(items) - 1):\n        s += items[i]\n    return s\n")
                .commit("Refactor the loop", "Bob", "bob@example.com");
            repo.write("readme.md", "docs\n").commit("Write docs");
            RevCommit fix = repo.write("cart.py", "def total(items):\n    s = 0\n    for i in range(len(items)):\n        s += items[i]\n    return s\n")
                .commit("fix: total skipped the last item");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            List<BugIntroducerFinder.BugLink> links = finder.find(repo.git, history.commits(), history.shallowBoundary());

            assertThat(links).containsExactly(new BugIntroducerFinder.BugLink(bug.name(), fix.name(), List.of("cart.py"), 1));
        }
    }

    @Test
    void aFixThatOnlyAddsLinesHasNothingToBlame(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("a.py", "def f(x):\n    return x.y\n").commit("Add f");
            repo.write("a.py", "def f(x):\n    if x is None:\n        return None\n    return x.y\n").commit("Fix NPE in f");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            assertThat(finder.find(repo.git, history.commits(), history.shallowBoundary())).isEmpty();
        }
    }

    @Test
    void linesBlamedOnTheShallowBoundaryAreDropped(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            RevCommit base = repo.write("a.py", "value = compute(1)\n").commit("Add a");
            repo.write("a.py", "value = compute(2)\n").commit("fix: wrong constant");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            // Pretend the clone stopped at `base`: it may only be the oldest commit we have, not the author.
            assertThat(finder.find(repo.git, history.commits(), Set.of(base.name()))).isEmpty();
        }
    }

    @Test
    void largeFixCommitsAndTheFixCapAreRespected(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("a.py", "a = 1\n").write("b.py", "b = 1\n").commit("Add");
            repo.write("a.py", "a = 2\n").write("b.py", "b = 2\n").commit("fix: both values");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            assertThat(new BugIntroducerFinder(100, 1, Duration.ofSeconds(30))
                .find(repo.git, history.commits(), Set.of())).isEmpty();          // 2 files > max-files-per-fix
            assertThat(new BugIntroducerFinder(0, 10, Duration.ofSeconds(30))
                .find(repo.git, history.commits(), Set.of())).isEmpty();          // no fix commits allowed
            assertThat(finder.find(repo.git, history.commits(), Set.of()))
                .singleElement().satisfies(l -> assertThat(l.files()).containsExactly("a.py", "b.py"));
        }
    }

    @Test
    void onlySourceFilesAreTraced() {
        for (String path : List.of("src/cart.py", "requests/models.py", "app/src/main/java/a/Cart.java", "web/src/cart.tsx", "Makefile", "src/main/java/a/Commit.java", "src/main/java/a/Latest.java", "src/Contest.kt")) {
            assertThat(BugIntroducerFinder.isTraceable(path)).as(path).isTrue();
        }
        for (String path : List.of("README.md", "docs/user/advanced.rst", "HISTORY.md", "CHANGELOG", "package-lock.json",
                "tests/test_requests.py", "src/test/java/a/CartTest.java", "web/src/cart.test.ts", "pkg/cart_test.go", "test_utils.py")) {
            assertThat(BugIntroducerFinder.isTraceable(path)).as(path).isFalse();
        }
    }

    @Test
    void docsFixesYieldNoLinks(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("README.md", "Teh docs\n").commit("Add readme");
            repo.write("README.md", "The docs\n").commit("fix typo in readme");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);
            assertThat(finder.find(repo.git, history.commits(), history.shallowBoundary())).isEmpty();
        }
    }
}
