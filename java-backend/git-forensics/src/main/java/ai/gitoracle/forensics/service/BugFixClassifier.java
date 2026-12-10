package ai.gitoracle.forensics.service;

import java.util.regex.Pattern;

/**
 * Decides from a commit message whether the commit fixes a bug.
 *
 * <p>This used to be {@code message.contains("fix") || contains("bug") || contains("issue")
 * || contains("patch")}, a substring test: "prefix", "suffix", "fixture", "debug logging",
 * "patch version bump" and "issue template" all counted as bug fixes. Now the words must
 * stand alone, plus the two conventions repositories use on purpose: a conventional-commit
 * {@code fix:} / {@code fix(scope):} prefix, and a closing keyword with an issue number
 * ({@code fixes #12}, {@code closes #12}, {@code resolves #12}).
 *
 * <p>It is still a guess from a message. It only picks which commits the bug-introducer
 * search ({@link BugIntroducerFinder}) starts from; nothing is reported to a user from this
 * alone.
 */
public final class BugFixClassifier {

    private static final Pattern CONVENTIONAL_FIX = Pattern.compile("^(fix|hotfix|bugfix)(\\([^)]*\\))?!?:", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLOSES_ISSUE = Pattern.compile(
        "\\b(fix(e[sd])?|close[sd]?|resolve[sd]?)\\s+(\\S+/\\S+)?#\\d+", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIX_WORDS = Pattern.compile(
        "\\b(fix(e[sd]|ing)?|bug(s|fix(es)?)?|hotfix(es)?|regression|crash(es|ed)?)\\b", Pattern.CASE_INSENSITIVE);

    private BugFixClassifier() {}

    public static boolean isBugFix(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String subject = message.strip();
        return CONVENTIONAL_FIX.matcher(subject).find()
            || CLOSES_ISSUE.matcher(subject).find()
            || FIX_WORDS.matcher(firstLine(subject)).find();
    }

    private static String firstLine(String message) {
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }
}
