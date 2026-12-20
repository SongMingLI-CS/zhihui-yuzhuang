'use client';

import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { Bot, Send, ShieldCheck, Sparkles, X } from 'lucide-react';
import { askAgri } from '@/lib/http';
import { getCurrentUser } from '@/lib/auth';
import { presentQa, qaFailure, type QaView } from '@/lib/qaEvidence';
import { AGRI_QUICK_QUESTIONS } from '@/lib/demo';
import type { AgriCategory } from '@/lib/types';
import { Badge } from '@/components/ui/Badge';
import { QaReply } from './QaReply';

interface QaDrawerProps {
  open: boolean;
  onClose: () => void;
  /** 打开时预填的问题（如点击某篇文档的「检索验证」） */
  initialQuestion?: string | null;
}

type QaMessage =
  | { id: number; role: 'user'; content: string; category: AgriCategory }
  | { id: number; role: 'assistant'; reply: QaView };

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

export function QaDrawer({ open, onClose, initialQuestion }: QaDrawerProps) {
  const [input, setInput] = useState('');
  const [pending, setPending] = useState(false);
  const [msgs, setMsgs] = useState<QaMessage[]>([]);
  const generation = useRef(0);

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
      pendingRef.current = false;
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
        generation.current += 1;
        window.clearTimeout(timer);
        document.body.style.overflow = previousOverflow;
        document.removeEventListener('keydown', onKeyDown);
        returnFocusRef.current?.focus();
      };
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  // 新消息自动滚到底部
  useEffect(() => {
    const el = bodyRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [msgs, pending, open]);

  const ask = async (raw?: string) => {
    const text = (raw ?? input).trim();
    if (!text || pendingRef.current) return;
    const current = generation.current;
    const category = inferCategory(text);
    const userId = nextMsgId();
    setInput('');
    setMsgs((prev) => [...prev, { id: userId, role: 'user', content: text, category }]);
    pendingRef.current = true;
    setPending(true);

    let reply: QaView;
    try {
      const data = await askAgri({ question: text, category, sessionId: sessionRef.current });
      reply = presentQa(data, getCurrentUser()?.tenantId);
    } catch (error) {
      reply = qaFailure(error);
    }
    // A late response cannot append to or unlock a newly opened drawer.
    if (current !== generation.current) return;
    const id = nextMsgId();
    setMsgs((prev) => [...prev, { id, role: 'assistant', reply }]);
    pendingRef.current = false;
    setPending(false);
  };

  const onKeyDown = (e: ReactKeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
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
              每次独立检索已审核资料，按句核对原文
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
          只显示当前账号有权查看的资料。未确认账号时仅显示公共资料。
        </div>

        {/* 消息区 */}
        <div ref={bodyRef} aria-busy={pending} className="scrollbar-thin min-h-0 flex-1 space-y-4 overflow-y-auto px-5 py-4">
          {msgs.length === 0 && (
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
                <div className="min-w-0 max-w-[85%] [overflow-wrap:anywhere]">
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
                <div className="min-w-0 flex-1">
                  <QaReply reply={m.reply} />
                </div>
              </div>
            ),
          )}

          {pending && (
            <div className="flex items-start gap-2">
              <span className="mt-0.5 grid h-7 w-7 shrink-0 place-items-center rounded-lg bg-violet-50 text-violet-600">
                <Sparkles size={14} />
              </span>
              <p role="status" className="py-1 text-sm text-slate-600">正在查阅资料，请稍候…</p>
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
              maxLength={500}
              aria-label="农技问题"
              placeholder="输入农技问题，如：冬小麦纹枯病如何防治？"
              className="scrollbar-thin min-h-[52px] min-w-0 flex-1 resize-none rounded-xl border border-slate-200 px-3.5 py-2.5 text-sm text-slate-700 outline-none transition placeholder:text-slate-600 focus:border-brand-400 focus:ring-2 focus:ring-brand-100"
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
