<script setup lang="ts">
import { Code2, Loader2 } from '@lucide/vue';
import { ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/stores/auth';

const auth = useAuthStore();
const router = useRouter();
const route = useRoute();

const username = ref('admin');
const password = ref('');
const error = ref('');
const submitting = ref(false);

async function submit() {
  error.value = '';
  submitting.value = true;
  try {
    await auth.login(username.value.trim(), password.value);
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/';
    await router.push(redirect);
  } catch (err) {
    error.value = err instanceof Error ? err.message : '登录失败';
  } finally {
    submitting.value = false;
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
          <label class="mb-1 block text-xs font-medium text-slate-300">用户名</label>
          <input
            v-model="username"
            type="text"
            required
            autocomplete="username"
            class="w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white focus:border-indigo-500 focus:outline-none"
          >
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-slate-300">密码</label>
          <input
            v-model="password"
            type="password"
            required
            autocomplete="current-password"
            class="w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white focus:border-indigo-500 focus:outline-none"
          >
        </div>
        <div
          v-if="error"
          class="rounded-lg border border-rose-500/40 bg-rose-950/30 px-3 py-2 text-xs text-rose-300"
        >
          {{ error }}
        </div>
        <button
          type="submit"
          :disabled="submitting"
          class="flex w-full items-center justify-center gap-2 rounded-lg bg-indigo-600 py-2 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
        >
          <Loader2
            v-if="submitting"
            class="h-4 w-4 animate-spin"
          />
          <span>登录工作台</span>
        </button>
      </form>
    </div>
  </div>
</template>
