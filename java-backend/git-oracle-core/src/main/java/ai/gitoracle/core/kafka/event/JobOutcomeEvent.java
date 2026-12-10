package ai.gitoracle.core.kafka.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * A job reached an outcome: its PR opened, merged or closed, or it failed or was escalated.
 * Published by the orchestrator (JobOutcomePublisher) after the state change commits, and
 * recorded by git-forensics in the repository graph, so later jobs on the same files or the
 * same error can see what was tried before and what a human did with it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobOutcomeEvent {
    private UUID jobId;
    private UUID tenantId;
    private String repoUrl;
    private String errorId;
    /** The state the job moved to: PR_OPENED, PR_MERGED, PR_CLOSED, FAILED or ESCALATED. */
    private String state;
    private String reason;
    private String rootCommit;
    private String baseCommit;
    private String prUrl;
    /** The job's patch, cut to {@link #MAX_PATCH_CHARS}; its files are read from the diff headers. */
    private String patch;
    /** When the state changed, epoch millis: a late, older event must not overwrite a newer one. */
    private long changedAtMillis;

    public static final int MAX_PATCH_CHARS = 8000;
}
