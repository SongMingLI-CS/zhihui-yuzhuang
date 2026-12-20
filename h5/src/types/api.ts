/**
 * 智汇于庄 H5 · 契约类型（严格对齐 docs/api-spec.yaml 与 backend/ai-service DTO）
 */

/** 后端统一响应包裹（backend Spring Boot 与 ai-service FastAPI 一致） */
export interface ApiResponse<T> {
  code: string;
  message: string;
  data: T | null;
  timestamp: number;
  requestId: string;
}

export interface PageResult<T> { items: T[]; page: number; pageSize: number; total: number; totalPages: number }

/* ===================== 特产商品（GET /api/v1/products） ===================== */

export interface Product {
  id: number;
  skuCode: string;
  spuName: string;
  price: number;
  stock: number;
  status: string;
  tenantId: string;
  description?: string | null;
  imageUrl?: string | null;
  version: number;
  /** 阶段 C 扩展：分类 / 单位 / 产地 / 详情 / 库存预警阈值 */
  category?: string | null;
  unit?: string | null;
  origin?: string | null;
  detail?: string | null;
  stockAlert?: number | null;
}

/* ===================== 特产下单（POST /api/v1/orders/checkout） ===================== */

export type OrderSource = 'H5_PRIVATE' | 'DOUYIN' | 'KUAISHOU' | 'B2B_PORTAL';

export interface OrderItemRequest {
  skuId: number;
  quantity: number;
  expectedUnitPrice: number;
}

export interface ReceiverAddress {
  recipientName: string;
  phone: string;
  detailedAddress: string;
}

export interface OrderCheckoutRequest {
  orderSource: OrderSource;
  remark?: string;
  items: OrderItemRequest[];
  receiverAddress: ReceiverAddress;
  recoveryToken?: string;
}

export interface OrderCheckoutResponse {
  orderNo: string;
  totalAmount: number;
  status: string;
  expireTime: number | null;
  replayed?: boolean;
  /**
   * 本人订单查询凭证（仅下单响应返回一次）。
   *
   * 订单中心用它查询/取消订单；仅凭订单号无法读取订单（服务端 PBKDF2 校验）。
   */
  queryToken?: string | null;
}

/* ===================== 本人订单查询（匿名，凭证鉴权） ===================== */

export interface GuestOrderLookupRequest {
  orderNo: string;
  queryToken: string;
}

export interface GuestOrderCancelRequest {
  orderNo: string;
  queryToken: string;
  reason?: string;
}

/** 已脱敏的订单状态（不含完整手机号/地址） */
export interface GuestOrderLookupResponse {
  orderNo: string;
  status: string | null;
  fulfillmentStatus: string | null;
  totalAmount: number;
  recipientNameMasked: string;
  recipientPhoneMasked: string;
  addressMasked: string;
  carrier?: string | null;
  trackingNo?: string | null;
  shippedAt?: number | null;
  cancelReason?: string | null;
  createdAt?: number | null;
}

/** 批量本人订单查询的单条结果（valid=false 表示凭证未通过） */
export interface GuestOrderListEntry {
  orderNo: string;
  valid: boolean;
  error?: string | null;
  order?: GuestOrderLookupResponse | null;
}

/* ===================== 农技问答（POST /ai/v1/qa/ask） ===================== */

export type AgriCategory = 'DISEASE_PEST' | 'FERTILIZER' | 'POLICY' | 'GENERAL';

export interface AgriQARequest {
  question: string;
  category?: AgriCategory;
  sessionId?: string | null;
}

export interface Citation {
  contentSha256: string;
  validFrom?: string | null;
  validUntil?: string | null;
  tenantId: string;
  version: number;
  docTitle: string;
  pageNumber?: number | null;
  chunkText: string;
  similarityScore: number;
}

export interface AgriQAResponse {
  mode: 'generated' | 'evidence_only' | 'refused';
  answer: string;
  disclaimer?: string | null;
  citations: Citation[];
}
