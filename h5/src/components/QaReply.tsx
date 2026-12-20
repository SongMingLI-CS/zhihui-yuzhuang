import { useId, useRef } from 'react';
import type { QaView } from '../lib/qaEvidence';

/** Each reference opens only its own reply's excerpt, including in a multi-question drawer. */
export function QaReply({ reply }: { reply: QaView }) {
  const group = useId();
  const details = useRef<(HTMLDetailsElement | null)[]>([]);
  const failed = reply.mode === 'error' || reply.mode === 'invalid';

  function showSource(number: number) {
    const target = details.current[number - 1];
    if (!target) return;
    target.open = true;
    target.querySelector('summary')?.focus({ preventScroll: true });
    target.scrollIntoView({ block: 'nearest' });
  }

  return (
    <section className="min-w-0 space-y-2 text-[13px] leading-relaxed text-slate-700 [overflow-wrap:anywhere]">
      <div role={failed ? 'alert' : 'status'} className={failed
        ? 'rounded-xl border border-red-100 bg-red-50 px-3 py-2 text-red-800'
        : 'space-y-1.5 rounded-xl border border-slate-200 bg-white px-3 py-2.5'}>
        <p className={reply.mode === 'generated' ? 'text-xs font-semibold text-emerald-800' : undefined}>
          {reply.text}{reply.mode === 'generated' ? ' · AI 摘句' : ''}
        </p>
        {reply.claims.map(({ text, source }) => (
          <p key={source}>
            {text}
            <button
              type="button"
              className="ml-1 inline-flex min-h-7 items-center rounded-md bg-emerald-50 px-1.5 text-xs font-medium text-emerald-800 underline underline-offset-2"
              aria-label={'查看依据 ' + source}
              aria-controls={group + '-' + source}
              onClick={() => showSource(source)}
            >
              依据 {source}
            </button>
          </p>
        ))}
        {reply.requestId && <p className="mt-1 select-all break-all text-xs">请求编号 {reply.requestId}</p>}
      </div>
      {reply.citations.length > 0 && (
        <>
          <p className="text-xs leading-5 text-slate-600">
            请结合适用范围和日期核对。检索分仅用于排序。资料仅供参考，用药及生产决策请咨询当地农技人员，遵循产品标签的安全间隔和用量要求。
          </p>
          <ol className="space-y-2">
            {reply.citations.map((item, index) => (
              <li key={index} className="rounded-xl border border-slate-200 bg-slate-50 p-3 text-xs leading-5">
                <p className="font-semibold text-slate-800">依据 {index + 1} · {item.docTitle}</p>
                <p className="text-slate-600">
                  {item.tenantId === 'global' ? '公共库' : '本租户'} · v{item.version}
                  {item.pageNumber != null ? ' · 第 ' + item.pageNumber + ' 页' : ''}
                  {' · 检索分 ' + item.similarityScore.toFixed(3)}
                </p>
                <details id={group + '-' + (index + 1)} ref={(element) => { details.current[index] = element; }}>
                  <summary className="cursor-pointer py-1 font-medium text-emerald-800">
                    展开依据 {index + 1} 的原文
                  </summary>
                  {item.validUntil && <p>有效期 {item.validFrom} 至 {item.validUntil}</p>}
                  <p className="whitespace-pre-wrap">{item.chunkText}</p>
                  <p className="mt-1 select-all break-all font-mono text-[11px] leading-4 text-slate-600">
                    SHA-256 {item.contentSha256}
                  </p>
                </details>
              </li>
            ))}
          </ol>
        </>
      )}
    </section>
  );
}
