'use client';

import { useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { Bot, FileSearch, Quote, Send, ShieldCheck, Sparkles, X } from 'lucide-react';
import { cn } from '@/lib/cn';
import { askAgriStreaming, toApiError } from '@/lib/http';
import { AGRI_QUICK_QUESTIONS } from '@/lib/demo';
import { newDemoRequestId } from '@/lib/format';
import { getTenant } from '@/lib/tenant';
import type { AgriCategory, AgriQAResponse, Citation } from '@/lib/types';
import { Badge } from '@/components/ui/Badge';

interface QaDrawerProps {
  open: boolean;
  onClose: () => void;
  /** 打开时预填的问题（如点击某篇文档的「检索验证」） */
  initialQuestion?: string | null;
}

type Role = 'user' | 'assistant';

interface QaMessage {
  id: number;
  role: Role;
  content: string;
  error?: boolean;
  category?: AgriCategory;
  citations?: Citation[];
  disclaimer?: string | null;
  mode?: AgriQAResponse['mode'];
  requestId?: string;
}

const CATEGORY_LABELS: Record<AgriCategory, string> = {
  DISEASE_PEST: '病虫害',
  FERTILIZER: '水肥',
  POLICY: '政策',
  GENERAL: '综合',
};

let msgSeq = 0;
function nextMsgId(): number {
  msgSeq += 1;
  return msgSeq;
}

/** 依据关键词粗判检索分类（用于 RAG 检索路由与展示） */
function inferCategory(q: string): AgriCategory {
  if (/病|虫|害|防治|纹枯|锈病|蚜虫|赤霉/.test(q)) return 'DISEASE_PEST';
  if (/肥|追肥|氮磷钾|返青|水肥|灌溉|浇水|叶面/.test(q)) return 'FERTILIZER';
  if (/政策|补贴|扶持|乡村振兴|保险|惠农/.test(q)) return 'POLICY';
  return 'GENERAL';
}

/** 检索阶段状态提示（防幻觉链路：切片召回 → Top-K 排序 → 生成） */
function RetrievalHint({ pending }: { pending: boolean }) {
  const steps = ['切片召回', 'Top-K 排序', 'LLM 生成'];
  return (
    <div className="space-y-1.5 rounded-xl border border-brand-100 bg-brand-50/60 px-4 py-3">
      {steps.map((s, i) => (
        <div key={s} className="flex items-center gap-2 text-xs text-brand-700">
          {pending && i === 0 ? (
            <span className="h-3 w-3 animate-spin rounded-full border-2 border-brand-200 border-t-brand-600" />
          ) : (
            <span
              className={cn(
                'h-1.5 w-1.5 rounded-full',
                pending ? 'bg-brand-200' : 'bg-brand-400',
              )}
            />
          )}
          <span className={cn(!pending && i === 0 && 'font-semibold')}>{s}</span>
          {pending && i === 0 && <span className="animate-blink text-[10px]">检索中…</span>}
        </div>
      ))}
    </div>
  );
}

export function QaDrawer({ open, onClose, initialQuestion }: QaDrawerProps) {
  const [input, setInput] = useState('');
  const [pending, setPending] = useState(false);
  const [msgs, setMsgs] = useState<QaMessage[]>([]);
  const [started, setStarted] = useState(false);

  const sessionRef = useRef<string>(`${Date.now().toString(36)}`);
  const bodyRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const pendingRef = useRef(false);
  const returnFocusRef = useRef<HTMLElement | null>(null);

  // 打开时：重置会话与消息，聚焦输入
  useEffect(() => {
    if (open) {
      returnFocusRef.current = document.activeElement as HTMLElement;
      sessionRef.current = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
      setMsgs([]);
      setPending(false);
      setStarted(false);
      if (initialQuestion) {
        setInput(initialQuestion);
      } else {
        setInput('');
      }
      const previousOverflow = document.body.style.overflow;
      document.body.style.overflow = 'hidden';
      const timer = window.setTimeout(() => inputRef.current?.focus(), 120);
      const onKeyDown = (event: KeyboardEvent) => {
        if (event.key === 'Escape' && !pendingRef.current) onClose();
      };
      document.addEventListener('keydown', onKeyDown);
      return () => {
        window.clearTimeout(timer);
        document.body.style.overflow = previousOverflow;
        document.removeEventListener('keydown', onKeyDown);
        returnFocusRef.current?.focus();
      };
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  useEffect(() => {
    pendingRef.current = pending;
  }, [pending]);

  // 新消息自动滚到底部
  useEffect(() => {
    const el = bodyRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [msgs, pending, open]);

  const tenant = useMemo(() => getTenant(), []);

  const ask = async (raw?: string) => {
    const text = (raw ?? input).trim();
    if (!text || pendingRef.current) return;
    setInput('');
    const category = inferCategory(text);
    const requestId = newDemoRequestId('qa');

    setMsgs((prev) => [
      ...prev,
      { id: nextMsgId(), role: 'user', content: text, category },
    ]);
    setStarted(true);
    setPending(true);
    const assistantId = nextMsgId();
    setMsgs((prev) => [...prev, { id: assistantId, role: 'assistant', content: '', citations: [], requestId }]);

    try {
      const data = await askAgriStreaming({
        question: text,
        category,
        sessionId: sessionRef.current,
      }, {
        onToken: (token) => setMsgs((prev) => prev.map((msg) => msg.id === assistantId ? { ...msg, content: msg.content + token } : msg)),
        onCitations: (citations) => setMsgs((prev) => prev.map((msg) => msg.id === assistantId ? { ...msg, citations } : msg)),
      });
      setMsgs((prev) => prev.map((msg) => msg.id === assistantId ? { ...msg, citations: data.citations ?? [], disclaimer: data.disclaimer, mode: data.mode } : msg));
    } catch (err) {
      const e = toApiError(err);
      setMsgs((prev) => prev.map((msg) => msg.id === assistantId ? { ...msg, content: `${e.message}（${e.code}）`, error: true } : msg));
    } finally {
      setPending(false);
    }
  };

  const onKeyDown = (e: ReactKeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      void ask();
    }
  };

  if (!open) return null;

  return (
    <div className="fixed inset-0 z-40" role="dialog" aria-modal="true" aria-labelledby="qa-drawer-title">
      {/* 遮罩 */}
      <div className="absolute inset-0 bg-slate-900/35 backdrop-blur-[1px] animate-fade-in" onClick={onClose} />

      {/* 抽屉主体 */}
      <aside className="absolute inset-y-0 right-0 flex w-full max-w-[600px] flex-col bg-white shadow-2xl animate-slide-in-right">
        {/* 头部 */}
        <header className="flex items-start gap-3 border-b border-slate-100 px-5 py-4">
          <span className="grid h-10 w-10 shrink-0 place-items-center rounded-xl bg-violet-50 text-violet-600">
            <Bot size={20} />
          </span>
          <div className="min-w-0 flex-1">
            <h3 id="qa-drawer-title" className="flex items-center gap-2 text-[15px] font-semibold text-slate-800">
              农技 RAG 检索验证
              <Badge tone="violet">沙盒</Badge>
            </h3>
            <p className="mt-0.5 text-xs text-slate-600">
              先检索已审核资料，再按可用依据生成或展示原文
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="grid h-8 w-8 place-items-center rounded-lg text-slate-600 transition hover:bg-slate-100 hover:text-slate-600"
            aria-label="关闭"
          >
            <X size={18} />
          </button>
        </header>

        {/* 提示条 */}
        <div className="flex items-center gap-2 border-b border-slate-100 bg-slate-50 px-5 py-2 text-xs leading-5 text-slate-700">
          <ShieldCheck size={15} className="shrink-0 text-brand-700" />
          在租户“{tenant.name}”可见范围及公共资料中检索。检索分仅用于排序，请结合原文核对。
        </div>

        {/* 消息区 */}
        <div ref={bodyRef} className="scrollbar-thin min-h-0 flex-1 space-y-4 overflow-y-auto px-5 py-4">
          {!started && (
            <div className="space-y-3">
              <p className="text-xs text-slate-600">试试快捷问题，或在下方输入农技问题。</p>
              <div className="flex flex-wrap gap-2">
                {AGRI_QUICK_QUESTIONS.map((q) => (
                  <button
                    key={q}
                    type="button"
                    onClick={() => void ask(q)}
                    className="rounded-full border border-brand-200 bg-brand-50/60 px-3 py-1.5 text-xs text-brand-700 transition hover:border-brand-300 hover:bg-brand-100"
                  >
                    {q}
                  </button>
                ))}
              </div>
            </div>
          )}

          {msgs.map((m) =>
            m.role === 'user' ? (
              <div key={m.id} className="flex justify-end gap-2">
                <div className="max-w-[85%]">
                  {m.category && (
                    <p className="mb-1 text-right text-[10px] text-slate-600">
                      分类：{CATEGORY_LABELS[m.category]}
                    </p>
                  )}
                  <div className="rounded-2xl rounded-br-md bg-brand-700 px-4 py-2.5 text-sm leading-6 text-white shadow-sm">
                    {m.content}
                  </div>
                </div>
              </div>
            ) : (
              <div key={m.id} className="flex items-start gap-2">
                <span className="mt-0.5 grid h-7 w-7 shrink-0 place-items-center rounded-lg bg-violet-50 text-violet-600">
                  <Sparkles size={14} />
                </span>
                <div className="min-w-0 max-w-[92%] flex-1 space-y-2">
                  {m.error ? (
                    <div className="rounded-2xl rounded-tl-md border border-red-100 bg-red-50 px-4 py-3 text-sm leading-6 text-red-600">
                      {m.content}
                    </div>
                  ) : (
                    <>
                      <div className="whitespace-pre-wrap rounded-2xl rounded-tl-md border border-slate-100 bg-white px-4 py-3 text-sm leading-6 text-slate-700 shadow-sm">
                        {m.content}
                      </div>

                        {m.mode && <p className="text-xs text-slate-600">
                          {m.mode === 'generated' ? 'AI 选取原句，请核对出处' : m.mode === 'evidence_only' ? '仅展示检索资料' : '缺少可用依据'}
                        </p>}
                        {m.citations && m.citations.length > 0 && (
                        <div>
                          <p className="mb-1.5 flex items-center gap-1.5 text-[11px] font-medium text-slate-600">
                            <FileSearch size={12} />
                            引用溯源 · Top-{m.citations.length}
                          </p>
                          <ul className="space-y-2">
                            {m.citations.map((c, i) => (
                              <li
                                key={`${c.docTitle}-${i}`}
                                className="rounded-xl border border-slate-200 bg-slate-50/60 p-3"
                              >
                                <div className="mb-1 flex flex-wrap items-center gap-2">
                                  <span className="text-xs font-semibold text-slate-700">
                                      [{i + 1}] {c.docTitle} · v{c.version} · {c.tenantId === 'global' ? '公共库' : '本租户'}
                                  </span>
                                  <Badge tone="slate">
                                    检索分 {Number.isFinite(c.similarityScore) ? c.similarityScore.toFixed(4) : '—'}
                                  </Badge>
                                  {c.pageNumber != null && (
                                    <span className="text-[10px] text-slate-600">P{c.pageNumber}</span>
                                  )}
                                </div>
                                <details className="text-xs leading-5 text-slate-600">
                                  <summary className="cursor-pointer"><Quote size={11} className="mr-1 inline" />展开依据 {i + 1} 的原文</summary>
                                  {c.validUntil && <p>有效期 {c.validFrom} 至 {c.validUntil}</p>}
                                  <p className="whitespace-pre-wrap break-words">{c.chunkText}</p>
                                  <p className="break-all text-slate-600">SHA-256 {c.contentSha256}</p>
                                </details>
                              </li>
                            ))}
                          </ul>
                        </div>
                      )}

                      {m.disclaimer && (
                        <p className="text-[11px] italic leading-5 text-slate-600">{m.disclaimer}</p>
                      )}
                      {m.requestId && (
                        <p className="num text-right text-[10px] text-slate-600">trace: {m.requestId}</p>
                      )}
                    </>
                  )}
                </div>
              </div>
            ),
          )}

          {pending && (
            <div className="flex items-start gap-2">
              <span className="mt-0.5 grid h-7 w-7 shrink-0 place-items-center rounded-lg bg-violet-50 text-violet-600">
                <Sparkles size={14} />
              </span>
              <div className="w-[240px]">
                <RetrievalHint pending />
              </div>
            </div>
          )}
        </div>

        {/* 输入区 */}
        <footer className="border-t border-slate-100 p-4">
          <div className="flex items-end gap-2">
            <textarea
              ref={inputRef}
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onKeyDown={onKeyDown}
              rows={2}
              aria-label="农技问题"
              placeholder="输入农技问题，如：冬小麦纹枯病如何防治？"
              className="scrollbar-thin min-h-[52px] flex-1 resize-none rounded-xl border border-slate-200 px-3.5 py-2.5 text-sm text-slate-700 outline-none transition placeholder:text-slate-600 focus:border-brand-400 focus:ring-2 focus:ring-brand-100"
            />
            <button
              type="button"
              onClick={() => void ask()}
              disabled={pending || !input.trim()}
              className="inline-flex h-[52px] items-center gap-1.5 rounded-xl bg-brand-700 px-4 text-sm font-medium text-white shadow-sm transition hover:bg-brand-800 disabled:cursor-not-allowed disabled:opacity-40"
            >
              {pending ? (
                <span className="h-4 w-4 animate-spin rounded-full border-2 border-white/30 border-t-white" />
              ) : (
                <Send size={15} />
              )}
              检索
            </button>
          </div>
          <p className="mt-1.5 text-right text-[10px] text-slate-600">Enter 发送 · Shift + Enter 换行</p>
        </footer>
      </aside>
    </div>
  );
}
