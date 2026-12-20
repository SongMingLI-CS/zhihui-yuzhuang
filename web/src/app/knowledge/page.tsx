'use client';

import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent } from 'react';
import {
  BookOpenCheck,
  Bot,
  FileText,
  Info,
  Layers,
  Library,
  Loader2,
  MessageSquareText,
  RefreshCw,
  Search,
  UploadCloud,
} from 'lucide-react';
import { Card } from '@/components/ui/Card';
import { Badge } from '@/components/ui/Badge';
import { PageHeader } from '@/components/ui/PageHeader';
import { EmptyBlock } from '@/components/ui/StateView';
import { useToast } from '@/components/ui/Toast';
import { QaDrawer } from '@/components/knowledge/QaDrawer';
import { getCurrentUser, subscribeAuth } from '@/lib/auth';
import { fetchKnowledgeDocs, previewKnowledgeDoc, reviewKnowledgeDoc, toApiError, uploadKnowledgeDoc } from '@/lib/http';
import type { KnowledgeDocMeta, KnowledgePreview, ReviewStatus } from '@/lib/types';
import { formatInt } from '@/lib/format';

const STATUS_META: Record<ReviewStatus, { label: string; tone: 'green' | 'amber' | 'red' }> = {
  APPROVED: { label: '已批准', tone: 'green' },
  PENDING_REVIEW: { label: '待审核', tone: 'amber' },
  REJECTED: { label: '不公开', tone: 'red' },
};
function reviewState(doc: KnowledgeDocMeta) {
  return doc.version > 0 && /^[a-f0-9]{64}$/.test(doc.contentSha256) && STATUS_META[doc.reviewStatus]
    ? STATUS_META[doc.reviewStatus] : { label: '需重新登记', tone: 'amber' as const };
}

/** 租户显示名：global → 全局知识库；其余回退租户 ID。 */
function tenantLabel(tenantId: string): string {
  return tenantId === 'global' ? '全局知识库' : tenantId;
}

/** 展示时间：ISO 掐头为「YYYY-MM-DD HH:mm」。 */
function fmtCreated(iso: string): string {
  return iso ? iso.replace('T', ' ').slice(0, 16) : '';
}

function toViewDoc(meta: KnowledgeDocMeta) {
  return { ...meta, tenantName: tenantLabel(meta.tenantId), createdAt: fmtCreated(meta.createdAt) };
}

export default function KnowledgePage() {
  const { notify } = useToast();
  const fileRef = useRef<HTMLInputElement | null>(null);
  const [query, setQuery] = useState('');
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [initialQuestion, setInitialQuestion] = useState<string | null>(null);

  // 真实知识库元数据（ai-service /knowledge/docs），null=首次加载中
  const [realDocs, setRealDocs] = useState<KnowledgeDocMeta[] | null>(null);
  const [listState, setListState] = useState<'loading' | 'ready' | 'error'>('loading');
  const [policy, setPolicy] = useState(false);
  const [from, setFrom] = useState('');
  const [until, setUntil] = useState('');
  const [uploading, setUploading] = useState(false);
  const [user, setUser] = useState(getCurrentUser);
  const [preview, setPreview] = useState<(KnowledgePreview & { reviewStatus: ReviewStatus }) | null>(null);
  const [reviewBusy, setReviewBusy] = useState(false);
  const [checked, setChecked] = useState(false);
  const audience = useRef(0);
  const listing = useRef(0);
  const dialog = useRef<HTMLDialogElement>(null);
  const canReview = user?.role === 'VILLAGE' || user?.role === 'PLATFORM_ADMIN';
  const canUpload = canReview || (user?.role === 'COOPERATIVE' && user.tenantId !== 'global');

  const refreshDocs = useCallback(async () => {
    const seq = ++listing.current;
    setListState('loading');
    try {
      const list = await fetchKnowledgeDocs();
      if (seq !== listing.current) return;
      setRealDocs(list);
      setListState('ready');
    } catch (err) {
      if (seq !== listing.current) return;
      setListState('error');
      setRealDocs([]);
      notify('error', '知识库列表加载失败', toApiError(err).message);
    }
  }, [notify]);
  useEffect(() => {
    const stop = subscribeAuth((next) => {
      ++audience.current;
      ++listing.current;
      setReviewBusy(false);
      setChecked(false);
      setUploading(false);
      setPolicy(false);
      setFrom('');
      setUntil('');
      setUser(next);
      setPreview(null);
      setRealDocs(null);
      if (next) void refreshDocs();
    });
    return () => { ++audience.current; ++listing.current; stop(); };
  }, [refreshDocs]);

  useEffect(() => {
    if (preview && !dialog.current?.open) dialog.current?.showModal();
  }, [preview]);

  useEffect(() => {
    void refreshDocs();
  }, [refreshDocs]);

  async function handleFileChange(e: ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file || !canUpload || uploading || reviewBusy) return;
    if (policy && (!from || !until || until < from)) {
      notify('error', '无法提交', '政策资料需要完整有效的起止日期。');
      return;
    }
    const owner = audience.current;
    setUploading(true);
    try {
      const result = await uploadKnowledgeDoc(file, policy ? { from, until } : undefined);
      if (owner !== audience.current) return;
      notify('success', '等待审核', `《${result.title}》第 ${result.version} 版，共 ${result.chunks} 片。批准后才可参与问答。`);
      await refreshDocs();
    } catch (err) {
      if (owner !== audience.current) return;
      notify('error', '入库失败', toApiError(err).message);
    } finally {
      if (owner === audience.current) setUploading(false);
    }
  }

  const totalChunks = useMemo(
    () => (realDocs ?? []).reduce((s, d) => s + d.chunks, 0),
    [realDocs],
  );

  const docs = useMemo(() => {
    const q = query.trim().toLowerCase();
    const source = (realDocs ?? []).map(toViewDoc);
    if (!q) return source;
    return source.filter(
      (d) =>
        d.title.toLowerCase().includes(q) ||
        d.tenantName.toLowerCase().includes(q) ||
        d.source.toLowerCase().includes(q),
    );
  }, [realDocs, query]);

  const inspect = async (doc: KnowledgeDocMeta) => {
    if (!canReview || reviewBusy || uploading) return;
    const owner = audience.current;
    setReviewBusy(true);
    setChecked(false);
    try {
      const data = await previewKnowledgeDoc(doc);
      if (owner !== audience.current) return;
      if (data.title !== doc.title || data.tenantId !== doc.tenantId || data.version !== doc.version ||
          data.contentSha256 !== doc.contentSha256 || !data.chunks?.length || data.chunks.length !== doc.chunks) {
        throw new Error('版本或切片已变化，请刷新列表');
      }
      setPreview({ ...data, reviewStatus: doc.reviewStatus });
    } catch (err) {
      if (owner !== audience.current) return;
      notify('error', '无法核对文档', toApiError(err).message);
      await refreshDocs();
    } finally {
      if (owner === audience.current) setReviewBusy(false);
    }
  };

  const decide = async (status: 'APPROVED' | 'REJECTED') => {
    if (!canReview || !preview || !checked || reviewBusy) return;
    const owner = audience.current;
    setReviewBusy(true);
    try {
      await reviewKnowledgeDoc(preview, status);
      if (owner !== audience.current) return;
      notify('success', status === 'APPROVED' ? '已批准此版本' : '此版本已停止参与问答', preview.title);
    } catch (err) {
      if (owner === audience.current) notify('error', '请重新核对当前版本', toApiError(err).message);
    } finally {
      if (owner === audience.current) {
        setPreview(null);
        setChecked(false);
        await refreshDocs();
        if (owner === audience.current) setReviewBusy(false);
      }
    }
  };

  const actionFor = (doc: KnowledgeDocMeta) => {
    const available = doc.reviewStatus !== 'REJECTED' && doc.version > 0 && /^[a-f0-9]{64}$/.test(doc.contentSha256);
    if (canReview && available && (doc.tenantId === 'global' || doc.tenantId === user?.tenantId)) {
      return <button type="button" disabled={reviewBusy || uploading} onClick={() => void inspect(doc)}
        className="rounded-lg bg-brand-50 px-2 py-1 text-xs font-semibold text-brand-700">
        {doc.reviewStatus === 'APPROVED' ? '查看或撤回' : '核对并审核'}
      </button>;
    }
    return <span className="text-xs text-slate-500">{doc.reviewStatus === 'APPROVED' ? '已批准' : '未公开'}</span>;
  };

  const openEmpty = () => {
    setInitialQuestion(null);
    setDrawerOpen(true);
  };

  return (
    <div className="page-stack">
      <PageHeader
        eyebrow="KNOWLEDGE & RAG"
        title="农技知识库"
        description="核对入库切片与版本，审核通过后可用于农技问答。"
        actions={
          <Badge tone={listState === 'error' ? 'red' : listState === 'ready' ? 'green' : 'amber'}>
            <Info size={12} />
            {listState === 'ready' ? '实时数据' : listState === 'error' ? '加载失败' : '加载中'}
          </Badge>
        }
      />

      {/* 概览条 */}
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
        <Card padded className="sm:col-span-1">
          <div className="flex items-center gap-3">
            <span className="grid h-10 w-10 place-items-center rounded-xl bg-brand-50 text-brand-600">
              <Library size={18} />
            </span>
            <div>
              <p className="num text-xl font-bold text-slate-800">{realDocs?.length ?? 0} 篇</p>
              <p className="text-xs text-slate-400">已登记及历史文献</p>
            </div>
          </div>
        </Card>
        <Card padded className="sm:col-span-1">
          <div className="flex items-center gap-3">
            <span className="grid h-10 w-10 place-items-center rounded-xl bg-sky-50 text-sky-600">
              <Layers size={18} />
            </span>
            <div>
              <p className="num text-xl font-bold text-slate-800">{formatInt(totalChunks)}</p>
              <p className="text-xs text-slate-400">检索切片（Chunk）总数</p>
            </div>
          </div>
        </Card>
        <Card padded className="sm:col-span-1">
          <div className="flex items-center gap-3">
            <span className="grid h-10 w-10 place-items-center rounded-xl bg-violet-50 text-violet-600">
              <MessageSquareText size={18} />
            </span>
            <div>
              <p className="text-xl font-bold text-slate-800">RAG 沙盒</p>
              <p className="text-xs text-slate-400">仅使用已审核版本</p>
            </div>
          </div>
        </Card>
      </div>

      {preview && canReview && (
        <dialog ref={dialog} onClose={() => setPreview(null)} aria-labelledby="review-title"
          className="max-h-[88vh] w-[94vw] max-w-2xl rounded-2xl bg-white p-5 text-slate-800 shadow-lg backdrop:bg-slate-950/40">
          <h2 id="review-title" className="break-words text-lg font-bold">{preview.title} · 第 {preview.version} 版</h2>
          <p className="my-1 text-xs text-slate-500">{tenantLabel(preview.tenantId)} · {preview.chunks.length} 个切片</p>
          <p className="my-1 text-sm">类别 {preview.category} · {preview.validFrom && preview.validUntil
            ? <>有效期 {preview.validFrom} 至 {preview.validUntil}（北京时间）</>
            : '未登记有效期。政策资料请驳回补齐。'}</p>
          <p className="break-all font-mono text-[11px] text-slate-500">SHA-256 {preview.contentSha256}</p>
          <div className="my-3 max-h-[44vh] overflow-auto rounded-xl border p-3">
            {preview.chunks.map((part, n) => (
              <section key={n} className="mb-4">
                <h3 className="text-xs text-slate-500">切片 {n + 1}{part.page != null ? ` · 第 ${part.page} 页` : ''}</h3>
                <p className="whitespace-pre-wrap break-words text-sm leading-6">{part.text}</p>
              </section>
            ))}
          </div>
          <label className="flex gap-2 text-sm">
            <input type="checkbox" checked={checked} onChange={(event) => setChecked(event.target.checked)} />
            我已核对以上版本、内容和适用范围
          </label>
          <div className="mt-4 flex flex-wrap justify-end gap-3 text-sm">
            <button type="button" onClick={() => setPreview(null)} disabled={reviewBusy}>关闭</button>
            <button type="button" className="rounded-lg border border-red-200 p-2 text-red-700"
              disabled={reviewBusy || !checked} onClick={() => void decide('REJECTED')}>
              {preview.reviewStatus === 'APPROVED' ? '撤回此版本' : '驳回'}
            </button>
            {preview.reviewStatus === 'PENDING_REVIEW' && (
              <button type="button" className="rounded-lg bg-brand-700 p-2 text-white disabled:opacity-40"
                disabled={reviewBusy || !checked} onClick={() => void decide('APPROVED')}>批准此版本</button>
            )}
          </div>
        </dialog>
      )}
      {canUpload && (
        <fieldset disabled={uploading || reviewBusy} className="flex flex-wrap items-center gap-3 rounded-xl border bg-white p-3 text-sm">
          <legend className="px-1 font-semibold">下一份上传资料</legend>
          <label><input type="checkbox" checked={policy} onChange={(e) => setPolicy(e.target.checked)} /> 政策文件</label>
          {policy ? <>
            <label>生效日 <input type="date" className="control" value={from} onChange={(e) => setFrom(e.target.value)} /></label>
            <label>截止日 <input type="date" className="control" min={from} value={until} onChange={(e) => setUntil(e.target.value)} /></label>
            <span className="text-xs text-slate-500">按北京时间计算，含起止日。请对照原件。</span>
          </> : <span className="text-xs text-slate-500">普通资料。政策文件请先勾选并核对有效期。</span>}
        </fieldset>
      )}
      <Card
        title="已切片文献"
        icon={<BookOpenCheck size={16} />}
        subtitle="RAG 向量库入库明细（切片语义化拆分 · 租户隔离可见）"
        actions={
          <div className="flex items-center gap-2">
            <div className="relative min-w-0 flex-1 sm:flex-none">
              <Search size={13} className="absolute left-2.5 top-1/2 -translate-y-1/2 text-slate-300" />
              <input
                value={query}
                onChange={(e) => setQuery(e.target.value)}
                placeholder="搜索标题 / 租户 / 来源"
                aria-label="搜索知识文献"
                className="control h-9 w-full pl-8 pr-2 text-xs text-slate-700 placeholder:text-slate-400 sm:w-56"
              />
            </div>
            <button
              type="button"
              onClick={openEmpty}
              className="inline-flex h-9 shrink-0 items-center gap-1.5 rounded-xl border border-brand-200 bg-brand-50 px-3 text-xs font-semibold text-brand-700 transition hover:bg-brand-700 hover:text-white"
            >
              <Bot size={14} />
              农技检索验证
            </button>
            <button
              type="button"
              onClick={() => void refreshDocs()}
              disabled={listState === 'loading'}
              className="inline-flex h-9 shrink-0 items-center justify-center gap-1 rounded-xl border border-slate-200 bg-white px-2.5 text-slate-500 shadow-sm transition hover:border-brand-300 hover:text-brand-700 disabled:opacity-60"
              aria-label="刷新知识库列表"
              title="刷新列表"
            >
              <RefreshCw size={14} className={listState === 'loading' ? 'animate-spin' : ''} />
            </button>
            <button
              type="button"
              onClick={() => fileRef.current?.click()}
              disabled={uploading || reviewBusy || !canUpload}
              className="inline-flex h-9 shrink-0 items-center gap-1.5 rounded-xl bg-brand-700 px-3 text-xs font-semibold text-white shadow-sm transition hover:bg-brand-800 disabled:opacity-60"
            >
              {uploading ? <Loader2 size={14} className="animate-spin" /> : <UploadCloud size={14} />}
              {uploading ? '切片入库中' : '上传知识文档'}
            </button>
            <input
              ref={fileRef}
              type="file"
              accept=".txt,.md,.markdown,.pdf"
              className="hidden"
              onChange={handleFileChange}
            />
          </div>
        }
        bodyClassName="p-0"
      >
        <div className="scrollbar-thin hidden overflow-x-auto md:block">
          <table className="w-full min-w-[860px] text-left text-sm">
            <thead>
              <tr className="border-b border-slate-100 text-[11px] uppercase tracking-wide text-slate-400">
                <th className="px-5 py-3 font-medium">文献标题</th>
                <th className="px-4 py-3 font-medium">所属租户</th>
                <th className="px-4 py-3 text-center font-medium">切片数</th>
                <th className="px-4 py-3 text-center font-medium">状态</th>
                <th className="px-4 py-3 font-medium">入库时间</th>
                <th className="px-5 py-3 text-right font-medium">操作</th>
              </tr>
            </thead>
            <tbody>
              {docs.map((d) => {
                const st = reviewState(d);
                return (
                  <tr
                    key={d.id}
                    className="group border-b border-slate-50 transition-colors last:border-0 hover:bg-brand-50/30"
                  >
                    <td className="px-5 py-3.5">
                      <div className="flex items-center gap-2.5">
                        <span className="grid h-8 w-8 shrink-0 place-items-center rounded-lg bg-slate-100 text-slate-500 group-hover:bg-brand-100 group-hover:text-brand-700">
                          <FileText size={15} />
                        </span>
                        <div className="min-w-0">
                          <p className="max-w-[320px] truncate text-[13px] font-medium text-slate-700">
                            {d.title}
                          </p>
                          <p className="num max-w-[280px] truncate text-[10px] text-slate-300">
                            {d.source}
                          </p>
                        </div>
                      </div>
                    </td>
                    <td className="px-4 py-3.5">
                      <span className="text-xs text-slate-500">{d.tenantName}</span>
                    </td>
                    <td className="px-4 py-3.5 text-center">
                      <span className="num text-[13px] font-semibold text-slate-700">{d.chunks}</span>
                    </td>
                    <td className="px-4 py-3.5 text-center">
                      <Badge tone={st.tone} dot>
                      {st.label} · v{d.version}
                      </Badge>
                    </td>
                    <td className="px-4 py-3.5">
                      <span className="num text-xs text-slate-400">{d.createdAt}</span>
                    </td>
                    <td className="px-5 py-3.5 text-right">
                    {actionFor(d)}
                    </td>
                  </tr>
                );
              })}
              {docs.length === 0 && (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-xs text-slate-400">
                    未找到匹配的文献，试试其他关键词
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
        <div className="divide-y divide-slate-100 md:hidden">
          {docs.map((d) => {
            const st = reviewState(d);
            return (
              <article key={d.id} className="p-4">
                <div className="flex items-start gap-3">
                  <span className="grid h-10 w-10 shrink-0 place-items-center rounded-xl bg-slate-100 text-slate-600"><FileText size={17} /></span>
                  <div className="min-w-0 flex-1">
                    <div className="flex items-start justify-between gap-2">
                      <h4 className="text-sm font-semibold leading-5 text-slate-800">{d.title}</h4>
                      <Badge tone={st.tone} dot>{st.label} · v{d.version}</Badge>
                    </div>
                    <p className="mt-1 text-xs leading-5 text-slate-500">{d.tenantName}</p>
                    <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-slate-400">
                      <span>{d.chunks} 个切片</span><span>{d.createdAt}</span>
                    </div>
                    {actionFor(d)}
                  </div>
                </div>
              </article>
            );
          })}
          {docs.length === 0 && <EmptyBlock>未找到匹配文献，请调整关键词。</EmptyBlock>}
        </div>
      </Card>

      <QaDrawer
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        initialQuestion={initialQuestion}
      />
    </div>
  );
}
