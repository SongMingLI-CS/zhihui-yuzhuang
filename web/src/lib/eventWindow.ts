import type { EventItem } from './types';

/** A snapshot is authoritative even when empty. SSE frames replace matching ids. */
export function eventWindow(
  previous: readonly EventItem[],
  incoming: readonly EventItem[],
  snapshot = false,
): EventItem[] {
  const rows = new Map<number, EventItem>();
  for (const row of snapshot ? incoming : [...previous, ...incoming]) {
    if (Number.isSafeInteger(row?.id) && row.id > 0 && rows.get(row.id)?.status !== 'PROCESSED') {
      rows.set(row.id, row);
    }
  }
  return [...rows.values()].sort((a, b) => b.id - a.id).slice(0, 60);
}

/** Only frames received during the latest poll can supplement its authoritative snapshot. */
export class EventReconciler {
  private sequence = 0;
  private buffered: EventItem[] | null = null;

  start(): number {
    this.buffered = [];
    return ++this.sequence;
  }

  frame(item: EventItem): void {
    if (this.buffered) this.buffered = eventWindow(this.buffered, [item]);
  }

  finish(ticket: number, snapshot: EventItem[]): EventItem[] | null {
    if (ticket !== this.sequence || !this.buffered) return null;
    const current = eventWindow(snapshot, this.buffered);
    this.buffered = null;
    return current;
  }

  reset(): void {
    ++this.sequence;
    this.buffered = null;
  }
}
