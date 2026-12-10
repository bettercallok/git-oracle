import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { AnimatePresence, motion } from 'framer-motion';
import { Check, ChevronRight, Loader2, ShieldCheck, WifiOff, X } from 'lucide-react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { apiClient } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { DURATION, EASE_STRUCTURAL, disclosure, usePrefersReducedMotion } from '../utils/motion';
import { errorMessage, formatTime, relativeTime, shortRepo } from '../utils/format';
import { PageHeader, Alert, EmptyState, LoadingState, Metric } from '../components/ui';

interface Job {
  id: string;
  repo: string;
  errorMessage: string;
}

interface Escalation {
  id: string;
  job: Job | null;
  reason: string;
  // Null when the escalating agent had no confidence to report (a crash, a
  // rate limit) — not a score of zero.
  confidenceScore: number | null;
  status: string;
  createdAt: string;
}

type Action = 'approve' | 'reject';

/** A resolved row kept briefly, without controls, so its outcome can be read before it leaves. */
interface Snapshot {
  escalation: Escalation;
  action: Action;
  index: number;
}

/** How long a resolved row stays to show its outcome (plan: ~500 ms), before a 240 ms fade. */
const SNAPSHOT_MS = 500;

const fetchEscalations = async (): Promise<Escalation[]> => (await apiClient.get('/escalations')).data;

const hasConfidence = (e: Escalation): e is Escalation & { confidenceScore: number } =>
  typeof e.confidenceScore === 'number';

const confidenceTone = (c: number) => (c >= 0.7 ? 'var(--success)' : c >= 0.4 ? 'var(--warning)' : 'var(--danger)');
const confidenceWord = (c: number) => (c >= 0.7 ? 'high' : c >= 0.4 ? 'medium' : 'low');

const OUTCOME: Record<Action, { label: string; notice: (id: string) => string }> = {
  approve: {
    label: 'Approved — the job is back at planning',
    notice: id => `Approved ${id.substring(0, 8)}. The job is back at planning — follow it from Jobs.`,
  },
  reject: {
    label: "Rejected — the job won't be retried",
    notice: id => `Rejected ${id.substring(0, 8)}. The job won't be retried.`,
  },
};

const without = <T,>(record: Record<string, T>, key: string) => {
  const next = { ...record };
  delete next[key];
  return next;
};

export default function EscalationQueue() {
  const { canWrite } = useAuth();
  const queryClient = useQueryClient();
  const reducedMotion = usePrefersReducedMotion();
  const [searchParams] = useSearchParams();

  const { data: escalations = [], isLoading, isError } = useQuery({
    queryKey: ['escalations'],
    queryFn: fetchEscalations,
    refetchInterval: 5000,
  });

  // Opened from the Jobs page's preview with ?open=<id>.
  const [open, setOpen] = useState<Set<string>>(() => new Set(searchParams.getAll('open')));
  const [pending, setPending] = useState<Record<string, Action>>({});
  const [rowErrors, setRowErrors] = useState<Record<string, string>>({});
  const [snapshots, setSnapshots] = useState<Record<string, Snapshot>>({});
  // Resolved here, so a poll that left before the decision can't bring the row back.
  const [resolved, setResolved] = useState<Set<string>>(() => new Set());
  const [notice, setNotice] = useState<{ kind: 'success' | 'error'; text: string } | null>(null);
  const timers = useRef<number[]>([]);
  const headingRef = useRef<HTMLHeadingElement>(null);

  useEffect(() => () => timers.current.forEach(t => window.clearTimeout(t)), []);

  const displayed = useMemo(() => {
    const rows: { escalation: Escalation; outcome?: Action }[] =
      escalations.filter(e => !resolved.has(e.id)).map(escalation => ({ escalation }));
    for (const s of Object.values(snapshots).sort((a, b) => a.index - b.index)) {
      rows.splice(Math.min(s.index, rows.length), 0, { escalation: s.escalation, outcome: s.action });
    }
    return rows;
  }, [escalations, resolved, snapshots]);

  const focusToggle = (id: string | undefined) => {
    requestAnimationFrame(() => {
      const target = id ? document.getElementById(`esc-toggle-${id}`) : null;
      (target ?? headingRef.current)?.focus();
    });
  };

  const toggle = (id: string) => setOpen(prev => {
    const next = new Set(prev);
    if (next.has(id)) next.delete(id); else next.add(id);
    return next;
  });

  const resolve = async (escalation: Escalation, action: Action) => {
    const id = escalation.id;
    if (pending[id]) return;
    setPending(p => ({ ...p, [id]: action }));
    setRowErrors(r => without(r, id));
    setNotice(null);
    const live = displayed.filter(r => !r.outcome);
    const index = live.findIndex(r => r.escalation.id === id);
    const nextId = (live[index + 1] ?? live[index - 1])?.escalation.id;
    try {
      await apiClient.post(`/escalations/${id}/resolve`, { action });
      // Confirmed. Stop any poll already in flight, then drop the row everywhere
      // that reads this key (the header count too).
      await queryClient.cancelQueries({ queryKey: ['escalations'] });
      queryClient.setQueryData<Escalation[]>(['escalations'], old => old?.filter(e => e.id !== id));
      setResolved(prev => new Set(prev).add(id));
      setNotice({ kind: 'success', text: OUTCOME[action].notice(id) });
      if (reducedMotion) {
        focusToggle(nextId);
      } else {
        setSnapshots(s => ({ ...s, [id]: { escalation, action, index: Math.max(index, 0) } }));
        focusToggle(id); // the row's own toggle, while its outcome shows
        timers.current.push(window.setTimeout(() => {
          setSnapshots(s => without(s, id));
          focusToggle(nextId);
        }, SNAPSHOT_MS));
      }
    } catch (err) {
      // 409 means the server refused on purpose (already resolved, or the job
      // already has a PR): the row stays, with the server's own words.
      const text = errorMessage(err, 'Request failed');
      setRowErrors(r => ({ ...r, [id]: text }));
      setNotice({ kind: 'error', text: `Couldn't ${action} ${id.substring(0, 8)}: ${text}` });
    } finally {
      setPending(p => without(p, id));
      queryClient.invalidateQueries({ queryKey: ['escalations'] });
      queryClient.invalidateQueries({ queryKey: ['job-stats'] });
      queryClient.invalidateQueries({ queryKey: ['jobs'] });
    }
  };

  const waiting = escalations.filter(e => !resolved.has(e.id));
  const scored = waiting.filter(hasConfidence);
  const avgConfidence = scored.length > 0 ? scored.reduce((s, e) => s + e.confidenceScore, 0) / scored.length : null;
  const oldest = waiting.reduce<string | null>((o, e) => (!o || e.createdAt < o ? e.createdAt : o), null);

  return (
    <div>
      <PageHeader
        title="Escalations"
        description="Jobs an agent stopped on — low confidence, a guardrail block, or an error. Open one to read why, then approve it to send it back through planning, or reject it."
      />

      <div className="metric-strip metric-strip-3" aria-label="Escalation counts">
        <Metric label="Waiting for review" value={waiting.length} tone={waiting.length ? 'review' : undefined} />
        <Metric label="Average confidence" value={avgConfidence === null ? '—' : avgConfidence.toFixed(2)}
                detail={scored.length === 0 ? 'No scored escalations' : `Across ${scored.length} with a score`} />
        <Metric label="Oldest waiting" value={oldest ? relativeTime(oldest).replace(' ago', '') : '—'}
                detail={oldest ? formatTime(oldest) : 'Queue is empty'} />
      </div>

      {/* Outside the rows, so the outcome stays readable after its row has gone. */}
      <div aria-live="polite" role="status">
        {notice && (
          <div style={{ marginBottom: 16 }}>
            <Alert tone={notice.kind === 'error' ? 'danger' : 'success'} role="status"
                   action={<button className="btn btn-ghost btn-sm btn-icon" onClick={() => setNotice(null)} aria-label="Dismiss"><X size={14} /></button>}>
              {notice.text}
            </Alert>
          </div>
        )}
      </div>

      <section aria-labelledby="esc-heading">
        <h2 id="esc-heading" ref={headingRef} tabIndex={-1} className="section-title">Waiting for a decision</h2>
        {isLoading && <div className="panel"><LoadingState label="Loading escalations…" /></div>}
        {isError && (
          <div className="panel">
            <EmptyState icon={<WifiOff size={20} />} title="Can't reach the API gateway" description="Retrying every five seconds." />
          </div>
        )}
        {!isLoading && !isError && displayed.length === 0 && (
          <div className="panel">
            <EmptyState
              icon={<ShieldCheck size={20} />}
              tone="success"
              title="Nothing to review"
              description="When an agent isn't confident enough to continue, the job lands here for a human decision."
            />
          </div>
        )}
        {/* Mounted even when empty, so the last resolved row can still fade out. */}
        {!isLoading && !isError && (
          <ul className="esc-list">
            <AnimatePresence initial={false}>
              {displayed.map(({ escalation: esc, outcome }) => {
                const isOpen = open.has(esc.id) && !outcome;
                const busy = pending[esc.id];
                const panelId = `esc-panel-${esc.id}`;
                return (
                  <motion.li
                    key={esc.id}
                    className={`esc-row ${outcome ? 'resolved' : ''}`}
                    initial={false}
                    exit={{ opacity: 0, height: 0, transition: { duration: DURATION.close, ease: EASE_STRUCTURAL } }}
                  >
                    <div className="esc-head">
                      <button
                        id={`esc-toggle-${esc.id}`}
                        type="button"
                        className="esc-toggle"
                        aria-expanded={isOpen}
                        aria-controls={panelId}
                        onClick={() => !outcome && toggle(esc.id)}
                        aria-disabled={!!outcome}
                      >
                        <ChevronRight size={16} className="esc-chevron" aria-hidden="true" />
                        <span className="esc-summary">
                          <span className="esc-title">{esc.reason || 'No reason recorded'}</span>
                          <span className="activity-meta">
                            <span className="truncate">{shortRepo(esc.job?.repo) || 'Unknown repository'}</span>
                            <span title={formatTime(esc.createdAt, true)}>{relativeTime(esc.createdAt)}</span>
                            <span>
                              {hasConfidence(esc)
                                ? `Confidence ${esc.confidenceScore.toFixed(2)} (${confidenceWord(esc.confidenceScore)})`
                                : 'No confidence reported'}
                            </span>
                          </span>
                        </span>
                      </button>
                      {outcome ? (
                        <span className={`badge ${outcome === 'approve' ? 'badge-success' : 'badge-neutral'}`}>{OUTCOME[outcome].label}</span>
                      ) : busy ? (
                        <span className="badge badge-neutral no-dot"><Loader2 size={12} className="spinner" /> {busy === 'approve' ? 'Approving…' : 'Rejecting…'}</span>
                      ) : null}
                    </div>

                    {/* Re-keyed once resolved, so the details (and their buttons) go at
                        once instead of staying clickable through a closing animation. */}
                    <AnimatePresence initial={false} key={outcome ? 'resolved' : 'open'}>
                      {isOpen && (
                        <motion.div key="panel" id={panelId} className="disclosure" {...disclosure}>
                          <div className="esc-body">
                            {esc.job?.errorMessage && (
                              <div className="esc-field">
                                <div className="esc-label">Original error</div>
                                <div className="esc-text">{esc.job.errorMessage}</div>
                              </div>
                            )}
                            <div className="esc-facts">
                              {esc.job?.id && (
                                <Link to={`/job/${esc.job.id}`} className="link">Open job {esc.job.id.substring(0, 8)}</Link>
                              )}
                              {hasConfidence(esc) && (
                                <div className="esc-confidence">
                                  <span className="muted">Confidence</span>
                                  <div className="meter" style={{ width: 120 }} aria-hidden="true">
                                    <div style={{ width: `${Math.max(0, Math.min(1, esc.confidenceScore)) * 100}%`, background: confidenceTone(esc.confidenceScore) }} />
                                  </div>
                                  <span className="mono">{esc.confidenceScore.toFixed(2)}</span>
                                </div>
                              )}
                            </div>
                            {rowErrors[esc.id] && (
                              <Alert tone="danger" title="The server didn't accept that decision">{rowErrors[esc.id]}</Alert>
                            )}
                            {canWrite && (
                              <div className="esc-actions">
                                <button type="button" disabled={!!busy} className="btn btn-danger" onClick={() => resolve(esc, 'reject')}>
                                  {busy === 'reject' ? <Loader2 size={14} className="spinner" /> : <X size={14} />} {busy === 'reject' ? 'Rejecting…' : 'Reject'}
                                </button>
                                <button type="button" disabled={!!busy} className="btn btn-success" onClick={() => resolve(esc, 'approve')}>
                                  {busy === 'approve' ? <Loader2 size={14} className="spinner" /> : <Check size={14} />} {busy === 'approve' ? 'Approving…' : 'Approve and re-plan'}
                                </button>
                              </div>
                            )}
                          </div>
                        </motion.div>
                      )}
                    </AnimatePresence>
                  </motion.li>
                );
              })}
            </AnimatePresence>
          </ul>
        )}
      </section>
    </div>
  );
}
