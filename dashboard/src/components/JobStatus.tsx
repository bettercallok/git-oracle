import { stateMeta } from '../utils/jobState';
import { useChangeCount } from '../utils/useChangeCount';

/**
 * A job's state as a labelled badge. On a real change of state it fades the
 * new label in (~220 ms) — the text itself changes at once, so assistive
 * technology reads the current state immediately.
 */
export function StatusBadge({ state, size }: { state: string; size?: 'lg' }) {
  const meta = stateMeta(state);
  const changes = useChangeCount(state);
  return (
    <span
      key={changes}
      className={`badge ${meta.badge} ${changes > 0 ? 'status-changed' : ''}`}
      style={size === 'lg' ? { fontSize: 14, height: 28 } : undefined}
    >
      {meta.label}
    </span>
  );
}
