'use client';

import { useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import {
  Bot,
  Check,
  Loader2,
  ShieldCheck,
  Sparkles,
  Wand2,
} from 'lucide-react';
import { Card } from '@/components/ui/Card';
import { Badge } from '@/components/ui/Badge';
import { PageHeader } from '@/components/ui/PageHeader';
import { useToast } from '@/components/ui/Toast';
import { AgentChain } from '@/components/agents/AgentChain';
import { CopyPreview } from '@/components/agents/CopyPreview';
import { CompliancePanel } from '@/components/agents/CompliancePanel';
import { MarketingTaskLedger } from '@/components/agents/MarketingTaskLedger';

import { PRODUCT_PRESETS } from '@/lib/demo';
import { generateMarketing, toApiError } from '@/lib/http';
import { CHANNEL_LABELS } from '@/lib/tenant';
import { generationFor, sourceLabel, type Generation } from '@/lib/marketing';
import type {
  MarketingGenerateRequest,
  MarketingChannel,
  MarketingGenerateResponse,
} from '@/lib/types';

const ALL_CHANNELS: MarketingChannel[] = ['MOMENTS', 'RED_BOOK', 'LIVESTREAM'];

const inputCls =
  'control w-full px-3 py-2 text-[13px] text-slate-700 placeholder:text-slate-400 disabled:bg-slate-50';

export default function AgentsPage() {
  const { notify } = useToast();
  const productRef = useRef<HTMLInputElement>(null);
  const pointsRef = useRef<HTMLTextAreaElement>(null);
  // 表单
  const [productName, setProductName] = useState('');
  const [pointsText, setPointsText] = useState('');
  const [audience, setAudience] = useState('');
  const [channels, setChannels] = useState<MarketingChannel[]>([...ALL_CHANNELS]);

  // 运行态
  const [running, setRunning] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<MarketingGenerateResponse | null>(null);
  const [snapshot, setSnapshot] = useState<MarketingGenerateRequest | null>(null);
  const [pending, setPending] = useState<Generation | null>(null);
  const sending = useRef(false);
  const cache = useQueryClient();

  const sellingPoints = pointsText
    .split('\n')
    .map((s) => s.trim())
    .filter(Boolean);
  const nameLen = productName.trim().length;
  const nameOk = nameLen >= 2 && nameLen <= 50;
  const pointsOk = sellingPoints.length > 0;

  const applyPreset = (p: (typeof PRODUCT_PRESETS)[number]) => {
    setProductName(p.name);
    setPointsText(p.points.join('\n'));
    setAudience(p.audience);
    setResult(null);
    setSnapshot(null);
    setError(null);
  };

  const toggleChannel = (c: MarketingChannel) => {
    setChannels((prev) => (prev.includes(c) ? prev.filter((x) => x !== c) : [...prev, c]));
  };

  const generate = async () => {
    if (sending.current) return;
    setError(null);
    if (!nameOk) {
      setError('产品名称需为 2–50 个字符');
      productRef.current?.focus();
      return;
    }
    if (!pointsOk) {
      setError('请至少填写 1 条卖点（每行一条）');
      pointsRef.current?.focus();
      return;
    }
    if (channels.length === 0) {
      setError('请至少选择一个发布渠道');
      return;
    }

    if (sellingPoints.length > 10 || sellingPoints.some((p) => p.length > 60) || audience.trim().length > 100) {
      setError('请填写至多 10 条卖点，每条 60 字以内。目标客群限 100 字。');
      return;
    }
    let attempt: Generation;
    try {
      attempt = generationFor(pending, {
        product_name: productName.trim(),
        selling_points: sellingPoints,
        target_audience: audience.trim() || null,
        channel_preferences: channels,
      });
    } catch (err) {
      setError(err instanceof Error ? err.message : '无法生成请求标识');
      return;
    }
    sending.current = true;
    setPending(attempt);
    setRunning(true);
    setSnapshot(attempt.input);
    setResult(null);
    try {
      const data = await generateMarketing(attempt.input, attempt.key);
      setResult(data);
      if (data.taskId) {
        setPending(null);
        void cache.invalidateQueries({ queryKey: ['marketing-tasks'] });
        notify('success', data.replayed ? '已找回原稿' : '已保存营销初稿', '请在台账中核对任务 #' + data.taskId);
      } else {
        notify('info', '初稿未确认保存', '请先核对台账。此预览不能用于审批。');
      }
    } catch (err) {
      setError(toApiError(err).message);
    } finally {
      sending.current = false;
      setRunning(false);
    }
  };
  const compliance = result?.compliance ?? null;
  const hasResult = result != null;

  return (
    <div className="page-stack">
      <PageHeader
        eyebrow="AI MARKETING STUDIO"
        title="营销 Agent 协同台"
        description="从产品卖点到分渠道文案、合规检查与人工放行，让生成过程清晰可控。"
        actions={<Badge tone="violet"><Bot size={12} />多智能体编排</Badge>}
      />
      {/* 阶段 F：持久化营销任务台账与真实审批（approve/reject/publish 由服务端状态机强制） */}
      <div className="mt-4">
        <MarketingTaskLedger />
      </div>


      <div className="grid grid-cols-1 gap-4 xl:grid-cols-12 xl:gap-5">
        {/* ============ 左：生成表单 ============ */}
        <div className="xl:col-span-4">
          <Card
            icon={<Wand2 size={16} />}
            title="生成需求"
            subtitle="填写特产信息，AI 将按渠道生成差异化初稿"
            className="xl:sticky xl:top-5"
          >
            <div className="space-y-4">
              {/* 快捷示例 */}
              <div>
                <p className="mb-1.5 text-xs font-medium text-slate-500">填表示例 · 商品事实须核实</p>
                <div className="flex flex-wrap gap-1.5">
                  {PRODUCT_PRESETS.map((p) => (
                    <button
                      key={p.name}
                      type="button"
                      onClick={() => applyPreset(p)}
                      disabled={running}
                      className="inline-flex items-center rounded-full border border-slate-200 bg-slate-50 px-2.5 py-1 text-[11px] text-slate-600 transition hover:border-brand-300 hover:bg-brand-50 hover:text-brand-700 disabled:cursor-not-allowed disabled:opacity-50"
                    >
                      {p.name}
                    </button>
                  ))}
                </div>
              </div>

              {/* 产品名称 */}
              <div>
                <label htmlFor="product-name" className="mb-1.5 flex items-center justify-between text-xs font-semibold text-slate-600">
                  <span>产品名称</span>
                  <span className={`num ${nameOk ? 'text-brand-500' : 'text-slate-300'}`}>
                    {nameLen}/50
                  </span>
                </label>
                <input
                  ref={productRef}
                  id="product-name"
                  value={productName}
                  onChange={(e) => setProductName(e.target.value)}
                  placeholder="例：于庄传统石磨小磨香油"
                  className={inputCls}
                  disabled={running}
                  maxLength={50}
                  aria-invalid={error?.startsWith('产品名称') || undefined}
                  aria-describedby={error?.startsWith('产品名称') ? 'agent-form-error' : undefined}
                />
              </div>

              {/* 核心卖点 */}
              <div>
                <label htmlFor="selling-points" className="mb-1.5 flex items-center justify-between text-xs font-semibold text-slate-600">
                  <span>核心卖点</span>
                  <span className="text-slate-300">每行一条</span>
                </label>
                <textarea
                  ref={pointsRef}
                  id="selling-points"
                  value={pointsText}
                  onChange={(e) => setPointsText(e.target.value)}
                  placeholder={'古法石磨初榨\n无任何添加剂\n芝麻原香浓郁'}
                  rows={4}
                  className={`${inputCls} resize-none leading-5`}
                  disabled={running}
                  aria-invalid={error?.startsWith('请至少填写') || undefined}
                  aria-describedby={error?.startsWith('请至少填写') ? 'agent-form-error' : undefined}
                />
              </div>

              {/* 目标人群 */}
              <div>
                <label htmlFor="target-audience" className="mb-1.5 block text-xs font-semibold text-slate-600">
                  目标人群（可选）
                </label>
                <input
                  id="target-audience"
                  value={audience}
                  onChange={(e) => setAudience(e.target.value)}
                  placeholder="例：注重食品健康的家庭主妇"
                  className={inputCls}
                  disabled={running}
                />
              </div>

              {/* 渠道选择 */}
              <div>
                <p className="mb-1.5 text-xs font-semibold text-slate-600">发布渠道</p>
                <div className="flex flex-wrap gap-1.5" role="group" aria-label="发布渠道">
                  {ALL_CHANNELS.map((c) => {
                    const on = channels.includes(c);
                    return (
                      <button
                        key={c}
                        type="button"
                        onClick={() => toggleChannel(c)}
                        disabled={running}
                        role="checkbox"
                        aria-checked={on}
                        className={`inline-flex items-center gap-1 rounded-lg border px-2.5 py-1.5 text-xs font-medium transition disabled:cursor-not-allowed disabled:opacity-50 ${
                          on
                            ? 'border-brand-300 bg-brand-50 text-brand-700'
                            : 'border-slate-200 bg-white text-slate-400 hover:border-brand-200'
                        }`}
                      >
                        <span
                          className={`grid h-3.5 w-3.5 place-items-center rounded border ${
                            on ? 'border-brand-600 bg-brand-600 text-white' : 'border-slate-300'
                          }`}
                        >
                          {on && <Check size={10} strokeWidth={3} />}
                        </span>
                        {CHANNEL_LABELS[c]}
                      </button>
                    );
                  })}
                </div>
              </div>

              {/* 生成按钮 */}
              <div className="pt-1">
                <button
                  type="button"
                  onClick={() => void generate()}
                  disabled={running}
                  className="inline-flex h-10 w-full items-center justify-center gap-2 rounded-xl bg-brand-700 px-4 text-sm font-semibold text-white shadow-sm transition hover:bg-brand-800 disabled:cursor-not-allowed disabled:opacity-70"
                >
                  {running ? (
                    <>
                      <Loader2 size={15} className="animate-spin" />
                      多 Agent 协同生成中…
                    </>
                  ) : (
                    <>
                      <Sparkles size={15} />
                      {pending ? '用原标识核对结果' : '开始生成 · 分渠道初稿'}
                    </>
                  )}
                </button>
                <p className="mt-2 text-center text-[10px] leading-4 text-slate-400">
                  {pending ? '本页保留原请求。请保持输入一致，离开页面后先查台账。' : '每次新生成都可能产生模型费用。请先核实商品信息。'}
                </p>
                {pending && !running && (
                  <button type="button" className="mt-2 w-full text-xs text-amber-800 underline"
                    onClick={() => {
                      if (window.confirm('请先核对台账。下一次生成可能重复计费，确认放弃本页的原请求标识？')) {
                        setPending(null);
                        setError(null);
                      }
                    }}>
                    已核对台账，放弃原标识
                  </button>
                )}
              </div>

              {error && (
                <div id="agent-form-error" role="alert" className="rounded-xl border border-red-200 bg-red-50 px-3 py-2.5 text-xs font-medium text-red-700">
                  {error}
                </div>
              )}
            </div>
          </Card>
        </div>

        {/* ============ 右：结果区 ============ */}
        <div className="flex min-w-0 flex-col gap-5 xl:col-span-8">
          {/* 空态引导 */}
          {!hasResult && !running && (
            <Card
              icon={<Bot size={16} />}
              title="营销内容工作台"
              subtitle="先在左侧填写生成需求，一键启动多 Agent 协同"
              bodyClassName="flex items-center justify-center p-8"
            >
              <div className="max-w-md py-6 text-center">
                <div className="mx-auto mb-4 grid h-14 w-14 place-items-center rounded-2xl bg-brand-50 text-brand-600">
                  <Wand2 size={26} />
                </div>
                <h4 className="text-[15px] font-semibold text-slate-700">从商品事实到待审初稿</h4>
                <p className="mt-2 text-xs leading-6 text-slate-400">
                  TrendAgent 捕捉乡土文化切入角度 → CopywriterAgent
                  按朋友圈/小红书/直播口播调性生成文案矩阵 → ComplianceAgent
                  检查本地风险词。请在台账中核对稿件、审批和登记外部发布。
                </p>
                <div className="mt-4 flex justify-center gap-2">
                  <Badge tone="green">热点捕捉</Badge>
                  <Badge tone="blue">文案生成</Badge>
                  <Badge tone="amber">合规质检</Badge>
                  <Badge tone="slate">人工审批</Badge>
                </div>
              </div>
            </Card>
          )}

          {running && (
            <p role="status" className="rounded-xl border border-slate-200 p-4 text-sm text-slate-600">
              正在等待生成结果。收到响应后将显示实际步骤和内容来源。
            </p>
          )}
          {result && snapshot && (
            <Card icon={<Sparkles size={16} />} title={snapshot.product_name + ' · 生成记录'}
              subtitle={sourceLabel(result) + (result.replayed ? ' · 原请求重放' : '')}>
              <p className="mb-3 text-sm text-slate-700" role="status">
                {result.taskId
                  ? '已保存任务 #' + result.taskId + '，当前审核状态请查看上方台账。'
                  : '仅供预览，保存结果未确认。请先核对台账，不能从本页批准或发布。'}
              </p>
              <AgentChain nodes={result.thought_chain} />
            </Card>
          )}
          {result && snapshot && compliance && (
            <>
              <Card
                icon={<ShieldCheck size={16} />}
                title="分渠道初稿"
                subtitle={'共 ' + result.copies.length + ' 套 · ' + sourceLabel(result)}
              >
                <CopyPreview copies={result.copies} riskTerms={compliance.risk_terms_detected} />
              </Card>

              <Card
                icon={<ShieldCheck size={16} />}
                title="风险词检查报告"
                subtitle={`ComplianceAgent 输出 · 评分 ${compliance.score}/100`}
              >
                <CompliancePanel
                  compliance={compliance}
                  sourceName={snapshot.product_name}
                  sourcePoints={snapshot.selling_points}
                />
              </Card>

              <p className="rounded-xl bg-amber-50 px-4 py-3 text-xs leading-5 text-amber-800">
                {compliance.passed
                  ? '未命中当前词表。商品事实和渠道要求仍需人工核实，系统不会向外发送文案。'
                  : '命中风险词，当前版本不能批准。请修改输入，重新生成后复核。'}
              </p>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
