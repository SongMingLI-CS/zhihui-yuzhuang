import { csrfForGateway } from './csrf';
import axios, { type AxiosResponse } from 'axios';
import { AI_BASE, API_BASE, ORDER_CREDENTIALS_KEY, TENANT_ID } from '../config';
import { credentialKey } from './intent';
import type {
  AgriQARequest,
  AgriQAResponse,
  ApiResponse,
  GuestOrderCancelRequest,
  GuestOrderListEntry,
  GuestOrderLookupRequest,
  GuestOrderLookupResponse,
  OrderCheckoutRequest,
  OrderCheckoutResponse,
  Product,
} from '../types/api';

/** 业务/网络错误统一封装（携带契约 code 与 HTTP 状态） */
export class ApiError extends Error {
  code: string;
  httpStatus: number;

  constructor(message: string, code = 'UNKNOWN', httpStatus = 0) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
    this.httpStatus = httpStatus;
  }
}

const http = axios.create({ timeout: 20000 });
// The H5 has no sign-in endpoint. It never reads a stored bearer token.
if (typeof window !== 'undefined') {
  try { window.localStorage.removeItem('yuzhuang.access_token'); } catch { /* private mode */ }
}

http.interceptors.request.use((config) => {
  config.headers.set('X-Tenant-Id', TENANT_ID);
  if (typeof window !== 'undefined') {
    const url = config.url ?? '';
    if (new URL(url, window.location.href).origin !== window.location.origin) {
      throw new ApiError('请使用同源网关访问订单和问答服务');
    }
    const proof = csrfForGateway(url, config.method ?? 'GET', window.location.origin, document.cookie);
    if (proof) config.headers.set('X-CSRF-Token', proof);
  }
  return config;
});

/** 拆解统一包裹：code === '00000' 返回 data，否则抛业务错误 */
async function unwrap<T>(res: AxiosResponse<ApiResponse<T>>): Promise<T> {
  const body = res.data;
  if (body && body.code === '00000') {
    return body.data as T;
  }
  throw new ApiError(body?.message || '业务处理失败', body?.code || 'UNKNOWN', res.status);
}

/** 将任意异常规范为 ApiError（优先取服务端 message） */
export function toApiError(err: unknown): ApiError {
  if (err instanceof ApiError) {
    return err;
  }
  if (axios.isAxiosError(err)) {
    const data = err.response?.data as ApiResponse<unknown> | undefined;
    const status = err.response?.status ?? 0;
    return new ApiError(
      data?.message || err.message || '网络异常，请稍后重试',
      data?.code || (status ? `HTTP_${status}` : 'NETWORK_ERROR'),
      status,
    );
  }
  return new ApiError(err instanceof Error ? err.message : '网络异常，请稍后重试');
}

/* ===================== 特产商品 ===================== */

export async function fetchProducts(): Promise<Product[]> {
  const res = await http.get<ApiResponse<Product[]>>(`${API_BASE}/products`, {
    timeout: 10000,
  });
  return unwrap(res);
}

/* ===================== 特产下单（幂等 + 多租户 Header） ===================== */

export async function checkoutOrder(
  payload: OrderCheckoutRequest,
  idempotencyKey: string,
): Promise<OrderCheckoutResponse> {
  const res = await http.post<ApiResponse<OrderCheckoutResponse>>(
    `${API_BASE}/orders/checkout`,
    payload,
    {
      // One opaque purchase ID is retained across an interrupted response.
      headers: { 'X-Idempotency-Key': idempotencyKey },
      timeout: 20000,
    },
  );
  return unwrap(res);
}

/* ===================== 本人订单查询/取消（匿名，凭证鉴权） ===================== */

const currentStoreKey = credentialKey(ORDER_CREDENTIALS_KEY, TENANT_ID);

/** A legacy proof is accessed only on explicit request for an exact order number. */
export function legacyProof(orderNo: string): string | null {
  try {
    const items = JSON.parse(window.localStorage.getItem(ORDER_CREDENTIALS_KEY) ?? '{}');
    if (items && !Array.isArray(items) && Object.prototype.hasOwnProperty.call(items, orderNo)
        && typeof items[orderNo] === 'string' && /^[A-Za-z0-9_-]{32}$/.test(items[orderNo])) {
      return items[orderNo];
    }
  } catch { /* Never infer a different store from unreadable legacy data. */ }
  return null;
}

/**
 * 本地保存下单返回的查询凭证（凭证可用于取消，按敏感信息处理）。
 *
 * 凭证只用于本人订单查询/取消；服务端仅保存其 PBKDF2 哈希，无法反查。
 */
export function saveOrderCredential(orderNo: string, queryToken?: string | null): boolean {
  if (!orderNo || !queryToken || typeof window === 'undefined') return false;
  try {
    const raw = window.localStorage.getItem(currentStoreKey);
    const map = raw ? (JSON.parse(raw) as Record<string, string>) : {};
    if (!map || typeof map !== 'object' || Array.isArray(map)) return false;
    delete map[orderNo];
    map[orderNo] = queryToken;
    const recent = Object.fromEntries(Object.entries(map).slice(-20));
    window.localStorage.setItem(currentStoreKey, JSON.stringify(recent));
    return listOrderCredentials().some((item) => item.orderNo === orderNo && item.queryToken === queryToken);
  } catch {
    return false;
  }
}

export async function recoverGuestOrder(intent: { idempotencyKey: string; recoveryToken: string }) {
  const res = await http.post<ApiResponse<GuestOrderLookupResponse>>(
    `${API_BASE}/orders/guest/recover`,
    { idempotencyKey: intent.idempotencyKey, recoveryToken: intent.recoveryToken },
    { timeout: 15000 },
  );
  return unwrap(res);
}

/** 读取本地已保存的订单凭证（订单号 → 凭证，倒序）。 */
export function listOrderCredentials(): Array<{ orderNo: string; queryToken: string }> {
  if (typeof window === 'undefined') return [];
  try {
    const raw = window.localStorage.getItem(currentStoreKey);
    if (!raw) return [];
    const map = JSON.parse(raw) as Record<string, string>;
    return Object.entries(map)
      .filter(([no, proof]) => no.length > 0 && typeof proof === 'string' && proof.length > 0)
      .map(([orderNo, queryToken]) => ({ orderNo, queryToken }))
      .reverse();
  } catch {
    return [];
  }
}

/** 删除本地保存的订单凭证（如用户清理记录）。 */
export function removeOrderCredential(orderNo: string, legacy = false): boolean {
  const key = legacy ? ORDER_CREDENTIALS_KEY : currentStoreKey;
  if (typeof window === 'undefined') return false;
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return true;
    const map = JSON.parse(raw) as Record<string, string>;
    if (!map || typeof map !== 'object' || Array.isArray(map)) return false;
    delete map[orderNo];
    window.localStorage.setItem(key, JSON.stringify(map));
    const saved = JSON.parse(window.localStorage.getItem(key) ?? '{}');
    return !Object.prototype.hasOwnProperty.call(saved, orderNo);
  } catch {
    return false;
  }
}

/** 本人订单查询（需订单号 + 查询凭证；返回脱敏状态）。 */
export async function lookupGuestOrder(
  payload: GuestOrderLookupRequest,
): Promise<GuestOrderLookupResponse> {
  const res = await http.post<ApiResponse<GuestOrderLookupResponse>>(
    `${API_BASE}/orders/guest/lookup`,
    payload,
    { timeout: 15000 },
  );
  return unwrap(res);
}

/** 批量查询本人订单（订单中心列表；仅校验通过的返回脱敏摘要）。 */
export async function listGuestOrders(
  items: Array<{ orderNo: string; queryToken: string }>,
): Promise<GuestOrderListEntry[]> {
  if (items.length === 0) return [];
  const res = await http.post<ApiResponse<GuestOrderListEntry[]>>(
    `${API_BASE}/orders/guest/list`,
    { items: items.slice(0, 20) },
    { timeout: 20000 },
  );
  return unwrap(res);
}

/** 本人取消未支付订单（需订单号 + 查询凭证；服务端含库存回补）。 */
export async function cancelGuestOrder(
  payload: GuestOrderCancelRequest,
): Promise<GuestOrderLookupResponse> {
  const res = await http.post<ApiResponse<GuestOrderLookupResponse>>(
    `${API_BASE}/orders/guest/cancel`,
    payload,
    { timeout: 15000 },
  );
  return unwrap(res);
}

/* ===================== 农技问答（RAG 防幻觉溯源） ===================== */

export async function askAgri(payload: AgriQARequest): Promise<AgriQAResponse> {
  const res = await http.post<ApiResponse<AgriQAResponse>>(`${AI_BASE}/qa/ask`, payload, {
    timeout: 60000,
  });
  return unwrap(res);
}

export async function askAgriStreaming(
  payload: AgriQARequest,
  callbacks: { onToken: (token: string) => void; onCitations?: (citations: AgriQAResponse['citations']) => void; signal?: AbortSignal },
): Promise<AgriQAResponse> {
  // The service currently exposes a validated JSON response only.
  if (callbacks.signal?.aborted) throw new DOMException('Aborted', 'AbortError');
  const data = await askAgri(payload);
  if (callbacks.signal?.aborted) throw new DOMException('Aborted', 'AbortError');
  callbacks.onToken(data.answer);
  callbacks.onCitations?.(data.citations);
  return data;
}
