package ai.gitoracle.forensics.service;

import ai.gitoracle.core.security.RepoRefValidator;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitHistoryReaderTest {

    private final GitHistoryReader reader = new GitHistoryReader();

    @Test
    void readsTimestampsParentsAndLineCountsNewestFirst(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            RevCommit first = repo.write("src/a.py", "one\ntwo\nthree\n").commit("Add a");
            RevCommit second = repo.write("src/a.py", "one\nTWO\nthree\nfour\n")
                .write("src/b.py", "x\n").commit("fix: second line", "Bob", "bob@example.com");

            GitHistoryReader.History history = reader.readHistory(repo.git, null, 100);

            assertThat(history.branch()).isEqualTo("main");
            assertThat(history.headSha()).isEqualTo(second.name());
            assertThat(history.incremental()).isFalse();
            assertThat(history.commits()).extracting(GitHistoryReader.CommitData::sha).containsExactly(second.name(), first.name());

            GitHistoryReader.CommitData fix = history.commits().get(0);
            assertThat(fix.parents()).containsExactly(first.name());
            assertThat(fix.authorEmail()).isEqualTo("bob@example.com");
            assertThat(fix.bugFix()).isTrue();
            assertThat(fix.timestampMillis()).isEqualTo(second.getCommitTime() * 1000L);
            assertThat(fix.filesChanged()).isEqualTo(2);
            assertThat(fix.files()).extracting(GitHistoryReader.FileChange::path).containsExactlyInAnyOrder("src/a.py", "src/b.py");
            GitHistoryReader.FileChange a = fix.files().stream().filter(f -> f.path().equals("src/a.py")).findFirst().orElseThrow();
            assertThat(a.added()).isEqualTo(2);      // "TWO" and "four"
            assertThat(a.deleted()).isEqualTo(1);    // "two"
            assertThat(a.changeType()).isEqualTo("MODIFY");

            GitHistoryReader.CommitData root = history.commits().get(1);
            assertThat(root.parents()).isEmpty();
            assertThat(root.files()).singleElement().satisfies(f -> {
                assertThat(f.changeType()).isEqualTo("ADD");
                assertThat(f.added()).isEqualTo(3);
            });
        }
    }

    @Test
    void stopsAtTheLastIngestedCommit(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            RevCommit first = repo.write("a.txt", "1\n").commit("one");
            RevCommit second = repo.write("a.txt", "2\n").commit("two");
            RevCommit third = repo.write("a.txt", "3\n").commit("three");

            GitHistoryReader.History history = reader.readHistory(repo.git, second.name(), 100);
            assertThat(history.incremental()).isTrue();
            assertThat(history.commits()).extracting(GitHistoryReader.CommitData::sha).containsExactly(third.name());

            GitHistoryReader.History nothingNew = reader.readHistory(repo.git, third.name(), 100);
            assertThat(nothingNew.commits()).isEmpty();
            assertThat(nothingNew.incremental()).isTrue();

            // A cursor the clone doesn't have (force-push, or older than the clone depth): read everything.
            GitHistoryReader.History unknown = reader.readHistory(repo.git, "0123456789012345678901234567890123456789", 100);
            assertThat(unknown.incremental()).isFalse();
            assertThat(unknown.commits()).hasSize(3);
            assertThat(first).isNotNull();
        }
    }

    @Test
    void mergesCarryNoFileChangesAndAreNeverBugFixes(@TempDir Path dir) throws Exception {
        try (TestRepo repo = new TestRepo(dir)) {
            repo.write("a.txt", "1\n").commit("base");
            repo.git.branchCreate().setName("topic").call();
            repo.write("b.txt", "main\n").commit("main side");
            repo.git.checkout().setName("topic").call();
            RevCommit topic = repo.write("c.txt", "topic\n").commit("topic side");
            repo.git.checkout().setName("main").call();
            repo.git.merge().include(topic).setMessage("Merge fix branch").call();

            GitHistoryReader.CommitData merge = reader.readHistory(repo.git, null, 100).commits().get(0);
            assertThat(merge.merge()).isTrue();
            assertThat(merge.parents()).hasSize(2);
            assertThat(merge.files()).isEmpty();
            assertThat(merge.bugFix()).isFalse();
        }
    }

    @Test
    void aShallowCloneMarksItsOldestCommitAsABoundaryWithoutFiles(@TempDir Path origin, @TempDir Path clone) throws Exception {
        try (TestRepo repo = new TestRepo(origin)) {
            for (int i = 0; i < 5; i++) {
                repo.write("f" + i + ".txt", "v" + i + "\n").commit("commit " + i);
            }
        }
        try (Git shallow = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(clone.toFile()).setDepth(2).call()) {
            GitHistoryReader.History history = reader.readHistory(shallow, null, 100);

            assertThat(history.commits()).hasSize(2);
            assertThat(history.shallowBoundary()).hasSize(1);
            GitHistoryReader.CommitData oldest = history.commits().get(1);
            assertThat(oldest.boundary()).isTrue();
            assertThat(oldest.parents()).isEmpty();
            assertThat(oldest.files()).isEmpty();   // not "every file in the repository was added here"
            assertThat(history.commits().get(0).files()).hasSize(1);
        }
    }

    @Test
    void refusesUrlsAndBranchesOtherServicesRefuse() {
        assertThatThrownBy(() -> reader.clone("file:///etc", null, 10)).isInstanceOf(RepoRefValidator.InvalidRepoRefException.class);
        assertThatThrownBy(() -> reader.clone("ext::sh -c id", null, 10)).isInstanceOf(RepoRefValidator.InvalidRepoRefException.class);
        assertThatThrownBy(() -> reader.clone("https://github.com/o/r", "--upload-pack=x", 10))
            .isInstanceOf(RepoRefValidator.InvalidRepoRefException.class);
    }

    @Test
    void closingACheckoutDeletesTheClone(@TempDir Path dir) throws Exception {
        Path clone = Files.createDirectory(dir.resolve("clone"));
        Git git = Git.init().setDirectory(clone.toFile()).call();
        Files.writeString(clone.resolve("x.txt"), "x");

        new GitHistoryReader.Checkout(git, clone).close();

        assertThat(clone).doesNotExist();
        assertThat(List.of(dir.toFile().list())).isEmpty();
    }
}
