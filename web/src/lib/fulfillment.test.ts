import { describe, expect, it } from 'vitest';
import { nextFulfillment, validateReceipt, type FulfillmentAction } from './fulfillment';
import type { FulfillmentStatus, OrderSummary } from './types';

const order: OrderSummary = {
  orderNo: 'TEST-0001', orderSource: 'H5_PRIVATE', status: 'PROCESSING',
  totalAmount: 12.34, paymentRecorded: true, fulfillmentStatus: 'PENDING',
  recipientName: '合成', createdAt: '2026-01-01T09:00:00',
};

describe('fulfillment receipts', () => {
  const cases: Array<[FulfillmentStatus, FulfillmentAction, FulfillmentStatus]> = [
    ['PENDING', 'start-picking', 'PICKING'], ['ABNORMAL', 'recover', 'PICKING'],
    ['PICKING', 'mark-ready', 'READY'], ['READY', 'ship', 'SHIPPED'],
  ];
  for (const [from, action, to] of cases) {
    it('checks both ends for ' + action, () => {
      const original = { ...order, fulfillmentStatus: from };
      const receipt = { ...original, fulfillmentStatus: to, shippedAt: to === 'SHIPPED' ? '2026-01-01T10:00:00' : null };
      expect(nextFulfillment(original)).toBe(action);
      expect(() => validateReceipt(original, action, receipt)).not.toThrow();
      for (const invalid of [
        null, original, { ...receipt, orderNo: 'TEST-0002' }, { ...receipt, totalAmount: 12.35 },
        { ...receipt, status: 'CANCELLED' as const }, { ...receipt, paymentRecorded: false },
        { ...receipt, orderSource: 'B2B_PORTAL' as const },
      ]) expect(() => validateReceipt(original, action, invalid)).toThrow();
      if (action === 'ship') {
        for (const shippedAt of [null, '', 'not-a-date']) {
          expect(() => validateReceipt(original, action, { ...receipt, shippedAt })).toThrow();
        }
      }
    });
  }
  it('blocks unpaid, released or out of sequence transitions before acceptance', () => {
    expect(nextFulfillment({ ...order, paymentRecorded: false })).toBeNull();
    expect(nextFulfillment({ ...order, status: 'CANCELLED' })).toBeNull();
    expect(nextFulfillment({ ...order, fulfillmentStatus: 'SHIPPED' })).toBeNull();
    expect(() => validateReceipt(order, 'mark-ready', { ...order, fulfillmentStatus: 'READY' })).toThrow();
  });
});
