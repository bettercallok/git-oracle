package ai.gitoracle.forensics.service;

import ai.gitoracle.core.security.RepoRefValidator;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Clones a repository and reads its history with JGit.
 *
 * <p>Replaces {@code JGitService}, which shelled out to {@code git log --name-status} and kept
 * only each commit's SHA, author, subject and file names, cloned whatever URL arrived on the
 * event (no validation), ignored the job's branch, and never deleted its temporary clone. This
 * reads timestamps, parents and per-file line counts as well, validates the URL and branch the
 * same way every other git-invoking service does, and deletes the clone when the caller closes
 * the {@link Checkout}.
 */
@Service
public class GitHistoryReader {

    private static final Logger logger = LoggerFactory.getLogger(GitHistoryReader.class);

    /** Commits touching more files than this are bulk changes (imports, formatting): file edges are capped. */
    static final int MAX_FILES_RECORDED = 500;

    public record FileChange(String path, String oldPath, String changeType, int added, int deleted) {}

    /**
     * One commit. {@code boundary} marks the oldest commits of a shallow clone, whose parents
     * were not fetched: they carry no parents and no file changes, because diffing them against
     * nothing would make every file in the repository look newly added by them.
     */
    public record CommitData(String sha, List<String> parents, String authorName, String authorEmail,
                             long timestampMillis, String message, boolean bugFix, boolean merge,
                             boolean boundary, int filesChanged, int additions, int deletions,
                             List<FileChange> files) {

        public String messageShort() {
            if (message == null) return "";
            int newline = message.indexOf('\n');
            return (newline < 0 ? message : message.substring(0, newline)).strip();
        }
    }

    /**
     * What one read found. {@code incremental} is true when the walk stopped at the last
     * ingested commit; false when that commit was unknown or absent (first ingest, a
     * force-push, or a gap wider than the clone depth) and everything in the clone was read.
     */
    public record History(String branch, String headSha, List<CommitData> commits,
                          Set<String> shallowBoundary, boolean incremental, Set<String> outOfOrder) {

        public History(String branch, String headSha, List<CommitData> commits,
                       Set<String> shallowBoundary, boolean incremental) {
            this(branch, headSha, commits, shallowBoundary, incremental, Set.of());
        }

        /**
         * This history plus older commits read separately ({@link #readCommits}); they are
         * marked {@code outOfOrder} so their children already in the graph get linked to them.
         */
        public History withOlder(List<CommitData> older) {
            if (older.isEmpty()) return this;
            List<CommitData> all = new ArrayList<>(commits);
            all.addAll(older);
            Set<String> marked = new HashSet<>(outOfOrder);
            older.forEach(c -> marked.add(c.sha()));
            return new History(branch, headSha, all, shallowBoundary, incremental, marked);
        }
    }

    /** A temporary clone. Closing it deletes the directory. */
    public static final class Checkout implements AutoCloseable {
        private final Git git;
        private final Path dir;

        Checkout(Git git, Path dir) {
            this.git = git;
            this.dir = dir;
        }

        public Git git() {
            return git;
        }

        public Path dir() {
            return dir;
        }

        @Override
        public void close() {
            git.close();
            deleteRecursively(dir);
        }
    }

    /**
     * Shallow-clones {@code repoUrl} at {@code branch} (null = the default branch).
     *
     * @throws RepoRefValidator.InvalidRepoRefException if the URL or branch is not acceptable
     * @throws IOException if the clone fails; the temporary directory is already removed
     */
    public Checkout clone(String repoUrl, String branch, int depth) throws IOException {
        String url = RepoRefValidator.validateRepoUrl(repoUrl);
        String validBranch = RepoRefValidator.validateBranch(branch);
        Path dir = Files.createTempDirectory("gitoracle-forensics-");
        try {
            logger.info("Cloning {} (branch {}, depth {}) into {}", url,
                validBranch == null ? "<default>" : validBranch, depth, dir);
            var command = Git.cloneRepository().setURI(url).setDirectory(dir.toFile()).setDepth(depth);
            if (validBranch != null) {
                command.setBranch(validBranch);
            }
            return new Checkout(command.call(), dir);
        } catch (Exception e) {
            deleteRecursively(dir);
            throw new IOException("Clone of " + url + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Reads history from HEAD back to {@code stopAtSha} (exclusive), or the whole clone when
     * that commit is null or not in it. Newest first, at most {@code maxCommits}.
     */
    public History readHistory(Git git, String stopAtSha, int maxCommits) throws IOException {
        Repository repo = git.getRepository();
        ObjectId head = repo.resolve("HEAD");
        String branch = repo.getBranch();
        if (head == null) {
            return new History(branch, null, List.of(), Set.of(), false);
        }
        Set<String> shallow = shallowCommits(repo);

        List<CommitData> commits = new ArrayList<>();
        boolean incremental = false;
        try (RevWalk walk = new RevWalk(repo);
             DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            diff.setRepository(repo);
            diff.setDiffComparator(RawTextComparator.DEFAULT);
            diff.setDetectRenames(true);

            walk.sort(RevSort.TOPO);
            walk.sort(RevSort.COMMIT_TIME_DESC, true);
            walk.markStart(walk.parseCommit(head));
            ObjectId stopAt = stopAtSha == null ? null : ObjectId.fromString(stopAtSha);
            if (stopAt != null && repo.getObjectDatabase().has(stopAt) && !stopAt.equals(head)) {
                walk.markUninteresting(walk.parseCommit(stopAt));
                incremental = true;
            } else if (stopAt != null && stopAt.equals(head)) {
                return new History(branch, head.name(), List.of(), shallow, true);
            }

            for (RevCommit commit : walk) {
                if (commits.size() >= maxCommits) {
                    break;
                }
                commits.add(toCommitData(walk, diff, commit, shallow.contains(commit.name())));
            }
        }
        return new History(branch, head.name(), commits, shallow, incremental);
    }

    /**
     * The given commits, read the same way as {@link #readHistory}. Used for bug-introducing
     * commits older than what the walk read (it stops at {@code max-commits-per-ingest}, and the
     * blame behind a fix can reach further back into the clone): without their own nodes, their
     * {@code BUG_FIXED_BY} links had nothing to attach to and were silently dropped.
     */
    public List<CommitData> readCommits(Git git, java.util.Collection<String> shas) throws IOException {
        Repository repo = git.getRepository();
        Set<String> shallow = shallowCommits(repo);
        List<CommitData> commits = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo);
             DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            diff.setRepository(repo);
            diff.setDiffComparator(RawTextComparator.DEFAULT);
            diff.setDetectRenames(true);
            for (String sha : shas) {
                ObjectId id = ObjectId.fromString(sha);
                if (repo.getObjectDatabase().has(id)) {
                    commits.add(toCommitData(walk, diff, walk.parseCommit(id), shallow.contains(sha)));
                }
            }
        }
        return commits;
    }

    private CommitData toCommitData(RevWalk walk, DiffFormatter diff, RevCommit commit, boolean boundary)
            throws IOException {
        String message = commit.getFullMessage();
        boolean merge = commit.getParentCount() > 1;
        List<String> parents = new ArrayList<>();
        if (!boundary) {
            for (RevCommit parent : commit.getParents()) {
                parents.add(parent.name());
            }
        }

        List<FileChange> files = new ArrayList<>();
        int filesChanged = 0;
        int additions = 0;
        int deletions = 0;
        // Merges carry no file changes of their own (as `git log` shows them), and a shallow
        // boundary has no parent to diff against.
        if (!merge && !boundary) {
            RevCommit parent = commit.getParentCount() == 1 ? walk.parseCommit(commit.getParent(0)) : null;
            List<DiffEntry> entries = diff.scan(parent == null ? null : parent.getTree(), commit.getTree());
            filesChanged = entries.size();
            for (DiffEntry entry : entries) {
                int added = 0;
                int deleted = 0;
                for (Edit edit : diff.toFileHeader(entry).toEditList()) {
                    added += edit.getLengthB();
                    deleted += edit.getLengthA();
                }
                additions += added;
                deletions += deleted;
                if (files.size() < MAX_FILES_RECORDED) {
                    String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE ? entry.getOldPath() : entry.getNewPath();
                    String oldPath = entry.getChangeType() == DiffEntry.ChangeType.ADD ? null : entry.getOldPath();
                    files.add(new FileChange(path, oldPath, entry.getChangeType().name(), added, deleted));
                }
            }
        }

        return new CommitData(
            commit.name(), parents,
            commit.getAuthorIdent().getName(), commit.getAuthorIdent().getEmailAddress(),
            commit.getCommitTime() * 1000L, message, !merge && BugFixClassifier.isBugFix(message),
            merge, boundary, filesChanged, additions, deletions, files);
    }

    /** The SHAs in {@code .git/shallow}: the commits whose parents this clone does not have. */
    static Set<String> shallowCommits(Repository repo) throws IOException {
        File file = new File(repo.getDirectory(), "shallow");
        if (!file.isFile()) {
            return Set.of();
        }
        Set<String> shas = new HashSet<>();
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.US_ASCII)) {
            if (!line.isBlank()) shas.add(line.strip());
        }
        return shas;
    }

    static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        // Files.walk does not follow symbolic links, so a link inside the clone is removed, not its target.
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    logger.warn("Could not delete {}: {}", path, e.getMessage());
                }
            });
        } catch (IOException e) {
            logger.warn("Could not remove temporary clone {}: {}", dir, e.getMessage());
        }
    }
}
