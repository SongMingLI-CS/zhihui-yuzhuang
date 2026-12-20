import type { Product } from '../types/api';
import { hasValidQuote } from './intent';

const nonblank = (value: unknown) => typeof value === 'string' && value.trim().length > 0;
const whole = (value: number) => Number.isSafeInteger(value) && value >= 0;

function validProduct(row: unknown, shop: string): row is Product {
  if (!row || typeof row !== 'object' || Array.isArray(row)) return false;
  const p = row as Product;
  return (p.tenantId === shop || p.tenantId === 'global')
    && p.status === 'ON_SALE'
    && whole(p.id) && p.id > 0 && whole(p.stock) && whole(p.version)
    && nonblank(p.skuCode) && nonblank(p.spuName)
    && hasValidQuote(p.price)
    && [p.category, p.origin, p.unit, p.description, p.detail, p.imageUrl]
      .every(field => field == null || typeof field === 'string')
    && (p.stockAlert == null || whole(p.stockAlert));
}

/** An untrusted or ambiguous response must never look like a valid empty shop. */
export function checkedCatalog(data: unknown, shop: string): Product[] {
  if (!nonblank(shop) || !Array.isArray(data)) throw new Error('商品列表格式异常');
  const ids = new Set<number>();
  const products: Product[] = [];
  for (const row of data) {
    if (!validProduct(row, shop) || ids.has(row.id)) throw new Error('商品资料待核对');
    ids.add(row.id);
    products.push(row);
  }
  return products;
}

export function sameOffer(previous: Product, current?: Product): current is Product {
  return !!current && current.stock > 0 && current.status === 'ON_SALE'
    && current.id === previous.id && current.tenantId === previous.tenantId
    && current.skuCode === previous.skuCode && current.spuName === previous.spuName
    && current.price === previous.price && current.stock === previous.stock
    && current.version === previous.version && current.unit === previous.unit
    && current.origin === previous.origin && current.category === previous.category
    && current.description === previous.description;
}
