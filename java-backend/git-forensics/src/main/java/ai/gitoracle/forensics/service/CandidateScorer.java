package ai.gitoracle.forensics.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Orders commits by how likely each is to have caused a reported bug, from graph facts alone.
 *
 * <p>The investigator used to hand the LLM the last 10 commits of the whole repository as raw
 * {@code git log -p}, cut to 8,000 characters, so a bug older than ten commits could not be found
 * and the model sometimes named commits that did not exist. This picks the candidates instead:
 * commits that touched the files the error points at, weighted by
 * <ul>
 *   <li><b>overlap</b>: the share of those files the commit touched (the strongest signal);</li>
 *   <li><b>recency</b>: by rank among the candidates, so the newest change to the code ranks high;</li>
 *   <li><b>churn</b>: lines changed in those files (a one-line typo fix rarely breaks behaviour);</li>
 *   <li><b>focus</b>: commits spread over many files are less specific;</li>
 *   <li><b>author history</b>: the author's share of commits a later fix traced a bug to, smoothed
 *       so a new author isn't scored on one commit.</li>
 * </ul>
 * With no files to go on, overlap and churn drop out and recency carries most of the weight.
 * The weights are a starting point, to be tuned against the eval's cause accuracy; the LLM still
 * makes the final ranking, but only among these commits.
 */
public final class CandidateScorer {

    /** One commit as the graph returns it. {@code touched} is the subset of the request's files. */
    public record Commit(String sha, String message, String author, String timestamp, long millis,
                         boolean bugFix, int filesChanged, List<String> touched, long churn,
                         long laterFixes, long authorCommits, long authorBuggy) {}

    public record Scored(Commit commit, double score, List<String> reasons) {}

    static final double W_OVERLAP = 0.40, W_RECENCY = 0.25, W_CHURN = 0.15, W_FOCUS = 0.10, W_AUTHOR = 0.10;
    static final double NO_FILES_RECENCY = 0.55, NO_FILES_FOCUS = 0.25, NO_FILES_CHURN = 0.10, NO_FILES_AUTHOR = 0.10;

    private CandidateScorer() {}

    /**
     * @param commits   candidates, any order
     * @param fileCount how many files the request named that the graph knows (0 = none)
     * @param limit     how many to return
     */
    public static List<Scored> rank(List<Commit> commits, int fileCount, int limit) {
        List<Commit> byTime = new ArrayList<>(commits);
        byTime.sort(Comparator.comparingLong(Commit::millis).reversed());

        List<Scored> scored = new ArrayList<>();
        for (int rank = 0; rank < byTime.size(); rank++) {
            Commit c = byTime.get(rank);
            double recency = 1.0 / (1.0 + rank / 3.0);
            double focus = Math.sqrt(Math.min(1.0, 5.0 / Math.max(1, c.filesChanged())));
            double churn = Math.min(1.0, Math.log1p(c.churn()) / Math.log1p(50));
            double authorRate = (c.authorBuggy() + 0.5) / (c.authorCommits() + 5.0);
            double author = Math.min(1.0, authorRate / 0.3);

            List<String> reasons = new ArrayList<>();
            double score;
            if (fileCount > 0) {
                double overlap = Math.min(1.0, (double) c.touched().size() / fileCount);
                score = W_OVERLAP * overlap + W_RECENCY * recency + W_CHURN * churn + W_FOCUS * focus + W_AUTHOR * author;
                reasons.add("touched " + String.join(", ", c.touched()));
                reasons.add(c.churn() + " line(s) changed in those file(s)");
            } else {
                score = NO_FILES_RECENCY * recency + NO_FILES_FOCUS * focus + NO_FILES_CHURN * churn + NO_FILES_AUTHOR * author;
            }
            reasons.add(rank == 0 ? "newest candidate" : ordinal(rank + 1) + " newest candidate");
            if (c.filesChanged() > 20) reasons.add("broad change (" + c.filesChanged() + " files)");
            if (c.authorCommits() >= 5 && authorRate >= 0.15) {
                reasons.add(String.format(Locale.ROOT, "author's commits later needed a fix %d of %d times",
                    c.authorBuggy(), c.authorCommits()));
            }
            // Not shown, on purpose: that an earlier, already-fixed bug was traced to this commit, or
            // that its message says "fix". Neither is evidence about this bug, and on the golden
            // eval (case5, whose bug commit is titled "fix: off-by-one") they steered the model away
            // from the real cause.
            scored.add(new Scored(c, Math.round(score * 1000) / 1000.0, reasons));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed()
            .thenComparing(s -> s.commit().millis(), Comparator.reverseOrder()));
        return scored.subList(0, Math.min(limit, scored.size()));
    }

    private static String ordinal(int n) {
        int mod100 = n % 100;
        String suffix = (mod100 >= 11 && mod100 <= 13) ? "th" : switch (n % 10) {
            case 1 -> "st";
            case 2 -> "nd";
            case 3 -> "rd";
            default -> "th";
        };
        return n + suffix;
    }
}
