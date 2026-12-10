import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useParams, useSearchParams, useNavigate, useLocation, Link } from 'react-router-dom';
import { motion, AnimatePresence } from 'framer-motion';
import { useQuery, useMutation } from '@tanstack/react-query';
import {
  FileCode2, Loader2, AlertCircle, Copy, Check, ChevronRight, Send, Wand2,
  ExternalLink, Sparkles, Info, AlertTriangle, ChevronsDownUp, ChevronsUpDown,
} from 'lucide-react';
import { apiClient } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { errorMessage } from '../utils/format';
import { PageHeader, Alert, EmptyState, LoadingState, Avatar } from '../components/ui';
import { DURATION, EASE_STRUCTURAL, fadeState, reveal } from '../utils/motion';
import type { JobCreatedState } from '../components/FixRequestForm';

interface CommitFile {
  filename: string;
  status: 'added' | 'modified' | 'removed' | 'renamed' | string;
  additions: number;
  deletions: number;
  changes: number;
  patch: string | null;
}

interface CommitDiff {
  sha: string;
  shortSha: string;
  repo: string;
  message: string;
  shortMessage: string;
  author: string;
  authorEmail: string;
  date: string | null;
  additions: number;
  deletions: number;
  totalChanges: number;
  filesChanged: number;
  files: CommitFile[];
}

interface ChatMessage {
  role: 'user' | 'assistant';
  content: string;
  suggestedAction?: string;
  isError?: boolean;
}

function absDate(iso: string | null): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleString(undefined, {
    month: 'short', day: 'numeric', year: 'numeric',
    hour: '2-digit', minute: '2-digit',
  });
}

function useCopy() {
  const [copied, setCopied] = useState(false);
  const copy = async (text: string) => {
    await navigator.clipboard.writeText(text);
    setCopied(true);
    setTimeout(() => setCopied(false), 1600);
  };
  return { copied, copy };
}

// ─── Diff ─────────────────────────────────────────────────────────────────────

type DiffKind = 'add' | 'del' | 'hunk' | 'meta' | '';

/**
 * Classifies each patch line and gives it its real line number — the new
 * file's for added and context lines, the old file's for removed ones — by
 * following the `@@ -a,b +c,d @@` hunk headers.
 */
function numberPatch(patch: string): { line: string; kind: DiffKind; no: number | null }[] {
  let oldNo = 0;
  let newNo = 0;
  return patch.split('\n').map(line => {
    if (line.startsWith('@@')) {
      const m = line.match(/^@@ -(\d+)(?:,\d+)? \+(\d+)/);
      if (m) { oldNo = Number(m[1]); newNo = Number(m[2]); }
      return { line, kind: 'hunk' as const, no: null };
    }
    if (line.startsWith('---') || line.startsWith('+++')) return { line, kind: 'meta' as const, no: null };
    if (line.startsWith('+')) return { line, kind: 'add' as const, no: newNo++ };
    if (line.startsWith('-')) return { line, kind: 'del' as const, no: oldNo++ };
    if (line.startsWith('\\')) return { line, kind: 'meta' as const, no: null }; // "\ No newline at end of file"
    oldNo++;
    return { line, kind: '' as const, no: newNo++ };
  });
}

function DiffLine({ line, kind, no }: { line: string; kind: DiffKind; no: number | null }) {
  return (
    <div className={`diff-line ${kind}`}>
      <span className="ln">{no ?? ''}</span>
      <pre>{line || ' '}</pre>
    </div>
  );
}

const KNOWN_STATUS = ['added', 'removed', 'modified', 'renamed'];

/** Lines rendered before "Show all": enough to read, few enough to open instantly. */
const LINE_CAP = 400;

function FileDiffCard({ file, expanded, onToggle }: { file: CommitFile; expanded: boolean; onToggle: () => void }) {
  const { copied, copy } = useCopy();
  const [showAll, setShowAll] = useState(false);
  const lines = useMemo(() => (file.patch ? numberPatch(file.patch) : []), [file.patch]);
  const shown = showAll ? lines : lines.slice(0, LINE_CAP);
  const panelId = `diff-${useId()}`;

  return (
    <div className="file-diff">
      {/* Disclosure and copy are sibling buttons: a button can't hold another one. */}
      <div className={`file-diff-header ${expanded ? 'expanded' : ''}`}>
        <button type="button" className="file-diff-toggle" onClick={onToggle} aria-expanded={expanded} aria-controls={panelId}>
          <ChevronRight size={14} className="file-diff-chevron" aria-hidden="true" />
          <FileCode2 size={14} className="muted" aria-hidden="true" />
          <span className="file-diff-name" title={file.filename}>{file.filename}</span>
          <span className={`file-status ${KNOWN_STATUS.includes(file.status) ? file.status : 'other'}`}>{file.status}</span>
          {file.additions > 0 && <span className="diff-stat add">+{file.additions}</span>}
          {file.deletions > 0 && <span className="diff-stat del">−{file.deletions}</span>}
        </button>
        {file.patch && (
          <button
            type="button"
            className="btn btn-ghost btn-sm btn-icon"
            style={{ color: copied ? 'var(--success)' : undefined, marginRight: 6 }}
            onClick={() => copy(file.patch!)}
            title="Copy diff"
            aria-label={copied ? `Copied the diff of ${file.filename}` : `Copy diff of ${file.filename}`}
          >
            {copied ? <Check size={14} /> : <Copy size={14} />}
          </button>
        )}
      </div>

      <AnimatePresence initial={false}>
        {expanded && (
          <motion.div key="diff" id={panelId} {...reveal}>
            {file.patch ? (
              <div className="diff-body">
                {shown.map((l, i) => <DiffLine key={i} {...l} />)}
                {lines.length > shown.length && (
                  <div className="diff-more">
                    <button type="button" className="btn btn-sm" onClick={() => setShowAll(true)}>
                      Show all {lines.length.toLocaleString()} lines
                    </button>
                    <span className="muted">{(lines.length - shown.length).toLocaleString()} more not shown yet</span>
                  </div>
                )}
              </div>
            ) : (
              <div className="muted" style={{ padding: '14px 18px', fontSize: 14 }}>
                No diff to show — the file is binary, too large, or only renamed.
              </div>
            )}
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  );
}

// ─── Chat ─────────────────────────────────────────────────────────────────────

const actionConfig: Record<string, { icon: React.ReactNode; label: string; badge: string }> = {
  FIX: { icon: <Wand2 size={12} />, label: 'Suggests a fix', badge: 'badge-success' },
  INVESTIGATE: { icon: <AlertTriangle size={12} />, label: 'Worth investigating', badge: 'badge-warning' },
  NONE: { icon: <Info size={12} />, label: 'Informational', badge: 'badge-info' },
};

function ChatBubble({ msg, repo, sha, shortMessage }: { msg: ChatMessage; repo: string; sha: string; shortMessage: string }) {
  const { canWrite } = useAuth();
  const navigate = useNavigate();
  const isUser = msg.role === 'user';
  const action = msg.suggestedAction && actionConfig[msg.suggestedAction];

  return (
    <motion.div {...fadeState} className={`chat-row ${isUser ? 'user' : ''}`}>
      <div className={`chat-bubble ${msg.isError ? 'error' : ''}`}>{msg.content}</div>
      {action && !isUser && (
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <span className={`badge ${action.badge}`}>{action.icon} {action.label}</span>
          {msg.suggestedAction === 'FIX' && canWrite && (
            <button
              className="btn btn-sm"
              onClick={() => navigate(
                `/fix?commitSha=${sha}&issueDescription=${encodeURIComponent(`Fix issue in commit ${sha.slice(0, 7)}: ${shortMessage}`)}&repo=${encodeURIComponent(repo)}`
              )}
            >
              <Wand2 size={13} /> Open as a fix job
            </button>
          )}
        </div>
      )}
    </motion.div>
  );
}

const STARTER_QUESTIONS = [
  'What does this commit do?',
  'Could this introduce a regression?',
  'What tests should cover this?',
  'Any security concerns?',
];

// ─── Page ─────────────────────────────────────────────────────────────────────

type Tab = 'diff' | 'chat';

export default function CommitDetail() {
  // Asking the analyst and starting a job both spend LLM tokens, so viewers can do neither.
  const { canWrite } = useAuth();
  const { sha } = useParams<{ sha: string }>();
  const [searchParams] = useSearchParams();
  const repo = searchParams.get('repo') ?? '';
  const navigate = useNavigate();
  // Where the explorer was (its page of history), so Back returns there.
  const backTo = (useLocation().state as { from?: string } | null)?.from ?? '/commits';
  const jobButtonRef = useRef<HTMLButtonElement>(null);

  const [activeTab, setActiveTab] = useState<Tab>('diff');
  const { copied, copy } = useCopy();
  const [question, setQuestion] = useState('');
  const [chatHistory, setChatHistory] = useState<ChatMessage[]>([]);
  const [collapsed, setCollapsed] = useState<Set<string>>(new Set());

  // Job trigger modal
  const [showJobModal, setShowJobModal] = useState(false);
  const [jobInstruction, setJobInstruction] = useState('');
  const [isSubmittingJob, setIsSubmittingJob] = useState(false);
  const [jobError, setJobError] = useState('');

  const chatBottomRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);

  const { data: commit, isLoading, isError, error } = useQuery<CommitDiff>({
    queryKey: ['commit-diff', sha, repo],
    queryFn: async () => {
      const res = await apiClient.get(`/commits/${sha}/diff`, { params: { repo } });
      return res.data;
    },
    enabled: !!sha && !!repo,
    staleTime: 5 * 60 * 1000,
  });

  useEffect(() => {
    chatBottomRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }, [chatHistory]);

  // Escape closes the modal.
  useEffect(() => {
    if (!showJobModal) return;
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape' && !isSubmittingJob) closeJobModal(); };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [showJobModal, isSubmittingJob]);

  const analyzeMutation = useMutation({
    mutationFn: async (q: string) => {
      const res = await apiClient.post(`/commits/${sha}/analyze`, {
        question: q,
        chatHistory: chatHistory.map(m => ({ role: m.role, content: m.content })),
      }, { params: { repo } });
      return res.data as { answer: string; suggested_action: string };
    },
    onSuccess: (data) => {
      setChatHistory(prev => [...prev, { role: 'assistant', content: data.answer, suggestedAction: data.suggested_action }]);
    },
    onError: (err) => {
      setChatHistory(prev => [...prev, {
        role: 'assistant',
        content: errorMessage(err, 'The commit analyst isn\'t available right now.'),
        isError: true,
      }]);
    },
  });

  const handleSend = () => {
    const q = question.trim();
    if (!q || analyzeMutation.isPending) return;
    setChatHistory(prev => [...prev, { role: 'user', content: q }]);
    setQuestion('');
    analyzeMutation.mutate(q);
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSend();
    }
  };

  function closeJobModal() {
    setShowJobModal(false);
    jobButtonRef.current?.focus();
  }

  const submitJob = async () => {
    if (!jobInstruction.trim() || isSubmittingJob) return;
    setIsSubmittingJob(true);
    setJobError('');
    try {
      const { data } = await apiClient.post('/trigger', {
        repoUrl: repo.startsWith('http') ? repo : `https://github.com/${repo}`,
        issueDescription: jobInstruction.trim(),
        targetRepo: repo
      });
      const state: JobCreatedState = { jobCreated: { investigateFirst: true } };
      navigate(`/job/${data.jobId}`, { state });
    } catch (e) {
      setJobError(errorMessage(e, 'Couldn\'t start the job.'));
      setIsSubmittingJob(false);
    }
  };

  if (!sha || !repo) {
    return (
      <div className="card">
        <EmptyState
          icon={<AlertCircle size={20} />}
          title="Missing commit or repository"
          description="This link needs both a commit SHA and a ?repo= parameter."
          action={<Link to="/commits" className="btn">Back to commits</Link>}
        />
      </div>
    );
  }

  if (isLoading) return <LoadingState label="Loading commit…" />;

  if (isError || !commit) {
    return (
      <div>
        <PageHeader backTo={backTo} backLabel="Commits" title="Commit unavailable" />
        <Alert tone="danger" title="Couldn't load this commit">{errorMessage(error, 'Unknown error')}</Alert>
      </div>
    );
  }

  const [subject, ...bodyLines] = commit.message.split('\n');
  const body = bodyLines.join('\n').trim();
  const allCollapsed = commit.files.length > 0 && commit.files.every(f => collapsed.has(f.filename));
  const answers = chatHistory.filter(m => m.role === 'assistant').length;

  return (
    <div>
      <PageHeader
        backTo={backTo}
        backLabel="Commits"
        title={<span className="commit-title">{subject}</span>}
        actions={canWrite ? (
          <button
            ref={jobButtonRef}
            className="btn btn-primary"
            onClick={() => {
              setJobInstruction(`Fix issue from commit ${commit.shortSha}: ${commit.shortMessage}`);
              setJobError('');
              setShowJobModal(true);
            }}
          >
            <Wand2 size={15} /> Start a fix job
          </button>
        ) : undefined}
      />

      <div className="card" style={{ marginBottom: 16 }}>
        {body && (
          <pre style={{ fontFamily: 'var(--font)', whiteSpace: 'pre-wrap', color: 'var(--text-secondary)', fontSize: '0.9rem', lineHeight: 1.6, marginBottom: 16 }}>
            {body}
          </pre>
        )}
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: '10px 22px', fontSize: '0.86rem' }}>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
            <Avatar name={commit.author} seed={commit.authorEmail} size={22} />
            <span style={{ color: 'var(--text-primary)', fontWeight: 500 }}>{commit.author}</span>
            <span className="muted">committed {absDate(commit.date)}</span>
          </span>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <button className="btn btn-sm mono" onClick={() => copy(sha)} title="Copy full SHA" style={{ color: 'var(--accent)' }}>
              {copied ? <Check size={12} color="var(--success)" /> : <Copy size={12} />} {commit.shortSha}
            </button>
            <a href={`https://github.com/${repo}/commit/${sha}`} target="_blank" rel="noreferrer"
               className="btn btn-ghost btn-sm btn-icon" title="View on GitHub" aria-label="View on GitHub">
              <ExternalLink size={13} />
            </a>
          </span>
          <span className="mono muted">{repo}</span>
          <span style={{ marginLeft: 'auto', display: 'inline-flex', gap: 10, alignItems: 'center' }}>
            <span className="muted">{commit.filesChanged} file{commit.filesChanged !== 1 ? 's' : ''}</span>
            <span className="diff-stat add">+{commit.additions}</span>
            <span className="diff-stat del">−{commit.deletions}</span>
          </span>
        </div>
      </div>

      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12, marginBottom: 14, flexWrap: 'wrap' }}>
        <div className="segmented" role="tablist" aria-label="Commit views">
          <button role="tab" aria-controls="commit-tab-diff" aria-selected={activeTab === 'diff'} className={`segmented-item ${activeTab === 'diff' ? 'active' : ''}`} onClick={() => setActiveTab('diff')}>
            <FileCode2 size={14} /> Files changed <span className="segmented-count">{commit.filesChanged}</span>
          </button>
          <button role="tab" aria-controls="commit-tab-chat" aria-selected={activeTab === 'chat'} className={`segmented-item ${activeTab === 'chat' ? 'active' : ''}`} onClick={() => setActiveTab('chat')}>
            <Sparkles size={14} /> Ask the analyst {answers > 0 && <span className="segmented-count">{answers}</span>}
          </button>
        </div>
        {activeTab === 'diff' && commit.files.length > 1 && (
          <button className="btn btn-ghost btn-sm" onClick={() => setCollapsed(allCollapsed ? new Set() : new Set(commit.files.map(f => f.filename)))}>
            {allCollapsed ? <><ChevronsUpDown size={14} /> Expand all</> : <><ChevronsDownUp size={14} /> Collapse all</>}
          </button>
        )}
      </div>

      {/* One tab at a time, swapped at once with a short fade: no wait-mode handoff. */}
      <AnimatePresence initial={false}>
        {activeTab === 'diff' && (
          <motion.div key="diff" id="commit-tab-diff" role="tabpanel" aria-label="Files changed" {...reveal}>
            {commit.files.length === 0 ? (
              <div className="card"><EmptyState icon={<FileCode2 size={20} />} title="No file changes" description="GitHub returned no diff for this commit." /></div>
            ) : (
              commit.files.map(file => (
                <FileDiffCard
                  key={file.filename}
                  file={file}
                  expanded={!collapsed.has(file.filename)}
                  onToggle={() => setCollapsed(prev => {
                    const next = new Set(prev);
                    if (next.has(file.filename)) next.delete(file.filename); else next.add(file.filename);
                    return next;
                  })}
                />
              ))
            )}
          </motion.div>
        )}

        {activeTab === 'chat' && (
          <motion.div key="chat" id="commit-tab-chat" role="tabpanel" aria-label="Ask the analyst" {...reveal}>
            <div className="card flush chat-panel">
              <div className="chat-messages">
                {chatHistory.length === 0 && (
                  <EmptyState
                    icon={<Sparkles size={20} />}
                    tone="accent"
                    title="Ask about this commit"
                    description="The analyst reads the full diff before answering. The conversation isn't saved."
                    action={canWrite && STARTER_QUESTIONS.map(q => (
                      <button key={q} className="suggestion" onClick={() => { setQuestion(q); inputRef.current?.focus(); }}>{q}</button>
                    ))}
                  />
                )}

                {chatHistory.map((msg, i) => (
                  <ChatBubble key={i} msg={msg} repo={repo} sha={sha} shortMessage={commit.shortMessage} />
                ))}

                {analyzeMutation.isPending && (
                  <motion.div {...fadeState} className="chat-row" role="status">
                    <div className="chat-bubble" style={{ display: 'flex', alignItems: 'center', gap: 8, color: 'var(--text-muted)' }}>
                      <Loader2 size={14} className="spinner" /> Reading the diff…
                    </div>
                  </motion.div>
                )}
                <div ref={chatBottomRef} />
              </div>

              {!canWrite ? (
                <div className="chat-composer status-hint">Viewers can't ask the analyst. Ask an admin if you need more access.</div>
              ) : <div className="chat-composer">
                <textarea
                  ref={inputRef}
                  id="commit-chat-input"
                  className="form-textarea"
                  value={question}
                  onChange={e => setQuestion(e.target.value)}
                  onKeyDown={handleKeyDown}
                  placeholder="Ask a question — Enter to send, Shift+Enter for a new line"
                  rows={2}
                />
                <button
                  id="commit-chat-send"
                  className="btn btn-primary btn-icon"
                  style={{ height: 40, width: 40 }}
                  onClick={handleSend}
                  disabled={!question.trim() || analyzeMutation.isPending}
                  aria-label="Send"
                >
                  {analyzeMutation.isPending ? <Loader2 size={16} className="spinner" /> : <Send size={16} />}
                </button>
              </div>}
            </div>
          </motion.div>
        )}
      </AnimatePresence>

      {/* Job trigger modal */}
      <AnimatePresence>
        {showJobModal && (
          <motion.div
            className="modal-backdrop"
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            onClick={() => !isSubmittingJob && closeJobModal()}
          >
            <motion.div
              className="modal"
              role="dialog"
              aria-modal="true"
              aria-labelledby="job-modal-title"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0, transition: { duration: DURATION.disclosure, ease: EASE_STRUCTURAL } }}
              exit={{ opacity: 0, transition: { duration: DURATION.close } }}
              onClick={e => e.stopPropagation()}
            >
              <div className="modal-body">
                <h2 className="modal-title" id="job-modal-title">Start a fix job</h2>
                <p className="modal-desc">
                  Tell GitOracle what's wrong with <span className="mono">{commit.shortSha}</span>. It will investigate,
                  write a patch, run the tests and open a pull request on <span className="mono">{repo}</span>.
                </p>
                <div className="field" style={{ marginTop: 18 }}>
                  <label className="form-label" htmlFor="job-instruction">What should be fixed?</label>
                  <textarea
                    id="job-instruction"
                    className="form-textarea"
                    value={jobInstruction}
                    onChange={e => setJobInstruction(e.target.value)}
                    disabled={isSubmittingJob}
                    placeholder="e.g. This commit introduced a NullPointerException in PaymentService…"
                    rows={5}
                    autoFocus
                  />
                </div>
                {jobError && <Alert tone="danger">{jobError}</Alert>}
              </div>
              <div className="modal-footer">
                <button onClick={closeJobModal} disabled={isSubmittingJob} className="btn btn-ghost">Cancel</button>
                <button onClick={submitJob} disabled={isSubmittingJob || !jobInstruction.trim()} className="btn btn-primary">
                  {isSubmittingJob ? <Loader2 size={15} className="spinner" /> : <Wand2 size={15} />}
                  {isSubmittingJob ? 'Starting…' : 'Start job'}
                </button>
              </div>
            </motion.div>
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  );
}
