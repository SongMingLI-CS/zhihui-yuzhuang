import { describe, expect, it } from 'vitest';
import type { EventItem } from './types';
import { eventWindow, EventReconciler, isEventItem, readEventSnapshot } from './eventWindow';

function item(id: number, status = 'PENDING'): EventItem {
  return { id, status, summary: '事件', aggregateId: 'ORD-1', tenantId: 'shop-a', eventType: 'ORDER_CREATED', createdAt: null };
}

describe('recent event window', () => {
  it('replaces duplicate status and bounds the window', () => {
    const rows = eventWindow(Array.from({ length: 65 }, (_, i) => item(i + 1)), [item(65, 'PROCESSED')]);
    expect(rows.length).toBe(60);
    expect(rows[0].status).toBe('PROCESSED');
    expect(rows[59].id).toBe(6);
  });
  it('reconciles late arrivals and drops rows outside the new scope', () => {
    const rows = eventWindow([item(12), item(9)], [item(9), item(11)], true);
    expect(rows.map((row) => row.id)).toEqual([11, 9]);
    expect(eventWindow(rows, [], true)).toEqual([]);
  });
  it('ignores invalid event keys and repeated frames', () => {
    expect(eventWindow([], [item(-1), item(4), item(4), item(1.5), item(0), item(2 ** 54)]))
      .toEqual([item(4)]);
  });
});

describe('poll with in-flight SSE frames', () => {
  it('preserves new frames, rejects superseded snapshots and drops previous windows', () => {
    const feed = new EventReconciler();
    const a = feed.start();
    feed.frame(item(7));
    const b = feed.start();
    feed.frame(item(12));
    expect(feed.finish(a, [item(4)])).toBe(null);
    expect(feed.finish(b, [item(9), item(11)])?.map((it) => it.id)).toEqual([12, 11, 9]);
    expect(feed.finish(feed.start(), [])).toEqual([]);
  });
  it('cancels prior scope and discards buffered rows on reset', () => {
    const feed = new EventReconciler();
    const first = feed.start();
    feed.frame(item(13));
    feed.reset();
    expect(feed.finish(first, [item(14)])).toBe(null);
    expect(feed.finish(feed.start(), [item(15)])).toEqual([item(15)]);
  });
  it('does not replace a processed snapshot with a delayed pending frame', () => {
    const feed = new EventReconciler();
    const ticket = feed.start();
    feed.frame(item(15));
    expect(feed.finish(ticket, [item(15, 'PROCESSED')])).toEqual([item(15, 'PROCESSED')]);
    expect(eventWindow([item(15, 'PROCESSED')], [item(15)])).toEqual([item(15, 'PROCESSED')]);
  });
});

describe('event response validation', () => {
  it('checks the complete frame before either rendering or buffering it', () => {
    expect(isEventItem(item(1))).toBe(true);
    expect(isEventItem({ ...item(2), eventType: 'OTHER', aggregateId: '', createdAt: '2026-03-02T10:12' })).toBe(true);
    for (const broken of [null, {}, item(-1), item(0), item(2 ** 54), item(1, 'UNKNOWN'),
      { ...item(1), createdAt: 12 }, { ...item(1), tenantId: {} }, { ...item(1), summary: [] },
      { ...item(1), eventType: 0 }, { ...item(1), aggregateId: false }]) {
      expect(isEventItem(broken)).toBe(false);
    }
  });
  it('distinguishes a valid empty window from an invalid or inconsistent response', () => {
    expect(readEventSnapshot([])).toEqual([]);
    expect(readEventSnapshot([item(3, 'FAILED'), item(4, 'PUBLISHED')])).toHaveLength(2);
    for (const value of [null, {}, 'invalid', [item(3), null], [item(2), item(2, 'PUBLISHED')]]) {
      expect(() => readEventSnapshot(value)).toThrow('业务事件数据格式异常');
    }
  });
  it('does not permit a broken frame to replace a confirmed status', () => {
    const feed = new EventReconciler();
    const ticket = feed.start();
    const malformed = { ...item(20), createdAt: 123 } as unknown as EventItem;
    feed.frame(malformed);
    expect(feed.finish(ticket, [item(20, 'PUBLISHED')])).toEqual([item(20, 'PUBLISHED')]);
    expect(eventWindow([item(20, 'PUBLISHED')], [malformed])).toEqual([item(20, 'PUBLISHED')]);
  });
});
