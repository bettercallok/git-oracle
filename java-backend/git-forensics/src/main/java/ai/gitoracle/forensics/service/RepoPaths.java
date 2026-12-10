package ai.gitoracle.forensics.service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Repository-relative paths from outside input: cleaned, never opened. */
public final class RepoPaths {

    private static final Pattern DIFF_FILE = Pattern.compile("^(?:\\+\\+\\+ b/|--- a/)(\\S.*?)\\s*$", Pattern.MULTILINE);

    private RepoPaths() {}

    /** Deduplicated repository-relative paths, at most {@code max}; anything else is refused. */
    public static List<String> clean(List<String> paths, int max) {
        if (paths == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String raw : paths) {
            if (raw == null) continue;
            String f = raw.strip();
            while (f.startsWith("./")) f = f.substring(2);
            if (f.isEmpty() || f.length() > 500 || f.startsWith("/") || f.contains("\\")
                    || f.equals("..") || f.startsWith("../") || f.contains("/../") || f.endsWith("/..")
                    || f.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("not a repository-relative path: " + raw);
            }
            if (!out.contains(f)) out.add(f);
            if (out.size() >= max) break;
        }
        return out;
    }

    /** The files a unified diff changes (its "--- a/" and "+++ b/" headers); unusable paths are skipped. */
    public static List<String> filesInPatch(String patch, int max) {
        if (patch == null || patch.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        Matcher m = DIFF_FILE.matcher(patch);
        while (m.find() && out.size() < max) {
            try {
                for (String f : clean(List.of(m.group(1)), 1)) {
                    if (!out.contains(f)) out.add(f);
                }
            } catch (IllegalArgumentException ignored) {
                // a header naming a path outside the repository: not a file of it
            }
        }
        return out;
    }
}
