package ai.gitoracle.forensics.service;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.TimeZone;

/** A real git repository in a temporary directory, with commits at increasing, fixed times. */
final class TestRepo implements AutoCloseable {

    final Git git;
    final Path dir;
    private long clock = Instant.parse("2026-01-01T00:00:00Z").getEpochSecond();

    TestRepo(Path dir) throws Exception {
        this.dir = dir;
        this.git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call();
    }

    TestRepo write(String path, String content) throws Exception {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        git.add().addFilepattern(path).call();
        return this;
    }

    RevCommit commit(String message, String author, String email) throws Exception {
        clock += 3600;
        PersonIdent who = new PersonIdent(author, email, Date.from(Instant.ofEpochSecond(clock)), TimeZone.getTimeZone("UTC"));
        return git.commit().setMessage(message).setAuthor(who).setCommitter(who).call();
    }

    RevCommit commit(String message) throws Exception {
        return commit(message, "Ada", "ada@example.com");
    }

    @Override
    public void close() {
        git.close();
    }
}
