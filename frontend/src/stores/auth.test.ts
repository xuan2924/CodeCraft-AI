import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AUTH_ME_QUERY_KEY } from '@/lib/auth';
import { ApiError, authApi } from '@/lib/api';
import { queryClient } from '@/lib/queryClient';
import type { UserInfo } from '@/lib/types';
import { useAuthStore } from './auth';

const alice: UserInfo = { id: 'u-1', username: 'alice', role: 'USER' };

describe('auth session bootstrap and TanStack Query boundary', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    queryClient.clear();
  });

  it('bootstraps the session once and keeps the server entity in the query cache', async () => {
    const meSpy = vi.spyOn(authApi, 'me').mockResolvedValue(alice);
    const store = useAuthStore();

    await expect(store.ensureSession()).resolves.toEqual(alice);
    await expect(store.ensureSession()).resolves.toEqual(alice);

    expect(meSpy).toHaveBeenCalledTimes(1);
    expect(queryClient.getQueryData(AUTH_ME_QUERY_KEY)).toEqual(alice);
  });

  it('treats a 401 as an anonymous session and caches null', async () => {
    vi.spyOn(authApi, 'me').mockRejectedValue(new ApiError(401, 'UNAUTHORIZED', 'no session'));
    const store = useAuthStore();

    await expect(store.ensureSession()).resolves.toBeNull();
    expect(queryClient.getQueryData(AUTH_ME_QUERY_KEY)).toBeNull();
  });

  it('does not throw when the server is unreachable during bootstrap', async () => {
    vi.spyOn(authApi, 'me').mockRejectedValue(new Error('offline'));
    const store = useAuthStore();

    await expect(store.ensureSession()).resolves.toBeNull();
  });
});
