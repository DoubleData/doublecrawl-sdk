import { describe, expect, it } from 'vitest';
import { apiError } from '../src/errors.js';
import { PermissionDeniedError, RateLimitError, TargetBlockedError } from '../src/index.js';

const fields = (code: string) => ({ status: 403, code, requestId: 'r1', retryAfterMs: null });

describe('403 mapping', () => {
  it('target_blocked is a TargetBlockedError and still a PermissionDeniedError', () => {
    const e = apiError('target domain is on the restricted list', fields('target_blocked'));
    expect(e).toBeInstanceOf(TargetBlockedError);
    expect(e).toBeInstanceOf(PermissionDeniedError);
    expect(e.name).toBe('TargetBlockedError');
  });
  it('any other 403 stays a plain PermissionDeniedError', () => {
    const e = apiError('suspended', fields('requester_suspended'));
    expect(e).toBeInstanceOf(PermissionDeniedError);
    expect(e).not.toBeInstanceOf(TargetBlockedError);
  });
});

describe('429 mapping', () => {
  it('target_rate_limited is a RateLimitError with the router time', () => {
    const e = apiError('rate limited', { status: 429, code: 'target_rate_limited', requestId: 'r1', retryAfterMs: 1000 });
    expect(e).toBeInstanceOf(RateLimitError);
    expect(e.retryAfterMs).toBe(1000);
  });
});
