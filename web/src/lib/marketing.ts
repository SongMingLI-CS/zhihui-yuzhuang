import type { MarketingGenerateRequest, MarketingGenerateResponse, MarketingTaskDetail } from './types';

export type Generation = { key: string; input: MarketingGenerateRequest };
export type ReviewAction = 'approve' | 'reject' | 'publish';

export function generationFor(previous: Generation | null, input: MarketingGenerateRequest): Generation {
  if (previous) {
    if (JSON.stringify(previous.input) !== JSON.stringify(input)) {
      throw new Error('上次请求的结果尚未确认。请先核对台账，再决定是否开始新请求。');
    }
    return previous;
  }
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return { key: Array.from(bytes, (n) => n.toString(16).padStart(2, '0')).join(''), input };
}

const labels: Record<string, string> = {
  trend: '创意方向', MOMENTS: '朋友圈', RED_BOOK: '小红书', LIVESTREAM: '直播口播',
};

export function sourceLabel(draft: MarketingGenerateResponse): string {
  if (draft.mode === 'model') return '模型生成';
  if (draft.mode === 'template') return '演示模板';
  if (draft.mode === 'mixed') return '模型与模板混合，使用模板的环节为 ' +
    draft.templateStages.map((stage) => labels[stage] ?? stage).join('、');
  return '历史稿件，来源未记录';
}

export function draftActions(
  detail: MarketingTaskDetail, role: string | undefined, checked: boolean, note: string,
): ReviewAction[] {
  const { task, draft, request, contentSha256 } = detail;
  if (!checked || (role !== 'VILLAGE' && role !== 'PLATFORM_ADMIN')
    || !['model', 'mixed', 'template'].includes(draft.mode) || !/^[a-f0-9]{64}$/.test(contentSha256)
    || task.publishedAt || !task.id || draft.taskId !== task.id) return [];
  const expected = request.channel_preferences.length ? request.channel_preferences : ['MOMENTS', 'RED_BOOK', 'LIVESTREAM'];
  const valid = task.compliancePassed && draft.compliance.passed && !draft.compliance.risk_terms_detected.length
    && task.complianceScore === draft.compliance.score && task.productName === request.product_name
    && draft.copies.length === expected.length && draft.copies.every((copy, i) =>
      copy.channel === expected[i] && copy.title.trim() && copy.content.trim() && copy.call_to_action.trim());
  if (task.reviewStatus === 'PENDING_HUMAN_REVIEW') return valid ? ['approve', 'reject'] : ['reject'];
  if (valid && task.reviewStatus === 'APPROVED' && detail.approvalMatches && note.trim()) return ['publish'];
  return [];
}
