import { Link, useLocation } from 'react-router-dom';
import { GitBranch } from 'lucide-react';
import { useGitHubConnection } from '../hooks/useGitHubConnection';
import { Alert } from './ui';

/**
 * How a new organisation installs the GitHub App. Until it does, its jobs can't
 * clone anything or open a pull request.
 */
export function GitHubSetupSteps({ isOwner, canConnect }: { isOwner: boolean; canConnect: boolean }) {
  if (!canConnect) {
    return (
      <p className="status-hint">
        The person who runs this GitOracle hasn't set up its GitHub App yet (<code className="inline">GITHUB_APP_SLUG</code>).
        Ask them to, then come back here.
      </p>
    );
  }
  return (
    <>
      {!isOwner && (
        <p className="status-hint" style={{ marginBottom: 8 }}>
          Only an owner of this organisation can do this. Send them these steps.
        </p>
      )}
      <ol className="guide-steps" style={{ marginTop: 8 }}>
        <li>Click <strong>Connect GitHub</strong>. GitHub opens and asks where to install the GitOracle App.</li>
        <li>Pick the GitHub account or organisation your code lives in.</li>
        <li>
          Choose <strong>Only select repositories</strong> and tick the ones GitOracle may fix (or <strong>All repositories</strong>),
          then click <strong>Install</strong>. GitOracle can only reach the repositories you pick.
          If you don't own that GitHub organisation, GitHub sends your request to an owner: click Connect GitHub again once they approve it.
        </li>
        <li>
          GitHub brings you back here and may ask you to authorise GitOracle. That shows you control the account,
          and nothing is connected until you do.
        </li>
        <li>Under <strong>Available to add</strong>, add the repositories this organisation may use. Then use <strong>Ask to fix</strong> on a bug.</li>
      </ol>
    </>
  );
}

/** Pages where the notice would only repeat what's on screen, or where it can't be read yet. */
const NO_NOTICE = /^\/(repos|guide|login)/;

/** Shown on every page while the organisation has no GitHub connection. */
export function GitHubSetupNotice() {
  const { pathname } = useLocation();
  const connection = useGitHubConnection();
  if (NO_NOTICE.test(pathname) || !connection.data || connection.data.connected) return null;
  return (
    <div style={{ marginBottom: 16 }}>
      <Alert
        tone="info"
        icon={<GitBranch size={16} />}
        title="Connect GitHub to start"
        action={<Link to="/repos" className="btn btn-primary btn-sm">Show me how</Link>}
      >
        This organisation hasn't installed the GitOracle GitHub App yet. Until it does, GitOracle can't read your
        repositories or open pull requests, so every job fails.
      </Alert>
    </div>
  );
}
