import { useEffect, useState } from 'react';

/**
 * The current time, ticking every `intervalMs` while `active`. Elapsed-time
 * labels read it instead of calling Date during render; it stops when the
 * work it measures has stopped. Not announced to assistive technology.
 */
export function useNow(active: boolean, intervalMs = 1000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!active) return;
    const t = window.setInterval(() => setNow(Date.now()), intervalMs);
    return () => window.clearInterval(t);
  }, [active, intervalMs]);
  return now;
}
