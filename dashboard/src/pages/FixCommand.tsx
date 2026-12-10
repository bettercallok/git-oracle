import { useLocation, useSearchParams } from 'react-router-dom';
import { Wand2 } from 'lucide-react';
import { useAuth } from '../context/AuthContext';
import { PageHeader, EmptyState } from '../components/ui';
import FixRequestForm, { type FixDraft, type FixDraftState } from '../components/FixRequestForm';

/** The full "Ask to fix" form. The inline composer on Jobs uses the same FixRequestForm. */
export default function FixCommand() {
  const { canWrite } = useAuth();
  const [searchParams] = useSearchParams();
  const location = useLocation();

  // A draft handed over from the inline composer wins; otherwise the query
  // string CommitDetail's "Apply fix as PR" builds (?issueDescription=&repo=).
  const handed = (location.state as FixDraftState | null)?.fixDraft;
  const paramRepo = searchParams.get('repo') ?? '';
  const initial: Partial<FixDraft> = handed ?? {
    issueDescription: searchParams.get('issueDescription') ?? '',
    repoUrl: paramRepo ? `https://github.com/${paramRepo}` : '',
    targetRepo: paramRepo,
  };

  if (!canWrite) {
    return (
      <EmptyState
        icon={<Wand2 size={20} />}
        title="Your role can't start jobs"
        description="You're a viewer in this organisation. Ask an admin if you need more access."
      />
    );
  }

  return (
    <div style={{ maxWidth: 760 }}>
      <PageHeader
        backTo="/"
        backLabel="Jobs"
        title="Ask to fix"
        description="Describe the bug in plain English. GitOracle finds the cause, writes a patch, runs your tests and opens a pull request."
      />
      <FixRequestForm variant="page" initial={initial} />
    </div>
  );
}
