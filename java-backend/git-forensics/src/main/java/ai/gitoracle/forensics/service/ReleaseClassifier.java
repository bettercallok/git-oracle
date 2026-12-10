package ai.gitoracle.forensics.service;

import java.util.regex.Pattern;

/**
 * Whether a commit is a release or version/dependency bump, from its subject line.
 *
 * <p>Such commits touch files that have nothing to do with each other (the version in
 * {@code __init__.py}, {@code pyproject.toml}, the changelog, a lockfile), so they made those
 * files look like they "change together": on psf/requests, {@code models.py}'s co-change list
 * was led by {@code __init__.py}, {@code pyproject.toml} and {@code help.py}. They are left out
 * of CO_CHANGED_WITH.
 */
public final class ReleaseClassifier {

    private static final Pattern RELEASE = Pattern.compile(
        "^(release|releasing|prepare(d)? (for )?release|bump(ed)? (the )?version|version bump)\\b"
        + "|^chore\\(release\\)"
        + "|^v?\\d+\\.\\d+(\\.\\d+)?([-.+][\\w.]+)?$"                          // the subject is just a version
        + "|^bump \\S+ from \\S+ to \\S+"                                      // dependency bots
        + "|^chore\\(deps(-dev)?\\)"
        + "|\\brelease v?\\d+\\.\\d+",
        Pattern.CASE_INSENSITIVE);

    private ReleaseClassifier() {}

    public static boolean isRelease(String message) {
        if (message == null || message.isBlank()) return false;
        String subject = message.strip();
        int newline = subject.indexOf('\n');
        return RELEASE.matcher(newline < 0 ? subject : subject.substring(0, newline).strip()).find();
    }
}
