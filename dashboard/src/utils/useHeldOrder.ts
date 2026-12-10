import { useMemo, useState } from 'react';

/**
 * Keeps a polled list still while someone is reading it.
 *
 * The query cache stays the only copy of the data: this holds only the ids
 * (and their order) that were on screen when reading started. Rows still on
 * screen show their latest data, so a status change appears at once; rows
 * that arrived since wait behind `newCount` until `showNew()`.
 *
 * `scope` is everything that defines the list (filter, search, organisation…):
 * when it changes, the hold is dropped and the list follows the data again.
 */
export function useHeldOrder<T>(items: T[], getId: (item: T) => string, scope: string) {
  const [held, setHeld] = useState<{ ids: string[]; scope: string } | null>(null);
  const active = held && held.scope === scope ? held : null;

  const byId = useMemo(() => new Map(items.map(item => [getId(item), item])), [items, getId]);

  const { displayed, newIds } = useMemo(() => {
    if (!active) return { displayed: items, newIds: [] as string[] };
    const heldSet = new Set(active.ids);
    return {
      // A held row that left the result set (outside the latest 50, say) is dropped, not kept stale.
      displayed: active.ids.map(id => byId.get(id)).filter((x): x is T => x !== undefined),
      newIds: items.map(getId).filter(id => !heldSet.has(id)),
    };
  }, [active, items, byId, getId]);

  return {
    displayed,
    newCount: newIds.length,
    /** The first row that `showNew()` will add, to move focus to. */
    firstNewId: newIds[0] ?? null,
    holding: !!active,
    hold: () => { if (!active) setHeld({ ids: items.map(getId), scope }); },
    release: () => setHeld(null),
    /** Take in everything that arrived, and keep holding the new order. */
    showNew: () => setHeld({ ids: items.map(getId), scope }),
  };
}
