import { useState } from 'react';

/**
 * How many times `value` has changed since this component mounted. Keyed by
 * the component's own identity (rows are keyed by job id), so a poll that
 * returns the same state changes nothing and replays nothing. Uses React's
 * "adjust state while rendering" pattern rather than an effect.
 */
export function useChangeCount<T>(value: T): number {
  const [seen, setSeen] = useState({ value, count: 0 });
  if (!Object.is(seen.value, value)) {
    const next = { value, count: seen.count + 1 };
    setSeen(next);
    return next.count;
  }
  return seen.count;
}
