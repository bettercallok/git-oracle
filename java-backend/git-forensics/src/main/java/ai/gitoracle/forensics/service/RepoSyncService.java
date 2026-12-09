package ai.gitoracle.forensics.service;

import ai.gitoracle.core.security.RepoNames;
import ai.gitoracle.core.security.RepoRefValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Brings one repository branch's graph up to date: the one place that clones and ingests.
 *
 * <p>Two callers: the {@code error-ingested} listener (ForensicsOrchestrator), which warms the
 * graph as soon as an error arrives, and the graph-context endpoint, which the investigator
 * calls and which syncs on demand when the job's commit isn't in the graph yet — the two run
 * at the same time for the same job. One lock makes the second wait for the first instead of
 * cloning and writing the same commits twice (concurrent {@code MERGE}s of the same relationship
 * could create it twice). It is one lock for every repository, not one per repository, because
 * an ingest of psf/requests peaked at ~125 MB of this service's 224 MB heap: two at once could
 * run it out of memory. The lock is per process: run one git-forensics instance (as with the
 * orchestrator's schedulers).
 */
@Service
public class RepoSyncService {

    private static final Logger logger = LoggerFactory.getLogger(RepoSyncService.class);

    /** Why a sync did nothing. */
    public enum Refusal { INVALID_REPO, NOT_ALLOWED, ALLOW_LIST_UNAVAILABLE }

    public static final class RefusedException extends Exception {
        private final Refusal reason;

        public RefusedException(Refusal reason, String message) {
            super(message);
            this.reason = reason;
        }

        public Refusal reason() {
            return reason;
        }
    }

    /** What one sync wrote. */
    public record Result(String repo, String branch, String headSha, int commitsIngested,
                         int bugLinks, int olderIntroducersAdded, boolean incremental) {}

    private final GitHistoryReader historyReader;
    private final BugIntroducerFinder bugIntroducers;
    private final Neo4jGraphService graph;
    private final RepoAllowList allowList;
    private final int historyDepth;
    private final int maxCommits;
    private final ReentrantLock ingestLock = new ReentrantLock();

    @Autowired
    public RepoSyncService(GitHistoryReader historyReader, BugIntroducerFinder bugIntroducers,
                           Neo4jGraphService graph, RepoAllowList allowList,
                           @Value("${gitoracle.forensics.history-depth:500}") int historyDepth,
                           @Value("${gitoracle.forensics.max-commits-per-ingest:2000}") int maxCommits) {
        this.historyReader = historyReader;
        this.bugIntroducers = bugIntroducers;
        this.graph = graph;
        this.allowList = allowList;
        this.historyDepth = historyDepth;
        this.maxCommits = maxCommits;
    }

    /**
     * The repository's {@code owner/name} once the URL and branch are valid and the tenant may use
     * it. The orchestrator FAILs a job for a repository off the allow-list, but both callers here
     * act on their own, so they apply the same rule; an unreachable allow-list refuses (fail closed).
     */
    public String authorize(UUID tenantId, String repoUrl, String branch) throws RefusedException {
        String repo = RepoNames.slug(repoUrl);
        try {
            RepoRefValidator.validateRepoUrl(repoUrl);
            RepoRefValidator.validateBranch(branch);
        } catch (RepoRefValidator.InvalidRepoRefException e) {
            throw new RefusedException(Refusal.INVALID_REPO, e.getMessage());
        }
        if (repo == null) {
            throw new RefusedException(Refusal.INVALID_REPO, repoUrl + " is not a GitHub repository");
        }
        try {
            if (!allowList.allows(tenantId, repoUrl)) {
                throw new RefusedException(Refusal.NOT_ALLOWED, repo + " is not on tenant " + tenantId + "'s allow-list");
            }
        } catch (RestClientException e) {
            throw new RefusedException(Refusal.ALLOW_LIST_UNAVAILABLE, "the repository allow-list is unavailable: " + e.getMessage());
        }
        return repo;
    }

    /**
     * Clones the branch (null = default) and writes what's new since its last sync.
     *
     * @param unlessPresent a commit SHA, or null: if the graph already has it once the lock is
     *                      held, skip the clone (whoever held the lock just synced it)
     */
    public Result sync(UUID tenantId, String repoUrl, String branch, String unlessPresent) throws Exception {
        String repo = authorize(tenantId, repoUrl, branch);
        String validBranch = RepoRefValidator.validateBranch(branch);
        ingestLock.lock();
        try {
            if (unlessPresent != null && !graph.existingShas(repo, List.of(unlessPresent.toLowerCase(Locale.ROOT))).isEmpty()) {
                return new Result(repo, validBranch, unlessPresent, 0, 0, 0, true);
            }
            try (GitHistoryReader.Checkout checkout = historyReader.clone(repoUrl, validBranch, historyDepth)) {
                String actualBranch = checkout.git().getRepository().getBranch();
                String lastSha = graph.lastIngestedSha(repo, actualBranch).orElse(null);
                GitHistoryReader.History history = historyReader.readHistory(checkout.git(), lastSha, maxCommits);

                List<BugIntroducerFinder.BugLink> links = List.of();
                if (!history.commits().isEmpty()) {
                    links = bugIntroducers.find(checkout.git(), history.commits(), history.shallowBoundary());
                    history = history.withOlder(historyReader.readCommits(checkout.git(), missingIntroducers(repo, history, links)));
                    graph.ingest(repo, history, links);
                }
                logger.info("Synced {}@{}: {} new commit(s), {} bug link(s)", repo, history.branch(), history.commits().size(), links.size());
                return new Result(repo, history.branch(), history.headSha(), history.commits().size(), links.size(),
                    history.outOfOrder().size(), history.incremental());
            }
        } finally {
            ingestLock.unlock();
        }
    }

    /**
     * Bug introducers that are neither in this read nor already in the graph: blame can reach
     * past the walk's commit cap. (An incremental read's introducers are usually older commits
     * ingested before; those already have nodes.)
     */
    Set<String> missingIntroducers(String repo, GitHistoryReader.History history, List<BugIntroducerFinder.BugLink> links) {
        Set<String> read = new HashSet<>();
        history.commits().forEach(c -> read.add(c.sha()));
        Set<String> wanted = new LinkedHashSet<>();
        for (BugIntroducerFinder.BugLink link : links) {
            if (!read.contains(link.introducerSha())) wanted.add(link.introducerSha());
        }
        wanted.removeAll(graph.existingShas(repo, wanted));
        return wanted;
    }
}
