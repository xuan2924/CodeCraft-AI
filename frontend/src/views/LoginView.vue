<script setup lang="ts">
import { Code2, Loader2 } from '@lucide/vue';
import { useMutation, useQueryClient } from '@tanstack/vue-query';
import { ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { AUTH_ME_QUERY_KEY } from '@/lib/auth';
import { authApi } from '@/lib/api';

const router = useRouter();
const route = useRoute();
const queryClient = useQueryClient();

const username = ref('');
const password = ref('');
const error = ref('');

const { mutateAsync: login, isPending } = useMutation({
  mutationFn: (credentials: { username: string; password: string }) =>
    authApi.login(credentials.username, credentials.password),
  onSuccess: (user) => {
    queryClient.setQueryData(AUTH_ME_QUERY_KEY, user);
  },
});

function safeRedirect(value: unknown): string | null {
  return typeof value === 'string' && value.startsWith('/') && !value.startsWith('//') ? value : null;
}

async function submit() {
  error.value = '';
  try {
    await login({ username: username.value.trim(), password: password.value });
    const redirect = safeRedirect(route.query.redirect);
    await router.push(redirect ?? { name: 'dashboard' });
  } catch (err) {
    error.value = err instanceof Error ? err.message : '登录失败';
  }
}
</script>

<template>
  <div class="flex min-h-screen items-center justify-center bg-slate-950 p-6">
    <div class="w-full max-w-sm rounded-2xl border border-slate-800 bg-slate-900/90 p-7 shadow-2xl">
      <div class="mb-6 flex items-center gap-2.5">
        <div class="flex h-9 w-9 items-center justify-center rounded-xl bg-indigo-600/20 text-indigo-400">
          <Code2 class="h-5 w-5" />
        </div>
        <div>
          <h1 class="text-base font-semibold text-white">
            CodeCraft-AI
          </h1>
          <p class="text-xs text-slate-400">
            AI 结对编程面试与工程演练平台
          </p>
        </div>
      </div>

      <form
        class="space-y-4"
        @submit.prevent="submit"
      >
        <div>
          <label
            for="login-username"
            class="mb-1 block text-xs font-medium text-slate-300"
          >用户名</label>
          <input
            id="login-username"
            v-model="username"
            type="text"
            required
            autocomplete="username"
            :aria-invalid="error !== ''"
            class="w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white focus:border-indigo-500 focus:outline-none"
          >
        </div>
        <div>
          <label
            for="login-password"
            class="mb-1 block text-xs font-medium text-slate-300"
          >密码</label>
          <input
            id="login-password"
            v-model="password"
            type="password"
            required
            autocomplete="current-password"
            :aria-invalid="error !== ''"
            class="w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white focus:border-indigo-500 focus:outline-none"
          >
        </div>
        <div
          v-if="error"
          role="alert"
          aria-live="assertive"
          class="rounded-lg border border-rose-500/40 bg-rose-950/30 px-3 py-2 text-xs text-rose-300"
        >
          {{ error }}
        </div>
        <button
          type="submit"
          :disabled="isPending"
          class="flex w-full items-center justify-center gap-2 rounded-lg bg-indigo-600 py-2 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
        >
          <Loader2
            v-if="isPending"
            class="h-4 w-4 animate-spin"
          />
          <span>登录工作台</span>
        </button>
      </form>
    </div>
  </div>
</template>
