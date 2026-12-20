'use client';

import { type ReactNode } from 'react';
import {
  Check,
  ChevronRight,
  Lightbulb,
  PenLine,
  ShieldCheck,
  UserCheck,
  Bot,
} from 'lucide-react';
import { cn } from '@/lib/cn';
import type { AgentThoughtNode } from '@/lib/types';

/** 依据 agent_name 对齐链路节点元信息（与 ai-service marketing_agents.py 对齐） */
const NODE_META: Record<string, { role: string; icon: ReactNode; cls: string }> = {
  TrendAgent: {
    role: '创意方向',
    icon: <Lightbulb size={18} />,
    cls: 'bg-amber-50 text-amber-600',
  },
  CopywriterAgent: {
    role: '文案生成',
    icon: <PenLine size={18} />,
    cls: 'bg-sky-50 text-sky-600',
  },
  ComplianceAgent: {
    role: '风险词检查',
    icon: <ShieldCheck size={18} />,
    cls: 'bg-emerald-50 text-emerald-600',
  },
};

interface AgentChainProps {
  nodes: AgentThoughtNode[];
}

function NodeCard({
  name,
  role,
  summary,
  icon,
  iconCls,
  index,
  last,
}: {
  name: string;
  role: string;
  summary: string;
  icon: ReactNode;
  iconCls: string;
  index: number;
  last: boolean;
}) {
  const sub = summary || '未提供步骤摘要';

  return (
    <div className="flex w-full min-w-0 items-center">
      <div
        className={cn(
          'flex-1 rounded-2xl border p-3.5 transition-all duration-300',
          'border-brand-200 bg-brand-50/50',
        )}
      >
        <div className="flex items-center gap-2.5">
          <span
            className={cn(
              'relative grid h-9 w-9 shrink-0 place-items-center rounded-xl',
              iconCls,
            )}
          >
            {icon}
            <span className="absolute -right-1 -top-1 grid h-4 w-4 place-items-center rounded-full bg-brand-600 text-white">
              <Check size={10} strokeWidth={3} />
            </span>
          </span>
          <div className="min-w-0">
            <p className="flex items-center gap-1.5 text-[13px] font-semibold text-slate-800">
              <span className="num text-[10px] text-slate-400">#{index + 1}</span>
              {name}
            </p>
            <p className="text-[11px] text-slate-400">{role}</p>
          </div>
        </div>
        <p
          className={cn(
            'mt-2.5 border-t pt-2 text-[11px] leading-5',
            'text-slate-500',
          )}
        >
          {sub}
        </p>
      </div>

      {/* 连接箭头 */}
      {!last && (
        <span className="shrink-0 px-1.5 text-slate-300">
          <ChevronRight size={16} />
        </span>
      )}
    </div>
  );
}

/** Only render completed steps returned by the server. */
export function AgentChain({ nodes }: AgentChainProps) {

  return (
    <div className="flex flex-col gap-2">
      {/* 链路条 */}
      <div className="flex items-start gap-1 overflow-x-auto pb-1 scrollbar-thin">
        {nodes.map((n, i) => {
          const meta = NODE_META[n.agent_name] ?? {
            role: n.agent_name,
            icon: <Bot size={18} />,
            cls: 'bg-slate-100 text-slate-500',
          };
          return (
            <NodeCard
              key={n.agent_name}
              name={n.agent_name}
              role={meta.role}
              summary={n.output_summary}
              icon={meta.icon}
              iconCls={meta.cls}
              index={i}
              last={i === nodes.length - 1}
            />
          );
        })}
      </div>
      <span className="flex items-center gap-1 text-xs text-slate-500">
        <UserCheck size={12} /> 人工审批另在台账记录
      </span>
    </div>
  );
}
