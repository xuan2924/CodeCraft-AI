import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, authApi } from './api';

interface FakeResponse {
  ok: boolean;
  status: number;
  statusText: string;
  text: () => Promise<string>;
}

function stubFetch(
  body: string,
  options: { ok?: boolean; status?: number; statusText?: string } = {},
): void {
  const response: FakeResponse = {
    ok: options.ok ?? true,
    status: options.status ?? 200,
    statusText: options.statusText ?? 'OK',
    text: async () => body,
  };
  vi.stubGlobal('fetch', vi.fn(async () => response));
}

describe('api response envelope validation', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('returns data from a valid success envelope', async () => {
    stubFetch(
      JSON.stringify({
        code: 'OK',
        message: 'OK',
        data: { id: 'u-1', username: 'alice', role: 'USER' },
        traceId: 'trace-1',
      }),
    );

    await expect(authApi.me()).resolves.toEqual({ id: 'u-1', username: 'alice', role: 'USER' });
  });

  it('accepts a null data payload for void responses', async () => {
    stubFetch(JSON.stringify({ code: 'OK', message: 'OK', data: null }));

    await expect(authApi.logout()).resolves.toBeNull();
  });

  it('rejects malformed success envelopes instead of returning undefined', async () => {
    const malformedBodies = [
      '',
      '<html>not json</html>',
      '[]',
      '{"code":"OK","message":"OK"}',
      '{"code":1,"message":"OK","data":null}',
      '{"code":"OK","message":"OK","data":null,"traceId":7}',
    ];

    for (const body of malformedBodies) {
      stubFetch(body);
      await expect(authApi.me())
        .rejects.toMatchObject({ name: 'ApiError', code: 'INVALID_RESPONSE' });
    }
  });

  it('rejects a 2xx response that carries a non-OK envelope code', async () => {
    stubFetch(JSON.stringify({ code: 'CONFLICT', message: 'Username already exists', data: null }));

    await expect(authApi.me()).rejects.toMatchObject({
      name: 'ApiError',
      status: 200,
      code: 'CONFLICT',
      message: 'Username already exists',
    });
  });

  it('surfaces envelope code and message for non-2xx JSON errors', async () => {
    stubFetch(
      JSON.stringify({ code: 'CONFLICT', message: 'Username already exists', data: null }),
      { ok: false, status: 409, statusText: 'Conflict' },
    );

    await expect(authApi.createUser('alice', 'password123', 'USER')).rejects.toMatchObject({
      name: 'ApiError',
      status: 409,
      code: 'CONFLICT',
      message: 'Username already exists',
    });
  });

  it('falls back to HTTP_ERROR when an error body is not a valid envelope', async () => {
    stubFetch('<html>bad gateway</html>', { ok: false, status: 502, statusText: 'Bad Gateway' });

    const error = await authApi.me().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({
      status: 502,
      code: 'HTTP_ERROR',
      message: '<html>bad gateway</html>',
    });
  });
});
