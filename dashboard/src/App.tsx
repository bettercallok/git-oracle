import { lazy, Suspense, useEffect } from 'react';
import { BrowserRouter, Routes, Route, Link, Navigate, useLocation, useNavigationType } from 'react-router-dom';
import { MotionConfig, motion } from 'framer-motion';
import Login from './pages/Login';
import { RepoProvider } from './context/RepoContext';
import { AuthProvider, useAuth } from './context/AuthContext';
import { ThemeProvider } from './context/ThemeContext';
import { Logo } from './components/Logo';
import { LoadingState, PageSkeleton } from './components/ui';
import { AppHeader, ContextBar } from './components/Navigation';
import { pageEnter } from './utils/motion';
import { GitHubSetupNotice } from './components/GitHubSetup';

// Pages load on first visit instead of all up front: every page used to be in
// one 548 KB bundle. Login stays eager — the auth guard renders it immediately.
const JobFeed = lazy(() => import('./pages/JobFeed'));
const JobDetail = lazy(() => import('./pages/JobDetail'));
const EscalationQueue = lazy(() => import('./pages/EscalationQueue'));
const RiskHeatmap = lazy(() => import('./pages/RiskHeatmap'));
const EvalDashboard = lazy(() => import('./pages/EvalDashboard'));
const LangfuseEmbed = lazy(() => import('./pages/LangfuseEmbed'));
const SystemStatus = lazy(() => import('./pages/SystemStatus'));
const Simulator = lazy(() => import('./pages/Simulator'));
const FixCommand = lazy(() => import('./pages/FixCommand'));
const RepoManager = lazy(() => import('./pages/RepoManager'));
const CommitExplorer = lazy(() => import('./pages/CommitExplorer'));
const CommitDetail = lazy(() => import('./pages/CommitDetail'));
const DeveloperGuide = lazy(() => import('./pages/DeveloperGuide'));
const ApiKeys = lazy(() => import('./pages/ApiKeys'));
const Members = lazy(() => import('./pages/Members'));
const AuditLog = lazy(() => import('./pages/AuditLog'));

const PAGE_TITLES: [RegExp, string][] = [
  [/^\/$/, 'Jobs'],
  [/^\/job\//, 'Job'],
  [/^\/fix/, 'Ask to fix'],
  [/^\/repos/, 'Repositories'],
  [/^\/commits\/.+/, 'Commit'],
  [/^\/commits/, 'Commits'],
  [/^\/escalations/, 'Escalations'],
  [/^\/risk/, 'Risk heatmap'],
  [/^\/eval/, 'Evaluations'],
  [/^\/langfuse/, 'LLM traces'],
  [/^\/simulator/, 'Webhook simulator'],
  [/^\/system/, 'System status'],
  [/^\/guide/, 'Developer guide'],
  [/^\/api-keys/, 'API keys'],
  [/^\/members/, 'Members'],
  [/^\/audit/, 'Audit log'],
];

function AuthGuard({ children }: { children: React.ReactNode }) {
  const { isAuthenticated, isLoading } = useAuth();
  const location = useLocation();

  // Wait for /auth/me, so a signed-in reload doesn't flash the login page.
  if (isLoading) {
    return <LoadingState />;
  }

  // The guide is how someone new finds out how to get access, so it can't require it.
  if (!isAuthenticated && location.pathname === '/guide') {
    return (
      <div className="guide-public">
        <header className="guide-public-bar">
          <Link to="/login" className="brand"><Logo size={24} /></Link>
          <Link to="/login" className="btn btn-secondary btn-sm">Sign in</Link>
        </header>
        <main className="guide-public-main">
          <Suspense fallback={<LoadingState />}><DeveloperGuide /></Suspense>
        </main>
      </div>
    );
  }

  // Including on /login itself, where the app shell's navigation would otherwise
  // appear around the login page for someone who isn't signed in.
  if (!isAuthenticated) {
    return <Login />;
  }

  if (isAuthenticated && location.pathname === '/login') {
    // A client-side redirect. This was `window.location.href = '/'`: a full
    // page load, which drops the API key (it is held in memory only), so a
    // sign-in that rendered here before its own navigate('/') landed was
    // signed straight back out.
    return <Navigate to="/" replace />;
  }

  return <>{children}</>;
}

/** Code and trace views use the full width; everything else reads at --content-w. */
const WIDE_PAGES = /^\/(commits\/.+|langfuse)/;

/**
 * The one owner of page entrance motion. Keyed by path, with no exit
 * animation: the outgoing page is removed at once, so the incoming one is
 * available immediately and two pages' controls are never on screen together.
 */
function RouteContent() {
  const location = useLocation();
  const navigationType = useNavigationType();

  useEffect(() => {
    const match = PAGE_TITLES.find(([re]) => re.test(location.pathname));
    document.title = match ? `${match[1]} · GitOracle` : 'GitOracle';
    // A new page starts at the top; Back and Forward keep the browser's own position.
    if (navigationType !== 'POP') window.scrollTo(0, 0);
  }, [location.pathname, navigationType]);

  return (
    <motion.div key={location.pathname} {...pageEnter}>
      <Suspense fallback={<PageSkeleton />}>
        <Routes location={location}>
          <Route path="/login" element={<Login />} />
          <Route path="/" element={<JobFeed />} />
          <Route path="/job/:jobId" element={<JobDetail />} />
          <Route path="/fix" element={<FixCommand />} />
          <Route path="/repos" element={<RepoManager />} />
          <Route path="/commits" element={<CommitExplorer />} />
          <Route path="/commits/:sha" element={<CommitDetail />} />
          <Route path="/escalations" element={<EscalationQueue />} />
          <Route path="/risk" element={<RiskHeatmap />} />
          <Route path="/eval" element={<EvalDashboard />} />
          <Route path="/langfuse" element={<LangfuseEmbed />} />
          <Route path="/simulator" element={<Simulator />} />
          <Route path="/system" element={<SystemStatus />} />
          {/* The old mock settings page, in case anyone bookmarked it. */}
          <Route path="/settings" element={<Navigate to="/system" replace />} />
          <Route path="/guide" element={<DeveloperGuide />} />
          <Route path="/api-keys" element={<ApiKeys />} />
          <Route path="/members" element={<Members />} />
          <Route path="/audit" element={<AuditLog />} />
        </Routes>
      </Suspense>
    </motion.div>
  );
}

/** Header, context and navigation stay mounted; only the page below them changes. */
function Shell() {
  const { pathname } = useLocation();
  return (
    <div className="app-layout">
      <a href="#main" className="skip-link">Skip to content</a>
      <AppHeader brand={<Link to="/" className="brand" aria-label="GitOracle home"><Logo size={26} /></Link>} />
      <ContextBar />
      <main id="main" className="main-content" tabIndex={-1}>
        <div className={`main-inner ${WIDE_PAGES.test(pathname) ? 'wide' : ''}`}>
          <GitHubSetupNotice />
          <RouteContent />
        </div>
      </main>
    </div>
  );
}

function App() {
  return (
    <MotionConfig reducedMotion="user">
    <ThemeProvider>
      <AuthProvider>
        <RepoProvider>
          <BrowserRouter>
            <AuthGuard>
              <Shell />
            </AuthGuard>
          </BrowserRouter>
        </RepoProvider>
      </AuthProvider>
    </ThemeProvider>
    </MotionConfig>
  );
}

export default App;
