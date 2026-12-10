import { useEffect, useId, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ArrowRight, FolderGit2, GitBranch, GitPullRequest, Loader2, Search, SlidersHorizontal, Zap } from 'lucide-react';
import { apiClient } from '../api/client';
import { useRepos } from '../context/RepoContext';
import { errorMessage } from '../utils/format';
import { Alert } from './ui';

/** Everything a fix request can carry. Empty strings mean "not chosen". */
export interface FixDraft {
  repoUrl: string;
  issueDescription: string;
  targetRepo: string;
  branch: string;
  investigateFirst: boolean;
}

/** Router state that carries a draft from the inline composer to the full form. */
export interface FixDraftState {
  fixDraft?: Partial<FixDraft>;
}

/** Router state JobDetail reads to confirm a job this person just created. */
export interface JobCreatedState {
  jobCreated?: { investigateFirst: boolean };
}

/**
 * The one implementation of "ask GitOracle to fix a bug": fields, validation
 * and submission. The full page (/fix) shows every option; the inline
 * composer on Jobs shows the essentials and can hand its draft to the full
 * page. Either way a successful request goes to the new job's page, by the
 * id the server returned.
 */
export default function FixRequestForm({
  variant, initial, onCancel,
}: {
  variant: 'page' | 'inline';
  initial?: Partial<FixDraft>;
  /** Inline only: close the composer (the parent returns focus to its trigger). */
  onCancel?: () => void;
}) {
  const navigate = useNavigate();
  const { repos, activeRepo } = useRepos();
  const ids = useId();
  const firstFieldRef = useRef<HTMLSelectElement & HTMLInputElement>(null);

  // null = not touched: follow the active repository, which may arrive from the
  // server after this form first renders.
  const [repoUrlInput, setRepoUrl] = useState<string | null>(initial?.repoUrl || null);
  const [targetRepoInput, setTargetRepo] = useState<string | null>(initial?.targetRepo || null);
  const [issueDescription, setIssueDescription] = useState(initial?.issueDescription ?? '');
  const [branch, setBranch] = useState(initial?.branch ?? '');
  const [investigateFirst, setInvestigateFirst] = useState(initial?.investigateFirst ?? true);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  // A ref as well as state: two clicks in one frame both see pending=false.
  const inFlight = useRef(false);

  const repoUrl = repoUrlInput ?? activeRepo?.url ?? '';
  // Untouched means "the same repository" (''), which the server reads that way,
  // so changing the repository can't leave the PR pointed at the old one.
  const targetRepo = targetRepoInput ?? '';
  const draft: FixDraft = { repoUrl, issueDescription, targetRepo, branch, investigateFirst };
  const ready = !!repoUrl.trim() && !!issueDescription.trim();

  useEffect(() => {
    if (variant === 'inline') firstFieldRef.current?.focus();
  }, [variant]);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!ready || inFlight.current) return;
    inFlight.current = true;
    setPending(true);
    setError('');
    try {
      const { data } = await apiClient.post('/trigger', {
        repoUrl: repoUrl.trim(),
        issueDescription: issueDescription.trim(),
        targetRepo: targetRepo.trim(),
        branch: branch.trim(),
        investigateFirst,
      });
      const state: JobCreatedState = { jobCreated: { investigateFirst } };
      navigate(`/job/${data.jobId}`, { state });
    } catch (err) {
      // The draft stays as typed, so fixing the problem is one edit away.
      setError(errorMessage(err, 'Request failed'));
      inFlight.current = false;
      setPending(false);
    }
  };

  const openFullForm = () => {
    const state: FixDraftState = { fixDraft: draft };
    navigate('/fix', { state });
  };

  const repoField = (
    <div className="field">
      <label className="form-label" htmlFor={`${ids}-repo`}><FolderGit2 size={14} /> Repository</label>
      {repos.length > 0 ? (
        <select ref={firstFieldRef} id={`${ids}-repo`} className="form-select" value={repoUrl}
                onChange={e => setRepoUrl(e.target.value)} required disabled={pending}>
          <option value="">Choose a repository…</option>
          {repos.map(r => (
            <option key={r.id} value={r.url}>{r.fullName}{r.id === activeRepo?.id ? ' (active)' : ''}</option>
          ))}
        </select>
      ) : (
        <>
          <input ref={firstFieldRef} id={`${ids}-repo`} type="text" className="form-input mono-input" value={repoUrl}
                 onChange={e => setRepoUrl(e.target.value)} placeholder="https://github.com/owner/repo" required disabled={pending} />
          <div className="form-hint">
            <Link to="/repos" className="link">Save repositories</Link> to pick them from a list next time.
          </div>
        </>
      )}
    </div>
  );

  const issueField = (
    <div className="field">
      <label className="form-label" htmlFor={`${ids}-issue`}>What's wrong?</label>
      <textarea
        id={`${ids}-issue`}
        className="form-textarea"
        value={issueDescription}
        onChange={e => setIssueDescription(e.target.value)}
        placeholder="e.g. PaymentService throws a NullPointerException when the user is null. Add a null check before user.getId()."
        required
        rows={variant === 'inline' ? 4 : 5}
        disabled={pending}
      />
      <div className="form-hint">Include the error message, where it happens, and — if you know it — how you'd fix it.</div>
    </div>
  );

  const modeField = variant === 'page' ? (
    <fieldset className="field" style={{ border: 0 }}>
      <legend className="form-label" style={{ marginBottom: 10 }}>How should it work?</legend>
      <div className="grid-2">
        <label className={`option-card ${investigateFirst ? 'selected' : ''}`}>
          <input type="radio" name={`${ids}-mode`} checked={investigateFirst} disabled={pending}
                 onChange={() => setInvestigateFirst(true)} style={{ marginTop: 3, accentColor: 'var(--accent)' }} />
          <div>
            <div className="option-title"><Search size={14} /> Investigate first <span className="badge badge-accent no-dot" style={{ height: 20, fontSize: 12 }}>Recommended</span></div>
            <div className="option-desc">Finds the commit that caused the bug, scopes a plan, then fixes it. Slower (~25s) and uses more tokens.</div>
          </div>
        </label>
        <label className={`option-card ${!investigateFirst ? 'selected' : ''}`}>
          <input type="radio" name={`${ids}-mode`} checked={!investigateFirst} disabled={pending}
                 onChange={() => setInvestigateFirst(false)} style={{ marginTop: 3, accentColor: 'var(--accent)' }} />
          <div>
            <div className="option-title"><Zap size={14} /> Fix directly</div>
            <div className="option-desc">Sends your instruction straight to the fixer, with no root-cause search. Faster (~8s) and cheaper — best when you already know the fix.</div>
          </div>
        </label>
      </div>
    </fieldset>
  ) : (
    <label className="inline-check">
      <input type="checkbox" checked={investigateFirst} disabled={pending}
             onChange={e => setInvestigateFirst(e.target.checked)} style={{ accentColor: 'var(--accent)' }} />
      Investigate the cause first <span className="muted">(recommended; turn off to fix directly)</span>
    </label>
  );

  const submitButton = (
    <button type="submit" className={`btn btn-primary ${variant === 'page' ? 'btn-lg' : ''}`} disabled={pending || !ready} aria-disabled={pending || !ready}>
      {pending ? <><Loader2 size={16} className="spinner" /> Starting…</> : <>Start fixing <ArrowRight size={16} /></>}
    </button>
  );

  const errorAlert = error && (
    <div style={{ marginBottom: 16 }}>
      <Alert tone="danger" title="Couldn't start the job">{error} Your request is still here — change it and try again.</Alert>
    </div>
  );

  if (variant === 'inline') {
    return (
      <form className="composer" onSubmit={submit} aria-label="Ask to fix" aria-busy={pending}>
        <div className="composer-grid">
          {repoField}
          {issueField}
        </div>
        {errorAlert}
        <div className="composer-foot">
          {modeField}
          <div className="composer-actions">
            <button type="button" className="btn btn-ghost" onClick={openFullForm} disabled={pending}>
              <SlidersHorizontal size={15} /> More options
            </button>
            <button type="button" className="btn" onClick={onCancel} disabled={pending}>Cancel</button>
            {submitButton}
          </div>
        </div>
      </form>
    );
  }

  return (
    <form onSubmit={submit} aria-busy={pending}>
      <div className="card" style={{ padding: '24px 24px', marginBottom: 16 }}>
        {repoField}
        {issueField}
        <div className="grid-2">
          <div className="field" style={{ marginBottom: 0 }}>
            <label className="form-label" htmlFor={`${ids}-target`}>
              <GitPullRequest size={14} /> Open the PR on <span className="optional">· optional</span>
            </label>
            {repos.length > 0 ? (
              <select id={`${ids}-target`} className="form-select" value={targetRepo} onChange={e => setTargetRepo(e.target.value)} disabled={pending}>
                <option value="">Same repository</option>
                {repos.map(r => (
                  <option key={r.id} value={r.fullName}>{r.fullName}{r.id === activeRepo?.id ? ' (active)' : ''}</option>
                ))}
              </select>
            ) : (
              <input id={`${ids}-target`} type="text" className="form-input mono-input" value={targetRepo}
                     onChange={e => setTargetRepo(e.target.value)} placeholder="owner/repo" disabled={pending} />
            )}
          </div>
          <div className="field" style={{ marginBottom: 0 }}>
            <label className="form-label" htmlFor={`${ids}-branch`}>
              <GitBranch size={14} /> Branch <span className="optional">· optional</span>
            </label>
            <input id={`${ids}-branch`} type="text" className="form-input mono-input" value={branch}
                   onChange={e => setBranch(e.target.value)} placeholder="default branch" disabled={pending} />
          </div>
        </div>
        <div className="form-hint">
          GitOracle reads, tests and opens its pull request against this branch. Leave it empty to use the repository's default.
        </div>
      </div>
      {modeField}
      {errorAlert}
      <div style={{ display: 'flex', justifyContent: 'flex-end' }}>{submitButton}</div>
    </form>
  );
}
