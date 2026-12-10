package ai.gitoracle.orchestrator.service;

import ai.gitoracle.core.model.postgres.AgentJob;
import ai.gitoracle.core.model.postgres.JobEvent;
import ai.gitoracle.orchestrator.repository.JobEventRepository;
import ai.gitoracle.orchestrator.token.AgentJobRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The only place a job's state changes.
 *
 * <p>State used to be set ad hoc with {@code job.setState(...)} in a dozen
 * places across OrchestratorService and DashboardController, with no record of
 * when or why. Three concrete problems followed:
 * <ul>
 *   <li>Nothing could tell how long a job had been in its state, so a job whose
 *       agent had died looked exactly like one that was still working.</li>
 *   <li>Failures carried no reason — FAILED meant "guardrails rejected it", "the
 *       guardrails service was down" or "the tests failed", indistinguishably.</li>
 *   <li>A late {@code job-escalated} event overwrote a job that had already
 *       opened its PR, the same class of bug escalateUnlessAlreadySucceeded
 *       guards for PR creation only.</li>
 * </ul>
 * Every change now goes through {@link #transition}, which refuses to leave a
 * finished job, stamps {@code stateChangedAt}, stores the reason, and appends a
 * {@link JobEvent} to the job's timeline.
 */
@Service
public class JobStateService {

    private static final Logger logger = LoggerFactory.getLogger(JobStateService.class);

    /** States a job does not leave on its own. */
    public static final Set<String> TERMINAL = Set.of("PR_OPENED", "PR_MERGED", "PR_CLOSED", "FAILED");

    /**
     * The only ways out of a terminal state. REGENERATING from any of them: a
     * human asked for another fix cycle (a PR review comment, or the
     * dashboard's "regenerate"). And what a human does to the PR itself —
     * merging or closing it — which nothing used to record on the job at all:
     * a PR closed without merging still showed as "PR opened" indefinitely.
     */
    private static final Map<String, Set<String>> TERMINAL_EXITS = Map.of(
        "PR_OPENED", Set.of("REGENERATING", "PR_MERGED", "PR_CLOSED"),
        "PR_CLOSED", Set.of("REGENERATING", "PR_MERGED"),
        "PR_MERGED", Set.of("REGENERATING"),
        "FAILED",    Set.of("REGENERATING"));

    private static final int MAX_REASON_CHARS = 4000;

    private final AgentJobRepository jobRepository;
    private final JobEventRepository eventRepository;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public JobStateService(AgentJobRepository jobRepository, JobEventRepository eventRepository, Clock clock) {
        this.jobRepository = jobRepository;
        this.eventRepository = eventRepository;
        this.clock = clock;
    }

    private PipelineMetrics metrics = PipelineMetrics.noop();
    private JobOutcomePublisher outcomes;

    /** Optional, like metrics: tests that build this directly publish nothing. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setOutcomePublisher(JobOutcomePublisher outcomes) {
        this.outcomes = outcomes;
    }

    /** Optional, so the many tests that build this directly don't need a registry. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMetrics(PipelineMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Moves {@code job} to {@code to}. Returns false (and changes nothing) if the
     * job is already there, or is finished and {@code to} isn't one of the ways
     * out of that state (see {@link #TERMINAL_EXITS}).
     */
    public boolean transition(AgentJob job, String to, String reason, String actor) {
        return transitionFrom(job, null, to, reason, actor);
    }

    /**
     * Like {@link #transition}, but only if the job is currently in one of
     * {@code allowedFrom}. For listeners that can see events out of order — e.g.
     * the job.events.fix snoop must not drag a job that is already TESTING back
     * to FIXING if its message is processed late.
     */
    public boolean transitionFrom(AgentJob job, Set<String> allowedFrom, String to, String reason, String actor) {
        return transitionFrom(job, allowedFrom, to, reason, actor, 0);
    }

    /** How many times a transition looks again after another writer got there first. */
    private static final int MAX_STATE_RETRIES = 2;

    private boolean transitionFrom(AgentJob job, Set<String> allowedFrom, String to, String reason, String actor,
                                   int attempt) {
        String from = job.getState();
        if (to.equals(from)) {
            return false;
        }
        if (from != null && TERMINAL.contains(from) && !TERMINAL_EXITS.get(from).contains(to)) {
            logger.warn("Job {} is {} — refusing to move it to {} ({}: {})",
                        job.getId(), from, to, actor, reason);
            return false;
        }
        if (allowedFrom != null && (from == null || !allowedFrom.contains(from))) {
            logger.info("Job {} is {} — skipping {} -> {} ({}): not one of {}",
                        job.getId(), from, from, to, actor, allowedFrom);
            return false;
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        // Compare-and-set in the database. The caller's copy of the job may be
        // minutes old (it was loaded before a clone, a test run, an LLM call),
        // and two listeners used to overwrite each other's state: a watchdog
        // escalation could replace TESTING that a listener had just written.
        if (from != null && job.getId() != null
                && jobRepository.moveState(job.getId(), from, to, truncate(reason), now) == 0) {
            String actual = jobRepository.currentState(job.getId());
            if (actual == null || actual.equals(from) || attempt >= MAX_STATE_RETRIES) {
                logger.warn("Job {}: could not move {} -> {} ({}): the job is {} now",
                            job.getId(), from, to, actor, actual == null ? "gone" : actual);
                return false;
            }
            logger.info("Job {} is {} now, not {} — deciding {} again ({})", job.getId(), actual, from, to, actor);
            job.setState(actual);
            return transitionFrom(job, allowedFrom, to, reason, actor, attempt + 1);
        }
        job.setState(to);
        job.setStateReason(truncate(reason));
        job.setStateChangedAt(now);
        jobRepository.save(job);   // the job's other fields (prUrl, fixPatch, ...); not its state columns
        metrics.transition(from, to);

        JobEvent event = newEvent(job.getId(), job.getTenantId(), JobEvent.Type.STATE_CHANGE, actor, reason, null);
        event.setFromState(from);
        event.setToState(to);
        event.setCreatedAt(now);
        eventRepository.save(event);
        if (outcomes != null) {
            outcomes.stateChanged(job, to, reason, now);
        }

        logger.info("Job {}: {} -> {} ({}){}", job.getId(), from, to, actor,
                    reason == null || reason.isBlank() ? "" : " — " + reason);
        return true;
    }

    /**
     * Opens the timeline of a job that was just persisted in its initial state
     * (which callers set directly — {@code state} is NOT NULL, so a row can't be
     * saved before it has one).
     */
    public void recordCreated(AgentJob job, String reason, String actor) {
        recordCreated(job, reason, actor, Map.of());
    }

    /** The key in a creation event's details that holds what the request asked for. */
    static final String REQUEST_KEY = "request";

    /**
     * As above, also keeping the request's own overrides (branch, target_repo,
     * human_instructions) on the creation event. They travel in every Kafka
     * message of the first run and are deliberately not columns on the job, but a
     * later cycle (a regeneration, an approved escalation) starts from the job
     * alone and used to lose them: the new fix was tested against the default
     * branch and its PR went to the source repository.
     */
    public void recordCreated(AgentJob job, String reason, String actor, Map<String, String> requestOverrides) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        job.setStateChangedAt(now);
        job.setStateReason(truncate(reason));
        jobRepository.save(job);
        if (job.getId() != null) {
            jobRepository.stampCreated(job.getId(), truncate(reason), now);
        }

        Map<String, String> kept = new java.util.LinkedHashMap<>();
        requestOverrides.forEach((key, value) -> {
            if (value != null && !value.isBlank()) kept.put(key, value);
        });
        JobEvent event = newEvent(job.getId(), job.getTenantId(), JobEvent.Type.STATE_CHANGE, actor, reason,
            kept.isEmpty() ? null : Map.of(REQUEST_KEY, kept));
        event.setToState(job.getState());
        event.setCreatedAt(now);
        eventRepository.save(event);
    }

    /** What the job's original request asked for (see {@link #recordCreated}); empty when nothing was kept. */
    public Map<String, String> requestOverrides(UUID jobId) {
        java.util.List<JobEvent> events = eventRepository.findByJobIdOrderByCreatedAtAsc(jobId);
        if (events == null) return Map.of();
        for (JobEvent event : events) {
            if (event.getDetails() == null || !event.getDetails().contains(REQUEST_KEY)) continue;
            try {
                com.fasterxml.jackson.databind.JsonNode request = objectMapper.readTree(event.getDetails()).get(REQUEST_KEY);
                if (request == null || !request.isObject()) continue;
                Map<String, String> out = new java.util.LinkedHashMap<>();
                request.fields().forEachRemaining(field -> {
                    if (field.getValue().isTextual()) out.put(field.getKey(), field.getValue().asText());
                });
                return out;
            } catch (Exception e) {
                logger.warn("Unreadable details on a timeline event of job {}: {}", jobId, e.getMessage());
            }
        }
        return Map.of();
    }

    /** Appends a non-state entry (agent progress, an error) to the job's timeline. */
    public JobEvent record(AgentJob job, JobEvent.Type type, String actor, String message, Map<String, Object> details) {
        JobEvent event = newEvent(job.getId(), job.getTenantId(), type, actor, message, details);
        event.setCreatedAt(OffsetDateTime.now(clock));
        return eventRepository.save(event);
    }

    private JobEvent newEvent(UUID jobId, UUID tenantId, JobEvent.Type type, String actor,
                              String message, Map<String, Object> details) {
        JobEvent event = new JobEvent();
        event.setJobId(jobId);
        event.setTenantId(tenantId);
        event.setType(type);
        event.setActor(actor);
        event.setMessage(truncate(message));
        if (details != null && !details.isEmpty()) {
            try {
                event.setDetails(objectMapper.writeValueAsString(details));
            } catch (Exception e) {
                // Details are a convenience for the timeline; never lose the event over them.
                logger.warn("Dropping unserialisable details on job {} event: {}", jobId, e.getMessage());
            }
        }
        return event;
    }

    private static String truncate(String s) {
        if (s == null || s.length() <= MAX_REASON_CHARS) return s;
        return s.substring(0, MAX_REASON_CHARS) + "…";
    }
}
