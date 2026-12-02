import { queryOptions } from '@tanstack/vue-query';
import { ApiError, authApi } from './api';
import type { UserInfo } from './types';

/** TanStack Query cache key owned by the auth server-state boundary. */
export const AUTH_ME_QUERY_KEY = ['auth', 'me'] as const;

export const meQueryOptions = queryOptions({
  queryKey: AUTH_ME_QUERY_KEY,
  queryFn: async (): Promise<UserInfo | null> => {
    try {
      return await authApi.me();
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        return null;
      }
      throw err;
    }
  },
});
