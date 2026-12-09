package ai.gitoracle.forensics.service;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.blame.BlameResult;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Finds the commits that introduced the bugs later fixed (the SZZ method).
 *
 * <p>For each bug-fixing commit, the lines it removed or rewrote are the lines that were wrong.
 * Blaming those lines in the fix's parent names the commit that last wrote each one: the commit
 * that introduced the bug. The result is a {@code BUG_FIXED_BY} link from that commit to the fix,
 * with the files and number of lines involved.
 *
 * <p>The risk heatmap used to count bug-<em>fixing</em> commits per file and per developer,
 * which ranked files by where fixes landed and made the people who fix the most bugs look like
 * the ones who cause them. These links count where bugs came from instead.
 *
 * <p>Known limits, kept on purpose: a fix that only adds lines (a missing null check) has no
 * removed lines to blame and yields nothing; blank and one-character lines ({@code }}, {@code {})
 * are skipped as noise; a line blamed on the oldest commit of a shallow clone is dropped, since
 * the line may be older than the clone and that commit would be blamed for all of it.
 */
@Service
public class BugIntroducerFinder {

    private static final Logger logger = LoggerFactory.getLogger(BugIntroducerFinder.class);

    public record BugLink(String introducerSha, String fixSha, List<String> files, int lines) {}

    private final int maxFixCommits;
    private final int maxFilesPerFix;
    private final Duration timeBudget;

    public BugIntroducerFinder(
            @Value("${gitoracle.forensics.szz.max-fix-commits:100}") int maxFixCommits,
            @Value("${gitoracle.forensics.szz.max-files-per-fix:10}") int maxFilesPerFix,
            @Value("${gitoracle.forensics.szz.time-budget:PT60S}") Duration timeBudget) {
        this.maxFixCommits = maxFixCommits;
        this.maxFilesPerFix = maxFilesPerFix;
        this.timeBudget = timeBudget;
    }

    /**
     * Links for the bug-fixing commits among {@code commits}. Merges, shallow-boundary commits and
     * fixes touching more than {@code max-files-per-fix} files (usually refactors or bulk changes,
     * where blame would point at everything) are skipped. Stops early, with what it has, when the
     * time budget runs out.
     */
    public List<BugLink> find(Git git, List<GitHistoryReader.CommitData> commits, Set<String> shallowBoundary) {
        Repository repo = git.getRepository();
        long deadline = System.nanoTime() + timeBudget.toNanos();
        List<BugLink> links = new ArrayList<>();
        int examined = 0;

        try (RevWalk walk = new RevWalk(repo);
             DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            diff.setRepository(repo);
            diff.setDiffComparator(RawTextComparator.DEFAULT);
            diff.setDetectRenames(true);

            for (GitHistoryReader.CommitData fix : commits) {
                if (!fix.bugFix() || fix.merge() || fix.boundary() || fix.parents().size() != 1
                        || fix.filesChanged() == 0 || fix.filesChanged() > maxFilesPerFix) {
                    continue;
                }
                if (examined >= maxFixCommits) {
                    logger.info("Bug-introducer search stopped at {} fix commits (max-fix-commits)", examined);
                    break;
                }
                if (System.nanoTime() > deadline) {
                    logger.warn("Bug-introducer search ran out of time after {} fix commits", examined);
                    break;
                }
                examined++;
                try {
                    links.addAll(linksFor(git, walk, diff, fix, shallowBoundary));
                } catch (Exception e) {   // one unreadable commit must not lose the rest
                    logger.warn("Could not trace fix commit {}: {}", fix.sha(), e.getMessage());
                }
            }
        }
        logger.info("Traced {} fix commit(s) to {} bug-introducing link(s)", examined, links.size());
        return links;
    }

    private static final java.util.regex.Pattern NOT_CODE = java.util.regex.Pattern.compile(
        "(?i)(\\.(md|rst|txt|adoc|html?|css|svg|png|jpe?g|gif|ico|lock|cfg|ini|toml|ya?ml|json|xml|csv)$)"
        + "|(^|/)(changelog|history|changes|news|authors|contributors|license|notice|readme)[^/]*$"
        + "|(^|/)docs?/");
    private static final java.util.regex.Pattern TEST = java.util.regex.Pattern.compile(
        "(?i)(^|/)(tests?|__tests__|spec)/|(^|/)test_[^/]*$|_test\\.[^/.]+$|(?-i:(Test|Tests|IT)\\.(java|kt))$|\\.(test|spec)\\.[jt]sx?$");

    /**
     * Only source files are traced. Run on psf/requests, documentation (README.md, docs/*.rst,
     * HISTORY.md) filled the top of the heatmap, because "fix typo" commits are fixes too; test
     * files are left out the same way, as most SZZ implementations do: a fix's test changes
     * describe the bug, they didn't cause it.
     */
    static boolean isTraceable(String path) {
        return path != null && !NOT_CODE.matcher(path).find() && !TEST.matcher(path).find();
    }

    private List<BugLink> linksFor(Git git, RevWalk walk, DiffFormatter diff,
                                   GitHistoryReader.CommitData fix, Set<String> shallowBoundary) throws Exception {
        RevCommit fixCommit = walk.parseCommit(ObjectId.fromString(fix.sha()));
        RevCommit parent = walk.parseCommit(fixCommit.getParent(0));

        // introducer sha -> (files, line count), in first-seen order
        Map<String, TreeSet<String>> files = new LinkedHashMap<>();
        Map<String, Integer> lines = new LinkedHashMap<>();

        for (DiffEntry entry : diff.scan(parent.getTree(), fixCommit.getTree())) {
            if (entry.getChangeType() == DiffEntry.ChangeType.ADD || !isTraceable(entry.getOldPath())) {
                continue;   // nothing existed before, or not code whose bugs we're after
            }
            List<Edit> changed = diff.toFileHeader(entry).toEditList().stream()
                .filter(e -> e.getType() == Edit.Type.DELETE || e.getType() == Edit.Type.REPLACE)
                .toList();
            if (changed.isEmpty()) {
                continue;
            }
            String oldPath = entry.getOldPath();
            BlameResult blame = git.blame()
                .setStartCommit(parent)
                .setFilePath(oldPath)
                .setTextComparator(RawTextComparator.WS_IGNORE_ALL)
                .call();
            if (blame == null) {
                continue;
            }
            RawText text = blame.getResultContents();
            for (Edit edit : changed) {
                for (int line = edit.getBeginA(); line < edit.getEndA() && line < text.size(); line++) {
                    if (text.getString(line).strip().length() <= 1) {
                        continue;
                    }
                    RevCommit source = blame.getSourceCommit(line);
                    if (source == null || shallowBoundary.contains(source.name()) || source.name().equals(fix.sha())) {
                        continue;
                    }
                    files.computeIfAbsent(source.name(), k -> new TreeSet<>()).add(oldPath);
                    lines.merge(source.name(), 1, Integer::sum);
                }
            }
        }

        List<BugLink> links = new ArrayList<>();
        files.forEach((introducer, paths) ->
            links.add(new BugLink(introducer, fix.sha(), List.copyOf(paths), lines.get(introducer))));
        return links;
    }
}
