import { describe, expect, it } from 'vitest';
import type { Product } from '../types/api';
import { checkedCatalog, sameOffer } from './catalog';
import { productTags } from './productMeta';

const tenant = 'fixture-a';
const item: Product = {
  id: 7, skuCode: 'OIL', spuName: '香油', price: 8.5, stock: 6,
  version: 2, status: 'ON_SALE', tenantId: tenant, unit: '瓶',
};

describe('checkedCatalog', () => {
  it('accepts shared rows and empty results without assigning a promotion', () => {
    const shared = { ...item, id: 8, tenantId: 'global', price: 0.29, stock: 0 };
    expect(checkedCatalog([item, shared], tenant)).toEqual([item, shared]);
    expect(checkedCatalog([], tenant)).toEqual([]);
    expect(productTags(item)).toEqual([]);
    expect(productTags(shared)).toEqual([]);
  });

  it('rejects invalid envelopes, a foreign row, duplicate IDs or a blank shop', () => {
    for (const input of [null, {}, [null], [item, item], [item, { ...item, id: 9, tenantId: 'fixture-b' }]]) {
      expect(() => checkedCatalog(input, tenant)).toThrow();
    }
    expect(() => checkedCatalog([{ ...item, tenantId: 'global' }], '  ')).toThrow();
  });

  it('rejects missing fields, non-cent prices and invalid stock instead of coercing a sale', () => {
    for (const change of [
      { price: null }, { price: 0 }, { price: -1 }, { price: '8.50' }, { price: Infinity },
      { price: NaN }, { price: 0.001 }, { price: 7.999 }, { price: Number.MAX_SAFE_INTEGER },
      { id: 0 }, { id: Number.MAX_SAFE_INTEGER + 1 }, { stock: 0.2 }, { stock: -1 }, { stock: null },
      { version: undefined }, { version: -1 }, { skuCode: '' }, { spuName: ' ' }, { status: 'OFF_SHELF' },
      { category: 1 }, { description: {} }, { origin: true }, { unit: [] },
    ]) {
      expect(() => checkedCatalog([{ ...item, ...change }], tenant)).toThrow();
    }
    expect(checkedCatalog([{ ...item, price: 0.01 }], tenant)[0].price).toBe(0.01);
  });

  it('retains only the recorded labels even when names and promotional fields coincide', () => {
    const [a, b] = checkedCatalog([
      { ...item, origin: '甲园', category: '调味品', certification: '已撤回认证' },
      { ...item, id: 8, skuCode: 'OIL-B', origin: '乙园', promotion: '秒杀' },
    ], tenant);
    expect(productTags(a).map(t => t.text)).toEqual(['甲园', '调味品']);
    expect(productTags(b).map(t => t.text)).toEqual(['乙园']);
  });
});

describe('sameOffer', () => {
  it('compares product identity, terms and availability before opening checkout', () => {
    expect(sameOffer(item, { ...item })).toBe(true);
    expect(sameOffer(item, undefined)).toBe(false);
    for (const change of [
      { id: 8 }, { skuCode: 'OIL-B' }, { spuName: '新规格' }, { tenantId: 'global' },
      { price: 8.51 }, { stock: 0 }, { stock: 4 }, { version: 3 }, { unit: '箱' },
      { origin: '甲园' }, { description: '仅限自提' }, { category: '调味品' }, { status: 'OFF_SHELF' },
    ]) {
      expect(sameOffer(item, { ...item, ...change })).toBe(false);
    }
    const sold = { ...item, stock: 0 };
    expect(sameOffer(sold, sold)).toBe(false);
  });
});
