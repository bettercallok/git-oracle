import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { Link, useLocation } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import {
  Activity, BarChart3, BookOpen, BrainCircuit, ChevronDown, Flame, FolderGit2, GitCommitHorizontal, GitMerge,
  KeyRound, LogOut, Menu, Moon, ScrollText, ShieldAlert, Sun, TerminalSquare, Users, Wand2, X, Plus,
} from 'lucide-react';
import { apiClient } from '../api/client';
import { useAuth, ROLE_LABEL } from '../context/AuthContext';
import { useRepos } from '../context/RepoContext';
import { useTheme } from '../context/ThemeContext';

/**
 * Every destination in the app, in one list that the desktop header, its
 * "More" menu and the mobile menu all render. Visibility follows the same
 * access rules the sidebar used: the server still decides.
 */
interface NavItem {
  to: string;
  label: string;
  icon: ReactNode;
  /** Paths that count as being on this destination. */
  match: (path: string) => boolean;
  visible?: (access: Access) => boolean;
}

interface NavGroup {
  key: string;
  label: string;
  items: NavItem[];
}

interface Access {
  signedInUser: boolean;
  canWrite: boolean;
  canManageOrg: boolean;
  isPlatformAdmin: boolean;
}

const startsWith = (prefix: string) => (path: string) => path === prefix || path.startsWith(prefix + '/');

const PRIMARY: NavItem[] = [
  { to: '/', label: 'Jobs', icon: <GitMerge size={16} />, match: p => p === '/' || p.startsWith('/job/') || p === '/fix' },
  { to: '/escalations', label: 'Escalations', icon: <ShieldAlert size={16} />, match: startsWith('/escalations') },
  { to: '/repos', label: 'Repositories', icon: <FolderGit2 size={16} />, match: startsWith('/repos') },
  { to: '/commits', label: 'Commits', icon: <GitCommitHorizontal size={16} />, match: startsWith('/commits') },
];

const SECONDARY: NavGroup[] = [
  {
    key: 'quality', label: 'Quality', items: [
      { to: '/risk', label: 'Risk heatmap', icon: <Flame size={16} />, match: startsWith('/risk') },
      { to: '/eval', label: 'Evaluations', icon: <BarChart3 size={16} />, match: startsWith('/eval') },
      { to: '/langfuse', label: 'LLM traces', icon: <BrainCircuit size={16} />, match: startsWith('/langfuse') },
    ],
  },
  {
    key: 'organization', label: 'Organisation', items: [
      { to: '/members', label: 'Members', icon: <Users size={16} />, match: startsWith('/members'), visible: a => a.signedInUser },
      { to: '/api-keys', label: 'API keys', icon: <KeyRound size={16} />, match: startsWith('/api-keys') },
      { to: '/audit', label: 'Audit log', icon: <ScrollText size={16} />, match: startsWith('/audit'), visible: a => a.canManageOrg },
    ],
  },
  {
    key: 'system', label: 'System', items: [
      { to: '/system', label: 'System status', icon: <Activity size={16} />, match: startsWith('/system'), visible: a => a.isPlatformAdmin },
      { to: '/simulator', label: 'Webhook simulator', icon: <TerminalSquare size={16} />, match: startsWith('/simulator'), visible: a => a.isPlatformAdmin },
      { to: '/guide', label: 'Developer guide', icon: <BookOpen size={16} />, match: startsWith('/guide') },
    ],
  },
];

function useAccess(): Access {
  const { user, canWrite, canManageOrg, isPlatformAdmin } = useAuth();
  return { signedInUser: !!user, canWrite, canManageOrg, isPlatformAdmin };
}

function useVisibleGroups(): NavGroup[] {
  const access = useAccess();
  return SECONDARY
    .map(g => ({ ...g, items: g.items.filter(i => !i.visible || i.visible(access)) }))
    .filter(g => g.items.length > 0);
}

/** Live count for the Escalations item — the same query the page itself uses. */
function useEscalationCount(enabled: boolean) {
  const { data } = useQuery({
    queryKey: ['escalations'],
    queryFn: async () => (await apiClient.get('/escalations')).data as unknown[],
    refetchInterval: 5000,
    enabled,
  });
  return Array.isArray(data) ? data.length : 0;
}

/**
 * A disclosure that is open only on the page it was opened on, closes on
 * Escape (returning focus to its trigger) and on a click outside it.
 */
function useDisclosure() {
  const { pathname } = useLocation();
  const [openOn, setOpenOn] = useState<string | null>(null);
  const open = openOn === pathname;
  const rootRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const setOpen = (next: boolean) => setOpenOn(next ? pathname : null);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpenOn(null);
        triggerRef.current?.focus();
      }
    };
    const onPointer = (e: PointerEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) setOpenOn(null);
    };
    document.addEventListener('keydown', onKey);
    document.addEventListener('pointerdown', onPointer);
    return () => {
      document.removeEventListener('keydown', onKey);
      document.removeEventListener('pointerdown', onPointer);
    };
  }, [open]);

  return { open, setOpen, rootRef, triggerRef };
}

function MenuLinks({ groups, showLabels, pathname }: { groups: NavGroup[]; showLabels: boolean; pathname: string }) {
  return (
    <>
      {groups.map(g => (
        <div key={g.key} className="menu-group" role="group" aria-label={g.label}>
          {showLabels && <div className="menu-label" aria-hidden="true">{g.label}</div>}
          {g.items.map(item => {
            const active = item.match(pathname);
            return (
              <Link key={item.to} to={item.to} className={`menu-link ${active ? 'active' : ''}`}
                    aria-current={active ? 'page' : undefined}>
                {item.icon} {item.label}
              </Link>
            );
          })}
        </div>
      ))}
    </>
  );
}

/** A labelled dropdown of destinations in the header. */
function NavMenu({ label, groups, className = '' }: { label: string; groups: NavGroup[]; className?: string }) {
  const { pathname } = useLocation();
  const { open, setOpen, rootRef, triggerRef } = useDisclosure();
  const panelId = useId();
  const active = groups.some(g => g.items.some(i => i.match(pathname)));
  return (
    <div className={`menu ${className}`} ref={rootRef}>
      <button
        ref={triggerRef}
        type="button"
        className={`nav-item ${active ? 'active' : ''}`}
        aria-expanded={open}
        aria-controls={panelId}
        onClick={() => setOpen(!open)}
      >
        {label} <ChevronDown size={14} className="nav-chevron" aria-hidden="true" />
      </button>
      {open && (
        <div id={panelId} className="menu-panel">
          <MenuLinks groups={groups} showLabels={groups.length > 1} pathname={pathname} />
        </div>
      )}
    </div>
  );
}

function OrganizationSwitcher({ compact }: { compact?: boolean }) {
  const { organizations, activeOrganization, role } = useAuth();
  const [failed, setFailed] = useState(false);
  const id = useId();
  if (!activeOrganization) return null;

  const switchTo = (tenantId: string) => {
    setFailed(false);
    apiClient.post('/auth/switch-org', { tenantId })
      // A full page load, so nothing fetched for the last organisation stays on screen.
      .then(() => { window.location.href = '/'; })
      .catch(() => setFailed(true));
  };

  return (
    <div className="context-item">
      <label className="context-label" htmlFor={organizations.length > 1 ? id : undefined}>Organisation</label>
      {organizations.length > 1 ? (
        <select id={id} className="form-select" value={activeOrganization.id} onChange={e => switchTo(e.target.value)}>
          {organizations.map(organization => (
            <option key={organization.id} value={organization.id}>{organization.name ?? organization.id}</option>
          ))}
        </select>
      ) : (
        <span className="context-value truncate" title={activeOrganization.name ?? undefined}>{activeOrganization.name}</span>
      )}
      {role && !compact && <span className="badge badge-neutral no-dot">{ROLE_LABEL[role]}</span>}
      {failed && <span className="form-error" role="alert" style={{ margin: 0 }}>Couldn't switch. Try again.</span>}
    </div>
  );
}

function ActiveRepository() {
  const { activeRepo } = useRepos();
  if (!activeRepo) {
    return (
      <Link to="/repos" className="context-item context-repo">
        <Plus size={14} /> <span className="context-value">Connect a repository</span>
      </Link>
    );
  }
  return (
    <Link to="/repos" className="context-item context-repo" title="Change the active repository">
      <span className="context-label">Active repository</span>
      <span className="status-dot live" aria-hidden="true" />
      <span className="context-value mono truncate">{activeRepo.fullName}</span>
    </Link>
  );
}

function ThemeButton() {
  const { theme, toggleTheme } = useTheme();
  const label = theme === 'dark' ? 'Switch to light theme' : 'Switch to dark theme';
  return (
    <button type="button" className="btn btn-ghost btn-icon btn-sm" onClick={toggleTheme} title={label} aria-label={label}>
      {theme === 'dark' ? <Sun size={16} /> : <Moon size={16} />}
    </button>
  );
}

function AccountMenu() {
  const { user, logout } = useAuth();
  const { open, setOpen, rootRef, triggerRef } = useDisclosure();
  const panelId = useId();
  return (
    <div className="menu hide-narrow" ref={rootRef} style={{ height: 'auto' }}>
      <button ref={triggerRef} type="button" className="btn btn-ghost btn-sm" aria-expanded={open} aria-controls={panelId}
              onClick={() => setOpen(!open)}>
        <span className="truncate" style={{ maxWidth: 140 }}>{user ? user.login : 'API key'}</span>
        <ChevronDown size={14} className="nav-chevron" aria-hidden="true" />
      </button>
      {open && (
        <div id={panelId} className="menu-panel align-end">
          <div className="menu-text">
            {user ? <>Signed in with GitHub as <strong>{user.login}</strong></> : 'Signed in with an API key held by this tab'}
          </div>
          <button type="button" className="menu-link" onClick={logout}><LogOut size={16} /> Sign out</button>
        </div>
      )}
    </div>
  );
}

/** Below 768 px: every destination and all context in one panel. */
function MobileMenu({ escalations }: { escalations: number }) {
  const { pathname } = useLocation();
  const { canWrite, user, logout } = useAuth();
  const groups = useVisibleGroups();
  const { open, setOpen, rootRef, triggerRef } = useDisclosure();
  const panelRef = useRef<HTMLDivElement>(null);
  const panelId = useId();

  useEffect(() => {
    if (open) panelRef.current?.querySelector<HTMLElement>('a, button, select')?.focus();
  }, [open]);

  const pipeline: NavGroup = {
    key: 'pipeline', label: 'Pipeline',
    items: [
      ...PRIMARY,
      ...(canWrite ? [{ to: '/fix', label: 'Ask to fix', icon: <Wand2 size={16} />, match: (p: string) => p === '/fix' }] : []),
    ],
  };

  return (
    <div className="mobile-only" ref={rootRef}>
      <button ref={triggerRef} type="button" className="btn btn-ghost btn-sm" aria-expanded={open} aria-controls={panelId}
              onClick={() => setOpen(!open)}>
        {open ? <X size={18} /> : <Menu size={18} />} Menu
        {escalations > 0 && !open && <span className="nav-count" aria-label={`${escalations} escalations`}>{escalations}</span>}
      </button>
      {open && (
        <div id={panelId} className="mobile-menu" ref={panelRef}>
          <div className="mobile-menu-context">
            <OrganizationSwitcher />
            <ActiveRepository />
          </div>
          <MenuLinks groups={[pipeline, ...groups]} showLabels pathname={pathname} />
          <div className="menu-group">
            <button type="button" className="menu-link" onClick={logout}>
              <LogOut size={16} /> Sign out{user ? ` ${user.login}` : ''}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}

/** The persistent header: brand, destinations, and the person's tools. */
export function AppHeader({ brand }: { brand: ReactNode }) {
  const { pathname } = useLocation();
  const { isAuthenticated, canWrite } = useAuth();
  const groups = useVisibleGroups();
  const escalations = useEscalationCount(isAuthenticated);

  return (
    <header className="app-header">
      <div className="app-header-inner">
        {brand}
        <nav className="primary-nav" aria-label="Main">
          {PRIMARY.map(item => {
            const active = item.match(pathname);
            return (
              <Link key={item.to} to={item.to} className={`nav-item ${active ? 'active' : ''}`} aria-current={active ? 'page' : undefined}>
                {item.label}
                {item.to === '/escalations' && escalations > 0 && (
                  <span className="nav-count" aria-label={`${escalations} waiting`}>{escalations}</span>
                )}
              </Link>
            );
          })}
          <div className="nav-group-menus">
            {groups.map(g => <NavMenu key={g.key} label={g.label} groups={[g]} />)}
          </div>
          <NavMenu label="More" groups={groups} className="nav-more" />
        </nav>
        <div className="header-tools">
          {canWrite && (
            <Link to="/fix" className="btn btn-primary btn-sm hide-narrow"><Wand2 size={15} /> Ask to fix</Link>
          )}
          <ThemeButton />
          <AccountMenu />
          <MobileMenu escalations={escalations} />
        </div>
      </div>
    </header>
  );
}

/**
 * Which organisation and repository the person is working in. The active
 * repository pre-fills forms; it does not filter what other pages list.
 */
export function ContextBar() {
  return (
    <div className="context-bar">
      <div className="context-bar-inner">
        <OrganizationSwitcher />
        <ActiveRepository />
      </div>
    </div>
  );
}
