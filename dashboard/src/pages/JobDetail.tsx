import { useState } from 'react';
import { useParams, Link, useLocation } from 'react-router-dom';
import type { JobCreatedState } from '../components/FixRequestForm';
import {
  CheckCircle2, Loader2, GitPullRequest, GitPullRequestClosed, RefreshCw, Send,
  Activity, Circle, XCircle, PauseCircle, MinusCircle, SearchX,
} from 'lucide-react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { apiClient } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { stateMeta, isRunning, PIPELINE_STAGES, stageIndex } from '../utils/jobState';
import { useNow } from '../utils/useNow';
import { StatusBadge } from '../components/JobStatus';
import { duration, errorMessage, formatNumber, formatTime, shortRepo, shortSha } from '../utils/format';
import { PageHeader, Alert, EmptyState, LoadingState, Metric } from '../components/ui';
import TraceViewer from '../components/TraceViewer';

interface Job {
  id: string;
  repo: string;
  state: string;
  /** Why it's in this state — the escalation or failure reason. */
  stateReason?: string | null;
  stateChangedAt?: string | null;
  attempts?: number | null;
  // The entity field is tokenBudgetUsed; this page read `tokensUsed`, which the
  // API never sends, so it always showed 0.
  tokenBudgetUsed?: number | null;
  rootCommit?: string | null;
  causalScore?: number | null;
  baseCommit?: string | null;
  createdAt: string;
  prUrl?: string;
}

interface JobEvent {
  id: string;
  type: 'STATE_CHANGE' | 'AGENT_PROGRESS' | 'ERROR';
  fromState?: string | null;
  toState?: string | null;
  actor: string;
  message?: string | null;
  createdAt: string;
}

// The orchestrator puts this in a PR_OPENED reason when no test suite ran
// (OrchestratorService.UNVERIFIED_MARKER). Keep the two in step.
const UNVERIFIED_MARKER = 'no test suite ran — not verified';

const fetchJob = async (id: string): Promise<Job> => {
  const { data } = await apiClient.get(`/jobs/${id}`);
  return data;
};

const fetchEvents = async (id: string): Promise<JobEvent[]> => {
  const { data } = await apiClient.get(`/jobs/${id}/events`);
  return data;
};


type StepStatus = 'done' | 'current' | 'pending' | 'skipped' | 'failed' | 'halted';

/**
 * Where the job is in the pipeline, worked out from its state and timeline.
 * A stage the timeline never entered but the job is already past (a direct-fix
 * job skips investigate and plan) is "skipped", not "done".
 */
function pipelineSteps(state: string, events: JobEvent[], now: string) {
  const changes = events.filter(e => e.type === 'STATE_CHANGE' && e.toState);
  const entered = (i: number) => changes.some(e => PIPELINE_STAGES[i].states.includes(e.toState!));

  let current = stageIndex(state);
  const stopped = current === -1; // ESCALATED / FAILED
  if (stopped) {
    // The last stage the timeline shows the job reaching.
    current = 0;
    for (const e of changes) {
      const i = stageIndex(e.toState);
      if (i >= 0) current = i;
    }
  }
  const terminalPr = current === PIPELINE_STAGES.length - 1 && stateMeta(state).terminal;

  return PIPELINE_STAGES.map((stage, i) => {
    let status: StepStatus;
    if (i < current) status = changes.length > 0 && !entered(i) ? 'skipped' : 'done';
    else if (i === current) status = stopped ? (state === 'FAILED' ? 'failed' : 'halted') : terminalPr ? 'done' : 'current';
    else status = 'pending';

    // Time spent: first entry into this stage → first later change out of it.
    const start = changes.findIndex(e => stage.states.includes(e.toState!));
    let spent = '';
    if (start >= 0) {
      const exit = changes.slice(start + 1).find(e => !stage.states.includes(e.toState!));
      if (i < PIPELINE_STAGES.length - 1) spent = duration(changes[start].createdAt, exit?.createdAt ?? (status === 'current' ? now : null));
    }
    return { ...stage, status, spent };
  });
}

const STEP_ICON: Record<StepStatus, React.ReactNode> = {
  done: <CheckCircle2 size={14} />,
  current: <Loader2 size={14} className="spinner" />,
  pending: <Circle size={14} />,
  skipped: <MinusCircle size={14} />,
  failed: <XCircle size={14} />,
  halted: <PauseCircle size={14} />,
};

const STEP_SUB: Partial<Record<StepStatus, string>> = {
  current: 'In progress',
  skipped: 'Skipped',
  failed: 'Failed here',
  halted: 'Escalated here',
};

/**
 * Whether the fix was checked by tests, in words. PR opened, merged, tests
 * passed and "not verified" stay distinct; nothing is inferred beyond the
 * job's own state and timeline.
 */
function verification(state: string, events: JobEvent[], prUnverified: boolean): { tone: 'success' | 'warning' | 'neutral' | 'danger'; text: string } {
  const meta = stateMeta(state);
  if (meta.group === 'succeeded') {
    return prUnverified
      ? { tone: 'warning', text: 'Not verified — no test suite ran against this fix' }
      : { tone: 'success', text: 'Tests passed before the pull request was opened' };
  }
  if (state === 'TESTING') return { tone: 'neutral', text: 'Running the test suite now' };
  if (state === 'FAILED' && events.some(e => e.toState === 'TESTING')) return { tone: 'danger', text: 'Reached testing, then failed' };
  if (meta.group === 'closed') return { tone: 'neutral', text: 'Pull request closed without merging' };
  return { tone: 'neutral', text: 'Not tested yet' };
}

export default function JobDetail() {
  const { canWrite } = useAuth();
  const { jobId } = useParams<{ jobId: string }>();
  const queryClient = useQueryClient();
  const [instructions, setInstructions] = useState('');
  const [feedbackSent, setFeedbackSent] = useState(false);
  // Set when this person just started the job from the fix form.
  const created = (useLocation().state as JobCreatedState | null)?.jobCreated;

  const { data: job, isLoading, isError } = useQuery({
    queryKey: ['job', jobId],
    queryFn: () => fetchJob(jobId!),
    enabled: !!jobId,
    refetchInterval: 3000,
  });

  const { data: events = [], isSuccess: eventsLoaded } = useQuery({
    queryKey: ['job-events', jobId],
    queryFn: () => fetchEvents(jobId!),
    enabled: !!jobId,
    refetchInterval: 3000,
  });

  // The events already there when the page loaded render together; only ones
  // received afterwards animate in. (State adjusted during render, not in an effect.)
  const [initialEvents, setInitialEvents] = useState<Set<string> | null>(null);
  if (initialEvents === null && eventsLoaded) setInitialEvents(new Set(events.map(e => e.id)));

  const running = !!job && !stateMeta(job.state).terminal && job.state !== 'ESCALATED';
  const now = useNow(running);
  const nowIso = new Date(now).toISOString();

  const feedbackMutation = useMutation({
    mutationFn: (instructions: string) =>
      apiClient.post(`/jobs/${jobId}/feedback`, { instructions }),
    onSuccess: () => {
      setFeedbackSent(true);
      setInstructions('');
      queryClient.invalidateQueries({ queryKey: ['job', jobId] });
      queryClient.invalidateQueries({ queryKey: ['job-events', jobId] });
      setTimeout(() => setFeedbackSent(false), 5000);
    }
  });

  if (isLoading) return <LoadingState label="Loading job…" />;

  if (isError || !job) {
    return (
      <div className="panel">
        <EmptyState
          icon={<SearchX size={20} />}
          title="Job not found"
          description={<>There's no job with id <span className="mono">{jobId}</span>, or the gateway couldn't be reached.</>}
          action={<Link to="/" className="btn">Back to jobs</Link>}
        />
      </div>
    );
  }

  const status = job.state;
  const meta = stateMeta(status);
  const needsHuman = meta.group === 'attention' || meta.group === 'failed';
  const prClosed = meta.group === 'closed';
  const stateChanges = events.filter(e => e.type === 'STATE_CHANGE');
  const steps = pipelineSteps(status, events, nowIso);
  const currentStep = steps.find(s => ['current', 'failed', 'halted'].includes(s.status))
    ?? [...steps].reverse().find(s => s.status === 'done');
  // The latest PR_OPENED decides: a regenerated fix may have been tested where the first was not.
  const lastPrOpened = [...stateChanges].reverse().find(e => e.toState === 'PR_OPENED');
  const prUnverified = !!lastPrOpened?.message?.includes(UNVERIFIED_MARKER) || !!job.stateReason?.includes(UNVERIFIED_MARKER);
  const verified = verification(status, events, prUnverified);
  const inStateFor = job.stateChangedAt && running ? duration(job.stateChangedAt, nowIso) : '';

  return (
    <div>
      <PageHeader
        backTo="/"
        backLabel="All jobs"
        title={<>
          <span>Job <span className="mono" style={{ fontSize: '0.8em', fontWeight: 500 }}>{job.id.substring(0, 8)}</span></span>
          <StatusBadge state={status} size="lg" />
        </>}
        description={<>
          <span className="mono" style={{ color: 'var(--text-primary)' }}>{shortRepo(job.repo)}</span>
          {' · '}started {formatTime(job.createdAt)}
        </>}
        actions={<>
          {job.prUrl && (
            <a href={job.prUrl} target="_blank" rel="noreferrer" className="btn btn-primary">
              <GitPullRequest size={15} /> View pull request
            </a>
          )}
          <a href="#llm-trace" className="btn"
             onClick={e => { e.preventDefault(); document.getElementById('llm-trace')?.scrollIntoView(); }}>
            <Activity size={14} /> LLM trace
          </a>
        </>}
      />

      {created && (
        <div style={{ marginBottom: 16 }}>
          <Alert tone="success" title="Job queued">
            {created.investigateFirst
              ? 'The investigator is looking through the history now. Each stage appears below as it happens.'
              : 'The fixer has your instruction and is writing a patch now.'}
          </Alert>
        </div>
      )}

      {/* Where the job is and what it means, before anything else. */}
      <section className={`now-panel now-${meta.group}`} aria-label="Current status">
        <div className="now-main">
          <div className="now-label">{meta.terminal || !running ? 'Outcome' : 'Now'}</div>
          <div className="now-title">
            {meta.label}
            {running && currentStep && <span className="now-elapsed"> · stage {steps.indexOf(currentStep) + 1} of {steps.length}</span>}
            {inStateFor && <span className="now-elapsed tabular"> · {inStateFor}</span>}
          </div>
          {job.stateReason && <p className="now-reason">{job.stateReason}</p>}
        </div>
        <dl className="now-facts">
          <div><dt>Verification</dt><dd className={`text-${verified.tone}`}>{verified.text}</dd></div>
          <div><dt>Pull request</dt><dd>
            {job.prUrl
              ? <a href={job.prUrl} target="_blank" rel="noreferrer" className="link mono" style={{ wordBreak: 'break-all' }}>{job.prUrl.replace(/^https:\/\/github\.com\//, '')}</a>
              : <span className="muted">None yet</span>}
          </dd></div>
        </dl>
      </section>

      <div className="panel" style={{ marginBottom: 16 }}>
        <ol className="stepper" style={{ ['--steps' as string]: steps.length, listStyle: 'none' }} aria-label="Pipeline stages">
          {steps.map(s => (
            <li key={s.key} className={`step ${s.status}`} aria-current={s.status === 'current' ? 'step' : undefined}>
              <div className="step-bar" />
              <div className="step-label">{STEP_ICON[s.status]} <span className="truncate">{s.label}</span></div>
              <div className="step-sub">{STEP_SUB[s.status] ?? (s.spent || (s.status === 'pending' ? 'Waiting' : ' '))}</div>
            </li>
          ))}
        </ol>
      </div>

      <div className="metric-strip metric-strip-4 metric-facts" aria-label="Job facts">
        <Metric label="Root cause" value={job.rootCommit ? shortSha(job.rootCommit) : 'Not identified'}
                detail={job.rootCommit && job.causalScore != null ? `Causal score ${job.causalScore.toFixed(2)}` : 'Set when the investigator ranks commits'} />
        <Metric label="Base commit" value={job.baseCommit ? shortSha(job.baseCommit) : '—'} detail="HEAD when the repo was cloned" />
        <Metric label="Fix attempts" value={job.attempts ?? 0} detail="The fixer retries up to 3 times" />
        <Metric label="Tokens used" value={formatNumber(job.tokenBudgetUsed ?? 0)} detail="Across every agent on this job" />
      </div>

      {(needsHuman && job.stateReason) || prClosed || job.prUrl ? (
        <div className="stack" style={{ marginBottom: 16 }}>
          {needsHuman && job.stateReason && (
            <Alert
              tone={meta.group === 'failed' ? 'danger' : 'warning'}
              title={meta.group === 'failed' ? 'Why this job failed' : 'Why this job was escalated'}
              action={meta.group === 'attention' ? <Link to="/escalations" className="btn btn-sm">Review</Link> : undefined}
            >
              <span style={{ whiteSpace: 'pre-wrap' }}>{job.stateReason}</span>
            </Alert>
          )}

          {/* A human closed the PR without merging: finished, nothing broken. */}
          {prClosed && (
            <Alert tone="neutral" icon={<GitPullRequestClosed size={16} />} title="Pull request closed without merging">
              {job.stateReason || 'Someone closed the pull request.'}{' '}
              Use <strong>Regenerate fix</strong> below to try a different approach — it opens a new pull request.
            </Alert>
          )}

          {job.prUrl && (
            <Alert
              tone={prUnverified ? 'warning' : 'success'}
              icon={<GitPullRequest size={16} />}
              title={(status === 'PR_MERGED' ? 'Pull request merged' : status === 'PR_CLOSED' ? 'Pull request closed' : 'Pull request opened') + (prUnverified ? ' — not verified by tests' : '')}
            >
              <a href={job.prUrl} target="_blank" rel="noreferrer" className="link mono" style={{ wordBreak: 'break-all' }}>{job.prUrl}</a>
              {prUnverified && (
                <div style={{ marginTop: 4 }}>No test suite ran against this fix, so passing means nothing checked it. Review it by hand.</div>
              )}
            </Alert>
          )}
        </div>
      ) : null}

      <div className="grid-sidebar">
        <section className="panel" aria-labelledby="timeline-title">
          <div className="card-header">
            <div>
              <h2 className="card-title" id="timeline-title">Timeline</h2>
              <div className="card-subtitle">State changes and agent notes, oldest first</div>
            </div>
            {isRunning(status) && <span className="badge badge-info">Live</span>}
          </div>
          {events.length === 0 ? (
            <p className="muted" style={{ fontSize: 14 }}>
              No events recorded yet. Jobs created before the timeline existed have none.
            </p>
          ) : (
            <ol className="timeline" style={{ listStyle: 'none' }}>
              {events.map(e => {
                const isState = e.type === 'STATE_CHANGE';
                const isErr = e.type === 'ERROR';
                const toMeta = stateMeta(e.toState);
                const next = isState ? stateChanges[stateChanges.indexOf(e) + 1] : undefined;
                const spent = isState
                  ? duration(e.createdAt, next?.createdAt ?? (toMeta.terminal || !running ? null : nowIso))
                  : '';
                const dot = isErr ? 'var(--danger)' : toMeta.color;
                const fresh = initialEvents !== null && !initialEvents.has(e.id);
                return (
                  <li key={e.id} className={`timeline-item ${isState ? '' : 'minor'} ${isErr ? 'error' : ''} ${fresh ? 'event-new' : ''}`}>
                    <div className="timeline-dot" style={isState || isErr ? { borderColor: dot, ...(isErr ? { background: dot } : {}) } : undefined} />
                    <div className="timeline-head">
                      <span className="timeline-title">
                        {isState ? toMeta.label : isErr ? 'Error' : (e.message || 'Progress')}
                      </span>
                      <span className="timeline-meta">
                        <span className="mono">{e.actor}</span>
                        {spent && <>· <span className="tabular">{spent}</span></>}
                      </span>
                    </div>
                    <div className="timeline-time">{formatTime(e.createdAt, true)}</div>
                    {e.message && (isState || isErr) && <div className="timeline-body">{e.message}</div>}
                  </li>
                );
              })}
            </ol>
          )}
        </section>

        {/* Human feedback */}
        {canWrite && <section className="panel" style={{ position: 'sticky', top: 'calc(var(--header-h) + 16px)' }} aria-labelledby="regen-title">
          <h2 className="card-title" id="regen-title" style={{ marginBottom: 4 }}>
            <RefreshCw size={15} /> Regenerate fix
          </h2>
          <p className="card-subtitle" style={{ marginBottom: 16 }}>
            Not happy with the patch? Tell GitOracle how you'd fix it and it will run another cycle and open a new pull request.
          </p>

          <div aria-live="polite">
            {feedbackSent && (
              <div style={{ marginBottom: 14 }}>
                <Alert tone="success">Instructions sent. A new fix is on its way.</Alert>
              </div>
            )}
            {feedbackMutation.isError && (
              <div style={{ marginBottom: 14 }}>
                <Alert tone="danger">Couldn't send instructions: {errorMessage(feedbackMutation.error, 'try again')}.</Alert>
              </div>
            )}
          </div>

          <label className="form-label" htmlFor="feedback-instructions">Your instructions</label>
          <textarea
            id="feedback-instructions"
            className="form-textarea"
            value={instructions}
            onChange={e => setInstructions(e.target.value)}
            placeholder="e.g. Don't catch the exception — check for null before calling getId()."
            rows={5}
            onKeyDown={e => {
              if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && instructions.trim() && !feedbackMutation.isPending) {
                feedbackMutation.mutate(instructions);
              }
            }}
          />

          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 12, gap: 8 }}>
            <span className="muted hide-mobile" style={{ fontSize: 13 }}>
              <span className="kbd">⌘</span> <span className="kbd">Enter</span> to send
            </span>
            <button
              id="regenerate-fix-btn"
              className="btn btn-primary"
              disabled={!instructions.trim() || feedbackMutation.isPending}
              onClick={() => feedbackMutation.mutate(instructions)}
            >
              {feedbackMutation.isPending
                ? <><Loader2 size={14} className="spinner" /> Sending…</>
                : <><Send size={14} /> Regenerate fix</>}
            </button>
          </div>
        </section>}
      </div>

      {/* Every LLM call this job made, read from its Langfuse trace (one trace per job). */}
      <section className="panel" id="llm-trace" style={{ marginTop: 16, scrollMarginTop: 'calc(var(--header-h) + 16px)' }} aria-labelledby="trace-title">
        <div className="card-header">
          <div>
            <h2 className="card-title" id="trace-title"><Activity size={15} /> LLM trace</h2>
            <div className="card-subtitle">Every prompt and response the agents exchanged with the model, in order. Open a call to read it.</div>
          </div>
          {isRunning(status) && <span className="badge badge-info">Live</span>}
        </div>
        <TraceViewer jobId={job.id} live={isRunning(status)} />
      </section>
    </div>
  );
}
