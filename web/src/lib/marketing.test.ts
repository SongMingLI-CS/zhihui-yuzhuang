import { describe, expect, it } from 'vitest';
import { draftActions, generationFor, sourceLabel } from './marketing';
import type { MarketingGenerateRequest, MarketingTaskDetail } from './types';

const input: MarketingGenerateRequest = {
  product_name: '示例', selling_points: ['测试'], channel_preferences: ['MOMENTS'],
};
const detail: MarketingTaskDetail = {
  task: {
    id: 1, tenantId: 'shop', productName: '示例', compliancePassed: true, complianceScore: 100,
    reviewStatus: 'PENDING_HUMAN_REVIEW', createdBy: 'maker', createdAt: '', reviewedBy: '',
    reviewedAt: '', reviewComment: '', publishedAt: '', publishedBy: '', publicationNote: '',
  },
  request: input,
  draft: {
    taskId: 1, mode: 'model', templateStages: [], replayed: false, thought_chain: [],
    review_status: 'PENDING_HUMAN_REVIEW',
    copies: [{ channel: 'MOMENTS', title: '标题', content: '草稿', call_to_action: '请核实' }],
    compliance: { score: 100, passed: true, risk_terms_detected: [], revision_suggestions: [] },
  },
  contentSha256: 'a'.repeat(64), approvalMatches: false,
};

describe('marketing decisions', () => {
  it('retries the same generation without silently charging for a changed request', () => {
    const first = generationFor(null, input);
    expect(first.key.length >= 16).toBe(true);
    expect(generationFor(first, { ...input }).key).toBe(first.key);
    expect(() => generationFor(first, { ...input, selling_points: ['修改'] })).toThrow();
    expect(generationFor(null, input).key === first.key).toBe(false);
  });
  it('requires explicit confirmation and a reviewer for the selected version', () => {
    expect(draftActions(detail, 'VILLAGE', false, '')).toEqual([]);
    expect(draftActions(detail, 'COOPERATIVE', true, '')).toEqual([]);
    expect(draftActions(detail, 'VILLAGE', true, '')).toEqual(['approve', 'reject']);
    expect(draftActions({ ...detail, contentSha256: 'old' }, 'VILLAGE', true, '')).toEqual([]);
    expect(draftActions({ ...detail, draft: { ...detail.draft, mode: 'legacy' } }, 'VILLAGE', true, '')).toEqual([]);
    expect(draftActions({ ...detail, draft: { ...detail.draft, taskId: null } }, 'VILLAGE', true, '')).toEqual([]);
  });
  it('refuses approval for failed rules or missing channels', () => {
    const failed = { ...detail, task: { ...detail.task, compliancePassed: false } };
    expect(draftActions(failed, 'PLATFORM_ADMIN', true, '')).toEqual(['reject']);
    expect(draftActions({ ...detail, draft: { ...detail.draft, copies: [] } }, 'VILLAGE', true, '')).toEqual(['reject']);
  });
  it('permits recording once with matching approval and a publication note', () => {
    const approved = { ...detail, task: { ...detail.task, reviewStatus: 'APPROVED' } };
    expect(draftActions(approved, 'VILLAGE', true, 'checked')).toEqual([]);
    const current = { ...approved, approvalMatches: true };
    expect(draftActions(current, 'VILLAGE', true, ' ')).toEqual([]);
    expect(draftActions(current, 'VILLAGE', true, 'checked')).toEqual(['publish']);
    const recorded = { ...current, task: { ...current.task, publishedAt: 'now' } };
    expect(draftActions(recorded, 'VILLAGE', true, 'checked')).toEqual([]);
    expect(sourceLabel({ ...detail.draft, mode: 'mixed', templateStages: ['trend', 'MOMENTS'] })).toContain('朋友圈');
  });
});
