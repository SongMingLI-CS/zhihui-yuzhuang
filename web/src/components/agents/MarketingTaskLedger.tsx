'use client';

import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ClipboardList, Loader2 } from 'lucide-react';
import { listMarketingTasks, marketingTaskAction, marketingTaskDetail, toApiError } from '@/lib/http';
import { getCurrentUser } from '@/lib/auth';
import { CHANNEL_LABELS } from '@/lib/tenant';
import { draftActions, sourceLabel, type ReviewAction } from '@/lib/marketing';
import { Pagination } from '@/components/ui/Pagination';
import type { MarketingReviewStatus, MarketingTaskItem, MarketingTaskDetail } from '@/lib/types';
export const STATUS_META: Record<string, { label: string; cls: string }> = {
  PENDING_HUMAN_REVIEW: { label: '待人工复核', cls: 'bg-amber-50 text-amber-700' },
  APPROVED: { label: '已通过', cls: 'bg-emerald-50 text-emerald-700' },
  REJECTED: { label: '已驳回', cls: 'bg-red-50 text-red-600' },
};

const FILTERS: Array<{ key: '' | MarketingReviewStatus; label: string }> = [
  { key: '', label: '全部' },
  { key: 'PENDING_HUMAN_REVIEW', label: '待复核' },
  { key: 'APPROVED', label: '已通过' },
  { key: 'REJECTED', label: '已驳回' },
];

export function MarketingTaskLedger() {
  const [status, setStatus] = useState<'' | MarketingReviewStatus>('');
  const [error, setError] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [loadingDraft, setLoadingDraft] = useState(false);
  const [preview, setPreview] = useState<MarketingTaskDetail | null>(null);
  const [checked, setChecked] = useState(false);
  const [note, setNote] = useState('');
  const dialog = useRef<HTMLDialogElement>(null);
  const serial = useRef(0);
  const queryClient = useQueryClient();
  const user = getCurrentUser();
  const reviewer = user?.role === 'VILLAGE' || user?.role === 'PLATFORM_ADMIN';

  useEffect(() => () => { ++serial.current; }, []);
  useEffect(() => {
    if (preview && !dialog.current?.open) dialog.current?.showModal();
  }, [preview]);

  async function inspect(task: MarketingTaskItem) {
    const seq = ++serial.current;
    setLoadingDraft(true);
    setError(null);
    setChecked(false);
    setNote('');
    try {
      const data = await marketingTaskDetail(task.id);
      if (seq !== serial.current) return;
      if (data.task.id !== task.id || data.task.tenantId !== task.tenantId || task.tenantId !== user?.tenantId) {
        throw new Error('任务信息已变化，请重新加载台账');
      }
      setPreview(data);
    } catch (err) {
      if (seq === serial.current) setError(toApiError(err).message);
    } finally {
      if (seq === serial.current) setLoadingDraft(false);
    }
  }

  function close() {
    ++serial.current;
    dialog.current?.close();
    setPreview(null);
    setChecked(false);
    setNote('');
  }

  const query = useQuery({
    queryKey: ['marketing-tasks', user?.tenantId, user?.userId, status, page, pageSize],
    queryFn: () => listMarketingTasks({ status: status || undefined, page, pageSize }),
  });

  const act = useMutation({
    mutationFn: async ({ detail, action, comment }: {
      detail: MarketingTaskDetail; action: ReviewAction; comment: string;
    }) => {
      if (getCurrentUser()?.tenantId !== detail.task.tenantId ||
          !draftActions(detail, getCurrentUser()?.role, checked, comment).includes(action)) {
        throw new Error('请重新核对任务和当前权限');
      }
      const saved = await marketingTaskAction(detail.task.id, action, detail.contentSha256, comment);
      const expected = action === 'reject' ? 'REJECTED' : 'APPROVED';
      if (saved.id !== detail.task.id || saved.tenantId !== detail.task.tenantId ||
          saved.reviewStatus !== expected || (action === 'publish' && !saved.publishedAt)) {
        throw new Error('没有收到一致的审批回执，请刷新台账');
      }
      return saved;
    },
    retry: false,
    onSuccess: () => {
      setError(null);
      close();
      setPage(1);
      void queryClient.invalidateQueries({ queryKey: ['marketing-tasks'] });
    },
    onError: (err) => {
      close();
      setError(toApiError(err).message + '。请刷新台账并重新核对原稿。');
      void queryClient.invalidateQueries({ queryKey: ['marketing-tasks'] });
    },
  });

  const actions = preview ? draftActions(preview, user?.role, checked, note) : [];
  const data = query.data;

  return (
    <section className="rounded-2xl border border-slate-200 bg-white">
      <header className="flex flex-wrap items-center gap-2 border-b border-slate-100 px-4 py-3">
        <ClipboardList size={16} className="text-brand-600" />
        <h3 className="text-sm font-semibold text-slate-800">营销任务台账与审批</h3>
        <span className="text-[11px] text-slate-400">
          查看完整初稿后审批。登记发布只记录渠道与操作说明，系统不会对外发文。
        </span>
        <div className="ml-auto flex items-center gap-1.5">
          <button type="button" className="text-xs text-brand-700 underline"
            disabled={query.isFetching || loadingDraft} onClick={() => void query.refetch()}>刷新</button>
          {FILTERS.map((f) => (
            <button
              key={f.key || 'all'}
              type="button"
              disabled={loadingDraft}
              onClick={() => { setPage(1); setStatus(f.key); }}
              className={`h-7 rounded-lg px-2.5 text-[11px] font-medium transition ${
                status === f.key
                  ? 'bg-brand-700 text-white'
                  : 'border border-slate-200 bg-white text-slate-600 hover:border-brand-300'
              }`}
            >
              {f.label}
            </button>
          ))}
        </div>
      </header>

      {error && <p className="mx-4 mt-3 rounded-lg bg-red-50 px-3 py-2 text-xs text-red-600">{error}</p>}

      {query.isLoading ? (
        <div className="flex items-center justify-center gap-2 py-10 text-slate-400">
          <Loader2 size={16} className="animate-spin" />
          <span className="text-xs">加载任务台账…</span>
        </div>
      ) : query.isError ? (
        <div className="px-4 py-10 text-center text-xs text-red-500">
          {toApiError(query.error).message}
        </div>
      ) : !data || data.items.length === 0 ? (
        <div className="px-4 py-10 text-center text-xs text-slate-400">
          暂无符合条件的记录
          {page > 1 && <button className="ml-3 underline" type="button" onClick={() => setPage(1)}>返回第一页</button>}
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="w-full text-left text-xs">
            <thead className="bg-slate-50 text-[10px] uppercase tracking-wide text-slate-400">
              <tr>
                <th className="px-4 py-2">任务</th>
                <th className="px-4 py-2">商品</th>
                <th className="px-4 py-2">合规</th>
                <th className="px-4 py-2">状态</th>
                <th className="px-4 py-2">创建/审批</th>
                <th className="px-4 py-2 text-right">操作</th>
              </tr>
            </thead>
            <tbody>
              {data.items.map((t) => (
                <TaskRow
                  key={t.id}
                  task={t}
                  busy={act.isPending || loadingDraft}
                  onInspect={() => void inspect(t)}
                />
              ))}
            </tbody>
          </table>
          <Pagination page={page} pageSize={pageSize} total={data.total}
            onPageChange={setPage} onPageSizeChange={(size) => { setPageSize(size); setPage(1); }} />
        </div>
      )}
      {loadingDraft && <p className="p-4 text-sm text-slate-500" role="status">正在读取任务原稿…</p>}
      {preview && (
        <dialog ref={dialog} aria-labelledby="draft-title"
          className="m-auto max-h-[90dvh] w-[min(94vw,46rem)] overflow-y-auto rounded-2xl p-5 shadow-2xl backdrop:bg-slate-950/40"
          onCancel={(e) => { e.preventDefault(); if (!act.isPending) close(); }}>
          <header className="flex items-center justify-between gap-3">
            <h3 className="font-semibold text-slate-900" id="draft-title">
              #{preview.task.id} · {preview.request.product_name}
            </h3>
            <button type="button" onClick={close} disabled={act.isPending} className="text-sm underline">关闭</button>
          </header>
          <div className="mt-3 space-y-3 break-words text-sm leading-6 text-slate-700">
            <p>{sourceLabel(preview.draft)} · {STATUS_META[preview.task.reviewStatus]?.label ?? '状态待核对'}</p>
            <p>输入卖点　{preview.request.selling_points.join('、') || '未提供'}<br />
              目标客群　{preview.request.target_audience || '未提供'}</p>
            {preview.draft.copies.map((copy) => (
              <article key={copy.channel} className="space-y-1 rounded-xl border border-slate-200 p-3">
                <h4 className="font-medium text-brand-800">{CHANNEL_LABELS[copy.channel]} · {copy.title}</h4>
                <p className="whitespace-pre-wrap">{copy.content}</p>
                <p className="whitespace-pre-wrap text-slate-600">{copy.call_to_action}</p>
              </article>
            ))}
            <div className="rounded-xl bg-slate-50 p-3">
              <p>词表评分 {preview.draft.compliance.score}/100 · {preview.draft.compliance.passed ? '未命中风险词' : '需整改'}</p>
              <p>命中词　{preview.draft.compliance.risk_terms_detected.join('、') || '无'}</p>
              {preview.draft.compliance.revision_suggestions.map((line) => <p key={line}>{line}</p>)}
            </div>
            <p className="break-all font-mono text-xs text-slate-500">SHA-256 {preview.contentSha256}</p>
            {preview.task.reviewedBy && <p>审批记录　{preview.task.reviewedBy} · {preview.task.reviewedAt} · {preview.task.reviewComment}</p>}
            {preview.task.publishedAt && <p>登记记录　{preview.task.publishedBy || '未记录操作人'} · {preview.task.publishedAt} · {preview.task.publicationNote}</p>}
            {preview.draft.mode === 'legacy' ? (
              <p>历史稿缺少来源，仅供查阅。</p>
            ) : preview.task.reviewStatus === 'APPROVED' && !preview.approvalMatches ? (
              <p role="alert">审批记录与当前内容不匹配，不能登记发布。</p>
            ) : reviewer && !preview.task.publishedAt && ['APPROVED', 'PENDING_HUMAN_REVIEW'].includes(preview.task.reviewStatus) ? (
              <fieldset disabled={act.isPending} className="space-y-3 border-t border-slate-200 pt-3">
                <label className="block">
                  {preview.task.reviewStatus === 'APPROVED' ? '请填写已实际发布的渠道、时间和凭据说明（必填）' : '审批意见（选填）'}
                  <textarea value={note} onChange={(e) => setNote(e.target.value)} maxLength={500}
                    className="control mt-1 w-full px-3 py-2" />
                </label>
                <label className="flex items-start gap-2">
                  <input type="checkbox" className="mt-1.5" checked={checked} onChange={(e) => setChecked(e.target.checked)} />
                  已核对本版输入、每个渠道的完整文案和检查结果
                </label>
                <div className="flex flex-wrap gap-2">
                  {(preview.task.reviewStatus === 'APPROVED' ? ['publish'] as const : ['approve', 'reject'] as const)
                    .map((action) => (
                      <button type="button" key={action} disabled={!actions.includes(action) || act.isPending}
                        className="rounded-lg border border-brand-700 px-3 py-2 text-brand-800 disabled:opacity-40"
                        onClick={() => act.mutate({ detail: preview, action, comment: note.trim() })}>
                        {{ approve: '批准本版', reject: '驳回本版', publish: '登记已完成的发布' }[action]}
                      </button>
                    ))}
                </div>
              </fieldset>
            ) : !reviewer ? <p>当前权限仅可查阅，审批和发布登记由村委或平台管理员执行。</p> : null}
          </div>
        </dialog>
      )}
    </section>
  );
}

function TaskRow({
  task,
  busy,
  onInspect,
}: {
  task: MarketingTaskItem;
  busy: boolean;
  onInspect: () => void;
}) {
  const meta = STATUS_META[task.reviewStatus] ?? {
    label: task.reviewStatus,
    cls: 'bg-slate-100 text-slate-600',
  };
  return (
    <tr className="border-t border-slate-100">
      <td className="px-4 py-2 font-mono text-slate-500">#{task.id}</td>
      <td className="px-4 py-2 text-slate-800">{task.productName}</td>
      <td className="px-4 py-2 tabular-nums text-slate-600">
        {task.complianceScore}
        {task.compliancePassed ? ' · 未命中' : ' · 需整改'}
      </td>
      <td className="px-4 py-2">
        <span className={`rounded-md px-2 py-0.5 text-[10px] font-medium ${meta.cls}`}>{meta.label}</span>
        {task.publishedAt ? <span className="ml-1 text-[10px] text-emerald-600">已登记</span> : null}
      </td>
      <td className="px-4 py-2 text-[10px] text-slate-400">
        <div>
          {task.createdBy || '-'} · {task.createdAt ? task.createdAt.slice(0, 19) : '-'}
        </div>
        {task.reviewedBy ? (
          <div>
            审批：{task.reviewedBy} · {task.reviewedAt ? task.reviewedAt.slice(0, 19) : ''}
          </div>
        ) : null}
      </td>
      <td className="px-4 py-2 text-right">
        <button type="button" onClick={onInspect} disabled={busy}
          className="rounded-lg border border-slate-200 px-3 py-1.5 text-brand-800 disabled:opacity-40">
          核对原稿
        </button>
      </td>
    </tr>
  );
}
