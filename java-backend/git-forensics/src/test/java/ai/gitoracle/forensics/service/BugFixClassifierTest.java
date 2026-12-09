package ai.gitoracle.forensics.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class BugFixClassifierTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "fix: off-by-one in pagination",
        "fix(parser)!: reject empty input",
        "Fix NPE when the cart is empty",
        "Fixed crash on startup",
        "hotfix for login loop",
        "Handle empty list (closes #42)",
        "Resolves owner/repo#7 by trimming input",
        "Bug in date parsing",
        "Revert regression in totals",
    })
    void bugFixes(String message) {
        assertThat(BugFixClassifier.isBugFix(message)).as(message).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Add prefix option to the logger",          // "fix" inside "prefix" used to count
        "Rename suffix helper",
        "Update test fixtures",
        "Add debug logging",                        // "bug" inside "debug"
        "Bump patch version",                       // "patch" used to count
        "Add issue template",                       // "issue" used to count
        "feat: add CSV export",
        "",
    })
    void notBugFixes(String message) {
        assertThat(BugFixClassifier.isBugFix(message)).as(message).isFalse();
    }
}
