import { describe, expect, it } from 'vitest';
import { csrfForGateway } from './csrf';

describe('browser request boundary', () => {
  it('reads the double-submit value only for same-origin writes', () => {
    const proof = (url: string, method = 'POST', cookies = 'other=1; yz_csrf=sample%2D1') =>
      csrfForGateway(url, method, 'https://example.invalid', cookies);
    expect(proof('/api/v1/orders/checkout')).toBe('sample-1');
    expect(proof('/ai/v1/qa/ask')).toBe('sample-1');
    expect(proof('/api/v1', 'get')).toBe(null);
    expect(proof('/api/v1', 'POST', '')).toBe(null);
    expect(proof('/api/v1', 'POST', 'yz_csrf=%')).toBe(null);
    expect(proof('/api/v1', 'POST', 'yz_csrf=x; yz_csrf=y')).toBe(null);
    expect(proof('//other.invalid/api/v1')).toBe(null);
    expect(proof('http://example.invalid/api/v1')).toBe(null);
  });
});
