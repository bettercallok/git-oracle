import { useCallback, useMemo, useRef, useState, type ReactNode } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { AnimatePresence, motion } from 'framer-motion';
import { useQuery } from '@tanstack/react-query';
import { ArrowRight, ArrowUp, Inbox, Search, ShieldAlert, Wand2, WifiOff, XCircle, X } from 'lucide-react';
import { apiClient } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { stateMeta, isRunning, isSucceeded, GROUPS, type StateGroup } from '../utils/jobState';
import { disclosure } from '../utils/motion';
import { formatNumber, formatTime, relativeTime, shortRepo } from '../utils/format';
import { useHeldOrder } from '../utils/useHeldOrder';
import { PageHeader, EmptyState, LoadingState, Metric } from '../components/ui';
import { StatusBadge } from '../components/JobStatus';
import { useChangeCount } from '../utils/useChangeCount';
import FixRequestForm from '../components/FixRequestForm';

// Field names as the API sends them (the AgentJob entity).
interface Job {
  id: string;
  repo: string;
  errorId?: string | null;
  stateReason?: string | null;
  state: string; // see utils/jobState.ts
  createdAt: string;
  tokenBudgetUsed?: number | null;
}

/** Counts over ALL the tenant's jobs; the list below is only the latest 50. */
interface JobStats {
  total: number;
  byState: Record<string, number>;
  /** Exactly what the escalation queue lists. */
  escalationsPending: number;
}

interface Escalation {
  id: string;
  job?: { id: string; repo: string; errorMessage?: string | null } | null;
  reason: string;
  confidenceScore: number | null;
  createdAt: string;
}

const fetchJobs = async (): Promise<Job[]> => (await apiClient.get('/jobs')).data;
const fetchStats = async (): Promise<JobStats> => (await apiClient.get('/jobs/stats')).data;
const fetchEscalations = async (): Promise<Escalation[]> => (await apiClient.get('/escalations')).data;

type Filter = 'all' | 'running' | 'succeeded' | 'escalated' | 'failed';

const FILTERS: { key: Filter; label: string; test: (s: string) => boolean }[] = [
  { key: 'all', label: 'All', test: () => true },
  { key: 'running', label: 'Running', test: isRunning },
  { key: 'succeeded', label: 'PR opened', test: isSucceeded },
  { key: 'escalated', label: 'Escalated', test: s => s === 'ESCALATED' },
  { key: 'failed', label: 'Failed', test: s => s === 'FAILED' },
];

/** How many escalations and failures the Needs review panel previews. */
const REVIEW_PREVIEW = 3;
const RECENT_COUNT = 6;

const jobId = (j: Job) => j.id;

const sumStates = (byState: Record<string, number>, test: (s: string) => boolean) =>
  Object.entries(byState).reduce((n, [state, c]) => (test(state) ? n + c : n), 0);

/**
 * What the job is about, from what the backend recorded: why it is in its
 * state, else the error it came from. Never a title made up from the id.
 */
function describe(job: Job): string {
  return job.stateReason || job.errorId || '';
}

/** A one-time background emphasis, replayed only when the job's state really changes. */
function useUpdateHighlight(state: string) {
  const changes = useChangeCount(state);
  // Two identical animations with different names: swapping restarts it.
  return changes > 0 ? `row-updated-${changes % 2}` : '';
}

/** Holds a list still while the pointer or keyboard focus is inside it. */
function holdHandlers(hold: () => void, release: () => void) {
  return {
    onPointerEnter: hold,
    onFocus: hold,
    onPointerLeave: (e: React.PointerEvent<HTMLElement>) => {
      if (!e.currentTarget.contains(document.activeElement)) release();
    },
    onBlur: (e: React.FocusEvent<HTMLElement>) => {
      if (!e.currentTarget.contains(e.relatedTarget as Node | null) && !e.currentTarget.matches(':hover')) release();
    },
  };
}

function NewActivityButton({ count, onShow }: { count: number; onShow: () => void }) {
  if (count === 0) return null;
  return (
    <button type="button" className="btn btn-sm new-activity" onClick={onShow}>
      <ArrowUp size={14} /> {count === 1 ? '1 new job' : `${count} new jobs`}
    </button>
  );
}

function ActivityRow({ job }: { job: Job }) {
  const highlight = useUpdateHighlight(job.state);
  const text = describe(job);
  return (
    <li className={`activity-row ${highlight}`} data-job-id={job.id}>
      <div className="activity-main">
        <Link to={`/job/${job.id}`} className="activity-title">{text || shortRepo(job.repo)}</Link>
        <div className="activity-meta">
          {text && <span className="truncate">{shortRepo(job.repo)}</span>}
          <span className="mono">{job.id.substring(0, 8)}</span>
          <span title={formatTime(job.createdAt, true)}>{relativeTime(job.createdAt)}</span>
        </div>
      </div>
      <StatusBadge state={job.state} />
    </li>
  );
}

function QueueRow({ job, onOpen }: { job: Job; onOpen: () => void }) {
  const highlight = useUpdateHighlight(job.state);
  return (
    <tr className={`clickable ${highlight}`} onClick={onOpen} data-job-id={job.id}>
      <td>
        <Link to={`/job/${job.id}`} className="mono link" onClick={(e) => e.stopPropagation()}>
          {job.id.substring(0, 8)}
        </Link>
      </td>
      <td className="cell-wrap">
        <div className="cell-primary">{describe(job) || shortRepo(job.repo)}</div>
        <div className="cell-sub truncate" title={job.repo}>{shortRepo(job.repo)}</div>
      </td>
      <td><StatusBadge state={job.state} /></td>
      <td className="num mono tabular">{job.tokenBudgetUsed ? formatNumber(job.tokenBudgetUsed) : '—'}</td>
      <td className="num" style={{ whiteSpace: 'nowrap' }} title={formatTime(job.createdAt, true)}>
        {relativeTime(job.createdAt)}
      </td>
    </tr>
  );
}

function Panel({ title, id, action, tone, children }: { title: string; id: string; action?: ReactNode; tone?: 'review'; children: ReactNode }) {
  return (
    <section className={`panel ${tone ? `panel-${tone}` : ''}`} aria-labelledby={id}>
      <div className="panel-head">
        <h2 className="section-title" id={id} tabIndex={-1} style={{ margin: 0 }}>{title}</h2>
        {action}
      </div>
      {children}
    </section>
  );
}

export default function JobFeed() {
  const { canWrite, activeOrganization } = useAuth();
  const navigate = useNavigate();
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');
  const [composerOpen, setComposerOpen] = useState(false);
  const composerTrigger = useRef<HTMLButtonElement>(null);
  const queueRef = useRef<HTMLDivElement>(null);
  const recentRef = useRef<HTMLUListElement>(null);

  const { data: jobs = [], isLoading, isError } = useQuery({
    queryKey: ['jobs'],
    queryFn: fetchJobs,
    refetchInterval: 2000, // live poll
  });
  const { data: stats } = useQuery({ queryKey: ['job-stats'], queryFn: fetchStats, refetchInterval: 2000 });
  // The same query (and key) as the Escalations page and the header count.
  const { data: escalations = [] } = useQuery({ queryKey: ['escalations'], queryFn: fetchEscalations, refetchInterval: 5000 });

  const counts = useMemo(() => {
    // The server's counts cover every job; the loaded list is only a fallback until they arrive.
    const byState: Record<string, number> = stats?.byState ?? jobs.reduce<Record<string, number>>(
      (m, j) => ({ ...m, [j.state]: (m[j.state] ?? 0) + 1 }), {});
    const byGroup = {} as Record<StateGroup, number>;
    for (const [state, n] of Object.entries(byState)) {
      const g = stateMeta(state).group;
      byGroup[g] = (byGroup[g] ?? 0) + n;
    }
    return {
      byGroup,
      total: stats?.total ?? jobs.length,
      running: sumStates(byState, isRunning),
      succeeded: sumStates(byState, isSucceeded),
      escalated: stats?.escalationsPending ?? escalations.length,
      failed: byState.FAILED ?? 0,
    };
  }, [stats, jobs, escalations.length]);

  // Escalated jobs aren't finished — a human may still send them back through.
  const finished = counts.succeeded + (counts.byGroup.failed ?? 0) + (counts.byGroup.closed ?? 0);
  const successRate = finished > 0 ? Math.round((counts.succeeded / finished) * 100) : null;

  const failedLoaded = useMemo(() => jobs.filter(j => j.state === 'FAILED'), [jobs]);

  // Recent activity and the queue each hold still while being read.
  const orgScope = activeOrganization?.id ?? '';
  const recent = useHeldOrder(jobs, jobId, orgScope);
  const queueSource = useMemo(() => {
    const f = FILTERS.find(x => x.key === filter)!;
    const q = query.trim().toLowerCase();
    return jobs.filter(j =>
      f.test(j.state) &&
      (!q || j.id.includes(q) || shortRepo(j.repo).toLowerCase().includes(q) || describe(j).toLowerCase().includes(q)),
    );
  }, [jobs, filter, query]);
  const queue = useHeldOrder(queueSource, jobId, `${orgScope}|${filter}|${query}`);

  const focusJob = (container: HTMLElement | null, id: string | null) => {
    if (!container || !id) return;
    requestAnimationFrame(() => container.querySelector<HTMLElement>(`[data-job-id="${id}"] a`)?.focus());
  };

  const closeComposer = useCallback(() => {
    setComposerOpen(false);
    composerTrigger.current?.focus();
  }, []);

  const showFailed = () => {
    setFilter('failed');
    queueRef.current?.scrollIntoView({ block: 'start' });
  };

  const orgName = activeOrganization?.name;

  return (
    <div>
      <PageHeader
        eyebrow={orgName ? `Jobs · ${orgName}` : 'Jobs'}
        title="Review desk"
        description="What needs a person first, then everything GitOracle is working on. Lists every job in this organisation, not only the active repository. Updates live."
        actions={canWrite ? (
          <button ref={composerTrigger} type="button" className="btn btn-primary" aria-expanded={composerOpen}
                  aria-controls="fix-composer" onClick={() => (composerOpen ? closeComposer() : setComposerOpen(true))}>
            {composerOpen ? <><X size={15} /> Close</> : <><Wand2 size={15} /> Ask to fix</>}
          </button>
        ) : undefined}
      />

      <AnimatePresence initial={false}>
        {composerOpen && (
          <motion.div id="fix-composer" key="composer" className="disclosure" {...disclosure}>
            <div className="composer-wrap">
              <FixRequestForm variant="inline" onCancel={closeComposer} />
            </div>
          </motion.div>
        )}
      </AnimatePresence>

      <div className="metric-strip" aria-label="Job counts">
        <Metric label="All jobs" value={formatNumber(counts.total)} detail={jobs.length < counts.total ? `latest ${jobs.length} listed below` : 'all listed below'} />
        <Metric label="Running now" value={counts.running} tone="info" detail="Investigating to testing" />
        <Metric label="Waiting on review" value={counts.escalated} tone={counts.escalated > 0 ? 'review' : undefined} detail="Escalated by an agent" />
        <Metric label="Failed" value={counts.failed} tone={counts.failed > 0 ? 'danger' : undefined} detail="All time" />
        <Metric label="Pull requests opened" value={formatNumber(counts.succeeded)} tone="success"
                detail={successRate === null ? 'No finished jobs yet' : `${successRate}% of finished jobs`} />
        {counts.total > 0 && (
          <div className="dist-bar metric-dist" role="img"
               aria-label={`Jobs by state: ${GROUPS.filter(g => counts.byGroup[g.group]).map(g => `${g.label} ${counts.byGroup[g.group]}`).join(', ')}`}>
            {GROUPS.filter(g => counts.byGroup[g.group]).map(g => (
              <span key={g.group} title={`${g.label}: ${counts.byGroup[g.group]}`}
                    style={{ flexGrow: counts.byGroup[g.group], background: g.color }} />
            ))}
          </div>
        )}
      </div>

      <div className="desk-grid">
        <Panel
          title="Needs review"
          id="needs-review"
          tone="review"
          action={escalations.length > 0 ? (
            <Link to="/escalations" className="link">All {escalations.length} escalations <ArrowRight size={13} style={{ display: 'inline' }} /></Link>
          ) : undefined}
        >
          <h3 className="panel-subhead"><ShieldAlert size={14} /> Escalated — approve or reject</h3>
          {escalations.length === 0 ? (
            <p className="panel-empty">Nothing escalated. When an agent stops short of a fix, the job waits here for a decision.</p>
          ) : (
            <>
              <ul className="review-list">
                {escalations.slice(0, REVIEW_PREVIEW).map(e => (
                  <li key={e.id} className="review-row">
                    <Link to={`/escalations?open=${e.id}`} className="review-title">{e.reason}</Link>
                    <div className="activity-meta">
                      <span className="truncate">{shortRepo(e.job?.repo) || 'Unknown repository'}</span>
                      <span>{e.confidenceScore == null ? 'No confidence reported' : `Confidence ${e.confidenceScore.toFixed(2)}`}</span>
                      <span title={formatTime(e.createdAt, true)}>{relativeTime(e.createdAt)}</span>
                    </div>
                  </li>
                ))}
              </ul>
              {escalations.length > REVIEW_PREVIEW && (
                <p className="panel-note">Showing {REVIEW_PREVIEW} of {escalations.length}, oldest last. <Link to="/escalations" className="link">Review them all</Link></p>
              )}
            </>
          )}

          <h3 className="panel-subhead"><XCircle size={14} /> Failed — read why, then retry or regenerate</h3>
          {failedLoaded.length === 0 ? (
            <p className="panel-empty">No failed jobs among the latest {jobs.length}.</p>
          ) : (
            <>
              <ul className="review-list">
                {failedLoaded.slice(0, REVIEW_PREVIEW).map(j => (
                  <li key={j.id} className="review-row failed">
                    <Link to={`/job/${j.id}`} className="review-title">{describe(j) || 'Failed without a recorded reason'}</Link>
                    <div className="activity-meta">
                      <span className="truncate">{shortRepo(j.repo)}</span>
                      <span className="mono">{j.id.substring(0, 8)}</span>
                      <span title={formatTime(j.createdAt, true)}>{relativeTime(j.createdAt)}</span>
                    </div>
                  </li>
                ))}
              </ul>
              <p className="panel-note">
                {failedLoaded.length} failed among the latest {jobs.length}.{' '}
                <button type="button" className="link-button" onClick={showFailed}>Show them in the queue</button>
              </p>
            </>
          )}
        </Panel>

        <Panel title="Recent activity" id="recent-activity"
               action={<NewActivityButton count={recent.newCount} onShow={() => { const id = recent.firstNewId; recent.showNew(); focusJob(recentRef.current, id); }} />}>
          {isLoading ? (
            <LoadingState label="Loading jobs…" />
          ) : recent.displayed.length === 0 ? (
            <p className="panel-empty">No jobs yet.</p>
          ) : (
            <ul className="activity-list" ref={recentRef} {...holdHandlers(recent.hold, recent.release)}>
              {recent.displayed.slice(0, RECENT_COUNT).map(job => <ActivityRow key={job.id} job={job} />)}
            </ul>
          )}
        </Panel>
      </div>

      <section className="table-container" ref={queueRef} aria-labelledby="queue-title" style={{ scrollMarginTop: 80 }}>
        <div className="table-toolbar">
          <div style={{ display: 'flex', alignItems: 'baseline', gap: 12, flexWrap: 'wrap' }}>
            <h2 className="section-title" id="queue-title" style={{ margin: 0 }}>Queue</h2>
            <span className="muted" style={{ fontSize: 13 }}>
              {counts.total > jobs.length ? `Latest ${jobs.length} of ${formatNumber(counts.total)} jobs` : `${jobs.length} jobs`} · search covers these only
            </span>
          </div>
          <div className="input-wrap" style={{ width: 280, maxWidth: '100%' }}>
            <Search size={14} className="input-icon" />
            <input
              className="form-input"
              style={{ height: 36, fontSize: 14 }}
              placeholder="Search by job, repo or reason"
              value={query}
              onChange={e => setQuery(e.target.value)}
              aria-label="Search loaded jobs"
            />
          </div>
        </div>
        <div className="table-toolbar" style={{ paddingTop: 10, paddingBottom: 10 }}>
          <div className="chip-group" role="group" aria-label="Filter jobs">
            {FILTERS.map(f => {
              const n = f.key === 'all' ? jobs.length : jobs.filter(j => f.test(j.state)).length;
              return (
                <button key={f.key} type="button" aria-pressed={filter === f.key}
                        className={`chip ${filter === f.key ? 'active' : ''}`} onClick={() => setFilter(f.key)}>
                  {f.label} <span className="chip-count">{n}</span>
                </button>
              );
            })}
          </div>
          <NewActivityButton count={queue.newCount} onShow={() => { const id = queue.firstNewId; queue.showNew(); focusJob(queueRef.current, id); }} />
        </div>

        {isLoading && <LoadingState label="Loading jobs…" />}
        {isError && (
          <EmptyState
            icon={<WifiOff size={20} />}
            title="Can't reach the API gateway"
            description="Check that the gateway is running on the URL in VITE_API_URL. This page retries every two seconds."
          />
        )}
        {!isLoading && !isError && jobs.length === 0 && (
          <EmptyState
            icon={<Inbox size={20} />}
            tone="accent"
            title="No jobs yet"
            description="Describe a bug in plain English, or send a GitHub webhook, and GitOracle will start investigating."
            action={canWrite ? <Link to="/fix" className="btn btn-primary"><Wand2 size={15} /> Ask to fix</Link> : undefined}
          />
        )}
        {!isLoading && !isError && jobs.length > 0 && queue.displayed.length === 0 && (
          <EmptyState icon={<Search size={20} />} title="No matching jobs" description="Try a different filter or search term. Search covers the loaded jobs only." />
        )}
        {!isLoading && !isError && queue.displayed.length > 0 && (
          <div className="table-scroll" {...holdHandlers(queue.hold, queue.release)}>
            <table className="table">
              <thead>
                <tr>
                  <th scope="col">Job</th>
                  <th scope="col">What happened</th>
                  <th scope="col">Status</th>
                  <th scope="col" className="num">Tokens</th>
                  <th scope="col" className="num">Started</th>
                </tr>
              </thead>
              <tbody>
                {queue.displayed.map(job => (
                  <QueueRow key={job.id} job={job} onOpen={() => navigate(`/job/${job.id}`)} />
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
}
