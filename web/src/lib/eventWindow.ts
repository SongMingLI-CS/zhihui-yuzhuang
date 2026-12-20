import type { EventItem } from './types';

const statuses = new Set(['PENDING', 'PUBLISHED', 'PROCESSED', 'FAILED']);

/** SSE and poll responses enter the same rendering boundary. */
export function isEventItem(value: unknown): value is EventItem {
  if (!value || typeof value !== 'object') return false;
  const row = value as Partial<EventItem>;
  return typeof row.id === 'number' && Number.isSafeInteger(row.id) && row.id > 0
    && typeof row.status === 'string' && statuses.has(row.status)
    && typeof row.summary === 'string' && row.summary.trim().length > 0
    && typeof row.tenantId === 'string' && row.tenantId.trim().length > 0
    && typeof row.eventType === 'string' && typeof row.aggregateId === 'string'
    && (row.createdAt === null || typeof row.createdAt === 'string');
}

export function readEventSnapshot(value: unknown): EventItem[] {
  if (!Array.isArray(value) || !value.every(isEventItem)
      || new Set(value.map(row => row.id)).size !== value.length) {
    throw new Error('业务事件数据格式异常，请刷新重试');
  }
  return value;
}

/** A snapshot is authoritative even when empty. SSE frames replace matching ids. */
export function eventWindow(
  previous: readonly EventItem[],
  incoming: readonly EventItem[],
  snapshot = false,
): EventItem[] {
  const rows = new Map<number, EventItem>();
  for (const row of snapshot ? incoming : [...previous, ...incoming]) {
    if (isEventItem(row) && rows.get(row.id)?.status !== 'PROCESSED') {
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
