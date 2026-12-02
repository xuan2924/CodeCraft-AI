import { defineStore } from 'pinia';
import { ref } from 'vue';
import { AUTH_ME_QUERY_KEY, meQueryOptions } from '@/lib/auth';
import { queryClient } from '@/lib/queryClient';
import type { UserInfo } from '@/lib/types';

/**
 * Pinia only owns session bootstrap here. The authenticated user entity lives in the
 * TanStack Query cache (AUTH_ME_QUERY_KEY); login/logout mutations update that cache.
 */
export const useAuthStore = defineStore('auth', () => {
  const bootstrapped = ref(false);

  async function ensureSession(): Promise<UserInfo | null> {
    if (bootstrapped.value) {
      return queryClient.getQueryData<UserInfo | null>(AUTH_ME_QUERY_KEY) ?? null;
    }
    let user: UserInfo | null = null;
    try {
      user = await queryClient.fetchQuery(meQueryOptions);
    } catch {
      // Unreachable server is treated as an anonymous session during bootstrap.
    }
    bootstrapped.value = true;
    return user;
  }

  return { bootstrapped, ensureSession };
});
