import type { FulfillmentStatus, OrderSummary } from './types';

const transitions = {
  PENDING: ['start-picking', 'PICKING'],
  ABNORMAL: ['recover', 'PICKING'],
  PICKING: ['mark-ready', 'READY'],
  READY: ['ship', 'SHIPPED'],
} as const satisfies Partial<Record<FulfillmentStatus, readonly [string, FulfillmentStatus]>>;

export type FulfillmentAction = (typeof transitions)[keyof typeof transitions][0];

export function nextFulfillment(order: OrderSummary): FulfillmentAction | null {
  if (order.status !== 'PROCESSING' || order.paymentRecorded !== true || order.fulfillmentStatus === 'SHIPPED') {
    return null;
  }
  return transitions[order.fulfillmentStatus]?.[0] ?? null;
}

export function validateReceipt(
  original: OrderSummary, action: FulfillmentAction, result: OrderSummary | null,
): void {
  if (!result || original.fulfillmentStatus === 'SHIPPED' || nextFulfillment(original) !== action ||
    result.orderNo !== original.orderNo || result.orderSource !== original.orderSource ||
    result.totalAmount !== original.totalAmount || result.status !== 'PROCESSING' ||
    result.paymentRecorded !== true || result.fulfillmentStatus !== transitions[original.fulfillmentStatus][1] ||
    (action === 'ship' && (!result.shippedAt || !Number.isFinite(Date.parse(result.shippedAt))))) {
    throw new Error('履约回执与本次操作不一致，请先刷新核对订单，避免重复操作');
  }
}
