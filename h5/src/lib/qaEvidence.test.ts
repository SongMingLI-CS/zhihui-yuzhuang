import { describe, expect, it } from 'vitest';
import { presentQa, qaFailure } from './qaEvidence';

const first = {
  tenantId: 'global', docTitle: '资料甲', version: 1, contentSha256: 'a'.repeat(64),
  chunkText: '不可提前。核对标签。', pageNumber: 2, similarityScore: .75,
};
const second = { ...first, docTitle: '资料乙', chunkText: '另见附表。', contentSha256: 'b'.repeat(64) };
const result = { mode: 'generated', answer: '另见附表[依据2]。不可提前[依据1]。', citations: [first, second] };

describe('问答展示的最终校验', () => {
  it('保留逐句出处及非顺序索引，拒绝删掉否定词的部分原句', () => {
    const reply = presentQa(result);
    expect(reply.mode).toBe('generated');
    expect(reply.claims).toEqual([{ text: '另见附表', source: 2 }, { text: '不可提前', source: 1 }]);
    expect(presentQa({ ...result, answer: '核对标签。[依据1]' }).mode).toBe('generated');
    expect(presentQa({ ...result, answer: '可提前[依据1]' }).mode).toBe('invalid');
  });

  it('缺编号、重复、错号、越界和无正文都不能展示', () => {
    for (const answer of ['不可提前', '不可提前[依据1]。另见附表', '不可提前[依据1]。核对标签[依据1]',
      '不可提前[依据2]', '另见附表[依据3]', '不可提前[依据01]', '。', null, 'x'.repeat(2401)]) {
      expect(presentQa({ ...result, answer }).mode).toBe('invalid');
    }
  });

  it('拒答和摘录使用固定说明，未知状态不透传', () => {
    for (const mode of ['refused', 'evidence_only', undefined]) {
      const view = presentQa({ ...result, mode, answer: '禁止透传', disclaimer: '禁止透传',
        citations: mode === 'refused' ? [] : [first] });
      expect(view.mode).toBe(mode ?? 'invalid');
      expect(JSON.stringify(view).includes('禁止透传')).toBe(false);
    }
    expect(presentQa({ ...result, mode: 'refused' }).mode).toBe('invalid');
    expect(presentQa({ ...result, mode: 'evidence_only', citations: [] }).mode).toBe('invalid');
    for (const payload of [null, {}, { ...result, citations: [null] }]) {
      expect(presentQa(payload).mode).toBe('invalid');
    }
  });

  it('只有公共资料和已确认的当前域可见，同一来源不能指向不同版本或摘要', () => {
    const scoped = { ...result, citations: [{ ...first, tenantId: 'team' }, second] };
    expect(presentQa(scoped).mode).toBe('invalid');
    expect(presentQa(scoped, 'other').mode).toBe('invalid');
    expect(presentQa(scoped, 'team').mode).toBe('generated');
    for (const change of [{ version: 2 }, { contentSha256: 'c'.repeat(64) }]) {
      expect(presentQa({ ...result, citations: [first, second, { ...first, ...change }] }).mode).toBe('invalid');
    }
  });

  it('缺元数据和失效期不进入界面，日期按东八区计算', () => {
    const check = (changes: object) => presentQa({ ...result, citations: [{ ...first, ...changes }, second] },
      undefined, Date.parse('2026-12-31T16:10:00Z')).mode;
    for (const changes of [{ contentSha256: 'x' }, { version: 0 }, { version: 1.4 }, { pageNumber: -1 },
      { similarityScore: NaN }, { similarityScore: 2 }, { chunkText: ' ' }, { docTitle: '' },
      { validFrom: '2026-01-01' }, { validFrom: '2026-01-01', validUntil: '2026-12-31' },
      { validFrom: '2026-02-31', validUntil: '2027-02-01' }]) expect(check(changes)).toBe('invalid');
    expect(check({ validFrom: '2027-01-01', validUntil: '2027-01-01' })).toBe('generated');
  });

  it('失败消息只接收头体一致的真实请求编号', () => {
    const error = (head: string, body: string) => ({ response: { headers: { 'x-request-id': head },
      data: { requestId: body, message: '禁止透传' }, status: 503 } });
    expect(qaFailure(error('req-real_1', 'req-real_1')).requestId).toBe('req-real_1');
    for (const value of [error('a', 'b'), error('bad id', 'bad id'), new Error('禁止透传'), null]) {
      const view = qaFailure(value);
      expect(view.requestId).toBeUndefined();
      expect(JSON.stringify(view).includes('禁止透传')).toBe(false);
      expect(view.mode).toBe('error');
    }
  });
});
