import type { Product } from '../types/api';
import { formatStock } from './format';

export type TagTone = 'green' | 'amber' | 'red' | 'blue';

export interface ProductTag {
  text: string;
  tone: TagTone;
}

const TONE_CLASSES: Record<TagTone, string> = {
  green: 'bg-green-100 text-green-700',
  amber: 'bg-amber-100 text-amber-700',
  red: 'bg-red-100 text-red-600',
  blue: 'bg-sky-100 text-sky-700',
};

export function tagClass(tone: TagTone): string {
  return TONE_CLASSES[tone];
}

/** Only use fields explicitly recorded in the catalog. */
export function productTags(p: Product): ProductTag[] {
  const tags: ProductTag[] = [];
  if (p.origin?.trim()) tags.push({ text: p.origin.trim(), tone: 'green' });
  if (p.category?.trim() && p.category.trim() !== p.origin?.trim()) {
    tags.push({ text: p.category.trim(), tone: 'blue' });
  }
  return tags;
}

export interface StockMeta {
  text: string;
  soldOut: boolean;
  low: boolean;
}

/** 剩余库存实时徽章：售罄/紧张/常规三态 */
export function stockMeta(p: Product): StockMeta {
  if (p.stock <= 0) {
    return { text: '已抢光', soldOut: true, low: false };
  }
  if (p.stock <= 30) {
    return { text: `仅剩 ${formatStock(p.stock)} 件`, soldOut: false, low: true };
  }
  return { text: `库存 ${formatStock(p.stock)} 件`, soldOut: false, low: false };
}
