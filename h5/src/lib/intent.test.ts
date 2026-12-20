import { describe, expect, it } from 'vitest';
import { ownsIntent, clearStoreRecords, credentialKey, beginIntent, clearIntent, pendingIntents, checkoutOutcome } from './intent';

function fakeStorage() {
  const values = new Map<string, string>();
  return {
    get length() { return values.size; },
    key: (n: number) => Array.from(values.keys())[n] ?? null,
    getItem: (k: string) => values.get(k) ?? null,
    setItem: (k: string, v: string) => { values.set(k, v); },
    removeItem: (k: string) => { values.delete(k); },
    clear: () => values.clear(),
  };
}

describe('purchase intent', () => {
  it('persists an opaque key and separate proof before submit and reuses them after reload', () => {
    const store = fakeStorage();
    const intent = beginIntent(store, 'a', 7);
    expect(intent.idempotencyKey.startsWith('h5r-')).toBe(true);
    expect(intent.recoveryToken.length).toBe(32);
    expect(intent.idempotencyKey.includes(intent.recoveryToken)).toBe(false);
    expect(Object.keys(intent).sort().join(',')).toBe('idempotencyKey,recoveryToken,skuId');
    expect(beginIntent(store, 'a', 7)).toEqual(intent);
    expect(beginIntent(store, 'b', 7).recoveryToken === intent.recoveryToken).toBe(false);
    expect(pendingIntents(store, 'a')).toEqual([intent]);
    clearIntent(store, 'a', intent);
    const later = beginIntent(store, 'a', 7);
    clearIntent(store, 'a', intent);
    expect(pendingIntents(store, 'a')).toEqual([later]);
    expect(ownsIntent(store, 'a', later)).toBe(true);
    expect(ownsIntent(store, 'b', later)).toBe(false);
    expect(ownsIntent(store, 'a', intent)).toBe(false);
    clearStoreRecords(store, 'orders', 'a');
    expect(ownsIntent(store, 'a', later)).toBe(false);
  });

  it('clears only the active shop including corrupt receipts and preserves similarly named shops', () => {
    const store = fakeStorage();
    const keep = beginIntent(store, 'shop.1', 7);
    beginIntent(store, 'shop', 7);
    store.setItem('yuzhuang.intent.v1.shop.9', 'damaged');
    store.setItem(credentialKey('orders', 'shop'), 'damaged');
    store.setItem(credentialKey('orders', 'shop.1'), 'preserve');
    store.setItem('orders', 'legacy');
    clearStoreRecords(store, 'orders', 'shop');
    expect(pendingIntents(store, 'shop')).toEqual([]);
    expect(pendingIntents(store, 'shop.1')).toEqual([keep]);
    expect(store.getItem(credentialKey('orders', 'shop'))).toBe(null);
    expect(store.getItem(credentialKey('orders', 'shop.1'))).toBe('preserve');
    expect(store.getItem('orders')).toBe('legacy');
    const silent = { ...store, removeItem: () => {} };
    expect(() => clearStoreRecords(silent, 'orders', 'shop.1')).toThrow();
  });

  it('fails closed on corruption or unavailable storage', () => {
    const store = fakeStorage();
    beginIntent(store, 'shop', 1);
    store.setItem(store.key(0)!, 'bad-record');
    expect(() => beginIntent(store, 'shop', 1)).toThrow();
    const denied = { ...fakeStorage(), setItem: () => { throw new Error('denied'); } };
    expect(() => beginIntent(denied, 'shop', 2)).toThrow();
  });

  it('treats stock, repricing, replay, unknown conflicts and request ambiguity separately', () => {
    expect(checkoutOutcome('B2001')).toBe('stock');
    expect(checkoutOutcome('B2005')).toBe('price');
    expect(checkoutOutcome('A1004')).toBe('unavailable');
    expect(checkoutOutcome('B2002')).toBe('pending');
    expect(checkoutOutcome('B2008')).toBe('pending');
    expect(checkoutOutcome('B2006')).toBe('mismatch');
    expect(checkoutOutcome('HTTP_409')).toBe('unknown');
    expect(checkoutOutcome('NETWORK_ERROR')).toBe('unknown');
  });
});
