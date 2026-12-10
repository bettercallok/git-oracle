package ai.gitoracle.forensics.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CandidateScorerTest {

    private static CandidateScorer.Commit commit(String sha, long millis, int filesChanged, List<String> touched, long churn) {
        return new CandidateScorer.Commit(sha, "msg " + sha, "Ada", "t", millis, false, filesChanged, touched, churn, 0, 10, 0);
    }

    @Test
    void touchingMoreOfTheErrorsFilesBeatsBeingNewer() {
        var both = commit("both", 1_000, 2, List.of("a.py", "b.py"), 10);
        var newerOne = commit("newer", 2_000, 1, List.of("a.py"), 10);

        List<CandidateScorer.Scored> ranked = CandidateScorer.rank(List.of(newerOne, both), 2, 10);

        assertThat(ranked).extracting(s -> s.commit().sha()).containsExactly("both", "newer");
        assertThat(ranked.get(0).reasons()).contains("touched a.py, b.py");
    }

    @Test
    void withTheSameFilesTheNewerAndMoreFocusedChangeWins() {
        var old = commit("old", 1_000, 1, List.of("a.py"), 10);
        var recent = commit("recent", 3_000, 1, List.of("a.py"), 10);
        var broad = commit("broad", 2_000, 80, List.of("a.py"), 10);

        assertThat(CandidateScorer.rank(List.of(old, broad, recent), 1, 10))
            .extracting(s -> s.commit().sha()).containsExactly("recent", "old", "broad");
    }

    @Test
    void aTypoFixScoresBelowARealChange() {
        var typo = commit("typo", 2_000, 1, List.of("a.py"), 1);
        var logic = commit("logic", 1_900, 1, List.of("a.py"), 40);
        assertThat(CandidateScorer.rank(List.of(typo, logic), 1, 10).get(0).commit().sha()).isEqualTo("logic");
    }

    @Test
    void withoutFilesRecencyLeadsAndTheLimitHolds() {
        var a = commit("a", 1_000, 1, List.of(), 5);
        var b = commit("b", 2_000, 1, List.of(), 5);
        var c = commit("c", 3_000, 1, List.of(), 5);

        List<CandidateScorer.Scored> ranked = CandidateScorer.rank(List.of(a, b, c), 0, 2);
        assertThat(ranked).extracting(s -> s.commit().sha()).containsExactly("c", "b");
        assertThat(ranked.get(0).reasons()).contains("newest candidate").noneMatch(r -> r.startsWith("touched"));
        assertThat(ranked.get(1).reasons()).contains("2nd newest candidate");
    }

    @Test
    void anAuthorWhoseCommitsOftenNeedFixesIsNamedAndWeighs() {
        var risky = new CandidateScorer.Commit("risky", "m", "Bob", "t", 1_000, false, 1, List.of("a.py"), 10, 2, 10, 4);
        var safe = new CandidateScorer.Commit("safe", "m", "Ada", "t", 1_000, false, 1, List.of("a.py"), 10, 0, 10, 0);

        List<CandidateScorer.Scored> ranked = CandidateScorer.rank(List.of(safe, risky), 1, 10);
        assertThat(ranked.get(0).commit().sha()).isEqualTo("risky");
        assertThat(ranked.get(0).reasons()).contains("author's commits later needed a fix 4 of 10 times")
            .noneMatch(r -> r.contains("later fix already traced") || r.contains("bug fix"));
        assertThat(ranked.get(0).score()).isBetween(0.0, 1.0);
    }
}
