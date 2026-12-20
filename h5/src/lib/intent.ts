/** Only opaque purchase and recovery identifiers are persisted. Never store the address here. */
export interface PurchaseIntent {
  skuId: number;
  idempotencyKey: string;
  recoveryToken: string;
}

const prefix = (tenant: string) => 'yuzhuang.intent.v1.' + encodeURIComponent(tenant) + '.';

export const credentialKey = (base: string, tenant: string) =>
  base + '.tenant.' + encodeURIComponent(tenant);

export function isIntentKey(key: string, tenant: string): boolean {
  const start = prefix(tenant);
  return key.startsWith(start) && /^[1-9][0-9]*$/.test(key.slice(start.length));
}

/** Never use Storage.clear(). An origin may serve several shops or an admin UI. */
export function clearStoreRecords(store: Storage, base: string, tenant: string): void {
  const keys = [credentialKey(base, tenant)];
  for (let i = 0; i < store.length; i += 1) {
    const key = store.key(i);
    if (key && isIntentKey(key, tenant)) keys.push(key);
  }
  for (const key of keys) {
    store.removeItem(key);
    if (store.getItem(key) !== null) throw new Error('订单记录未清除');
  }
}

function randomId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(24));
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_');
}

function read(store: Storage, key: string, skuId: number): PurchaseIntent | null {
  const raw = store.getItem(key);
  if (raw === null) return null;
  const record = JSON.parse(raw) as PurchaseIntent;
  if (!record || record.skuId !== skuId || !/^h5r-[a-zA-Z0-9_-]{32}$/.test(record.idempotencyKey)
      || !/^[a-zA-Z0-9_-]{32}$/.test(record.recoveryToken) || record.idempotencyKey.includes(record.recoveryToken)) {
    throw new Error('原订单记录异常，请先核对订单');
  }
  return { skuId, idempotencyKey: record.idempotencyKey, recoveryToken: record.recoveryToken };
}

export function beginIntent(store: Storage, tenant: string, skuId: number): PurchaseIntent {
  const key = prefix(tenant) + skuId;
  const current = read(store, key, skuId);
  if (current) return current;
  const created = { skuId, idempotencyKey: 'h5r-' + randomId(), recoveryToken: randomId() };
  store.setItem(key, JSON.stringify(created));
  const saved = read(store, key, skuId);
  if (!saved || saved.idempotencyKey !== created.idempotencyKey || saved.recoveryToken !== created.recoveryToken) {
    throw new Error('订单恢复凭证未保存');
  }
  return created;
}

export function pendingIntents(store: Storage, tenant: string): PurchaseIntent[] {
  const rows: PurchaseIntent[] = [];
  const start = prefix(tenant);
  for (let i = 0; i < store.length; i += 1) {
    const key = store.key(i);
    if (!key || !isIntentKey(key, tenant)) continue;
    const sku = Number(key.slice(start.length));
    if (!Number.isSafeInteger(sku) || sku <= 0) continue;
    const row = read(store, key, sku);
    if (row) rows.push(row);
  }
  return rows;
}

export function ownsIntent(store: Storage, tenant: string, intent: PurchaseIntent): boolean {
  const current = read(store, prefix(tenant) + intent.skuId, intent.skuId);
  return current?.idempotencyKey === intent.idempotencyKey && current.recoveryToken === intent.recoveryToken;
}

export function clearIntent(store: Storage, tenant: string, intent: PurchaseIntent): void {
  const key = prefix(tenant) + intent.skuId;
  if (ownsIntent(store, tenant, intent)) {
    store.removeItem(key);
  }
}

export function checkoutOutcome(code: string) {
  switch (code) {
    case 'B2001': return 'stock';
    case 'B2002':
    case 'B2008': return 'pending';
    case 'B2003': return 'closed';
    case 'B2005': return 'price';
    case 'B2006': return 'mismatch';
    case 'A1004': return 'unavailable';
    case 'A1001': return 'invalid';
    default: return 'unknown';
  }
}
