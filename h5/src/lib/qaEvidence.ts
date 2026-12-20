/** A complete response is checked before publication. Keep this contract in both isolated builds. */
import type { Citation } from '../types/api';

export interface QaView {
  mode: 'generated' | 'evidence_only' | 'refused' | 'error' | 'invalid';
  text: string;
  claims: { text: string; source: number }[];
  citations: Citation[];
  requestId?: string;
}

function empty(mode: QaView['mode'], text: string): QaView {
  return { mode, text, claims: [], citations: [] };
}

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function date(value: unknown): value is string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const time = Date.parse(value + 'T00:00:00Z');
  return Number.isFinite(time) && new Date(time).toISOString().slice(0, 10) === value;
}

function validSource(item: unknown, tenant: string | undefined, today: string): item is Citation {
  if (!record(item) || typeof item.tenantId !== 'string' || !item.tenantId.trim()
    || (item.tenantId !== 'global' && item.tenantId !== tenant)
    || typeof item.docTitle !== 'string' || !item.docTitle.trim()
    || typeof item.chunkText !== 'string' || !item.chunkText.trim()
    || typeof item.contentSha256 !== 'string' || !/^[0-9a-f]{64}$/.test(item.contentSha256)
    || typeof item.version !== 'number' || !Number.isSafeInteger(item.version) || item.version < 1
    || typeof item.similarityScore !== 'number' || !Number.isFinite(item.similarityScore)
    || item.similarityScore < 0 || item.similarityScore > 1
    || (item.pageNumber != null && (typeof item.pageNumber !== 'number'
      || !Number.isSafeInteger(item.pageNumber) || item.pageNumber < 1))) return false;
  if (item.validFrom == null && item.validUntil == null) return true;
  return date(item.validFrom) && date(item.validUntil) && item.validFrom <= today && today <= item.validUntil;
}

const sentences = /[。！？!?\n]+/;

export function presentQa(data: unknown, tenant?: string, now = Date.now()): QaView {
  const invalid = empty('invalid', '未能核对回答来源，已隐藏本次内容。请稍后重试。');
  if (!record(data) || !Array.isArray(data.citations)) return invalid;
  if (data.mode === 'refused') {
    return data.citations.length === 0
      ? empty('refused', '缺少可用依据，暂不作答。请向当地农技人员或政策主管部门核实。') : invalid;
  }
  if ((data.mode !== 'generated' && data.mode !== 'evidence_only') || !data.citations.length) return invalid;
  const today = new Date(now + 8 * 3600_000).toISOString().slice(0, 10);
  const revisions = new Map<string, string>();
  const citations: Citation[] = [];
  for (const item of data.citations) {
    if (!validSource(item, tenant, today)) return invalid;
    const key = JSON.stringify([item.tenantId, item.docTitle]);
    const revision = JSON.stringify([item.version, item.contentSha256, item.validFrom, item.validUntil]);
    if (revisions.has(key) && revisions.get(key) !== revision) return invalid;
    revisions.set(key, revision);
    citations.push(item);
  }
  if (data.mode === 'evidence_only') {
    return { ...empty('evidence_only', '仅展示资料摘录，尚未形成可靠答复。请展开原文并向当地农技人员核实。'), citations };
  }
  if (typeof data.answer !== 'string' || data.answer.length > 2400) return invalid;
  const used = new Set<number>();
  const claims: QaView['claims'] = [];
  // Also accept a full stop immediately before a reference in legacy responses.
  for (const part of data.answer.replace(/。(?=\[依据)/g, '').split(sentences)) {
    if (!part.trim()) continue;
    const match = /^([^[\]]+)\[依据([1-9][0-9]{0,5})\]$/.exec(part.trim());
    if (!match) return invalid;
    const text = match[1].trim();
    const source = Number(match[2]);
    const citation = citations[source - 1];
    if (!text || used.has(source) || !citation
      || !citation.chunkText.split(sentences).some((line) => line.trim() === text)) return invalid;
    used.add(source);
    claims.push({ text, source });
  }
  return claims.length ? { mode: 'generated', text: '已核对原文', claims, citations } : invalid;
}

export function qaFailure(error: unknown): QaView {
  const response = record(error) && record(error.response) ? error.response : {};
  const header = record(response.headers) ? response.headers['x-request-id'] : undefined;
  const id = record(response.data) ? response.data.requestId : undefined;
  const message = response.status === 401 || response.status === 403 ? '请核对登录与访问权限。'
    : response.status === 422 ? '请检查问题长度和内容。'
    : response.status === 429 ? '提问过于频繁，请稍后再试。'
    : '请稍后重试。';
  const view = empty('error', '暂时无法取得答复。' + message);
  if (typeof id === 'string' && id === header && /^[A-Za-z0-9._-]{1,64}$/.test(id)) view.requestId = id;
  return view;
}
