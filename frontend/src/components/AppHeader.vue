<script setup lang="ts">
import { Code2, LogOut, Settings } from '@lucide/vue';
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query';
import { useRouter } from 'vue-router';
import { AUTH_ME_QUERY_KEY, meQueryOptions } from '@/lib/auth';
import { authApi } from '@/lib/api';

const router = useRouter();
const queryClient = useQueryClient();
const { data: user } = useQuery(meQueryOptions);

const logoutMutation = useMutation({
  mutationFn: authApi.logout,
  onSettled: () => {
    queryClient.setQueryData(AUTH_ME_QUERY_KEY, null);
  },
});

async function handleLogout() {
  try {
    await logoutMutation.mutateAsync();
  } catch {
    // Session cache is cleared in onSettled; the login screen remains the safe destination.
  }
  await router.push({ name: 'login' });
}
</script>

<template>
  <header class="flex h-12 shrink-0 items-center justify-between border-b border-slate-800 bg-slate-900/90 px-4">
    <div class="flex items-center gap-4">
      <router-link
        :to="{ name: 'dashboard' }"
        class="flex items-center gap-2 text-sm font-semibold tracking-tight text-slate-100 hover:text-indigo-400"
      >
        <Code2 class="h-4 w-4 text-indigo-400" />
        <span>CodeCraft-AI</span>
      </router-link>
      <nav class="flex items-center gap-2 text-xs">
        <router-link
          :to="{ name: 'dashboard' }"
          class="rounded-md px-2.5 py-1 text-slate-300 hover:bg-slate-800 hover:text-white"
          active-class="bg-slate-800 text-white font-medium"
        >
          题库与演练
        </router-link>
        <router-link
          :to="{ name: 'settings' }"
          class="flex items-center gap-1 rounded-md px-2.5 py-1 text-slate-300 hover:bg-slate-800 hover:text-white"
          active-class="bg-slate-800 text-white font-medium"
        >
          <Settings class="h-3.5 w-3.5" />
          <span>模型与技能设置</span>
        </router-link>
      </nav>
    </div>

    <div
      v-if="user"
      class="flex items-center gap-3 text-xs"
    >
      <span class="rounded-full border border-slate-700 bg-slate-800 px-2.5 py-0.5 text-slate-200">
        {{ user.username }}
        <span
          v-if="user.role === 'ADMIN'"
          class="ml-1 text-indigo-400"
        >ADMIN</span>
      </span>
      <button
        class="flex items-center gap-1 rounded-md border border-slate-700 px-2 py-1 text-slate-300 hover:bg-slate-800 hover:text-white"
        @click="handleLogout"
      >
        <LogOut class="h-3.5 w-3.5" />
        <span>退出</span>
      </button>
    </div>
  </header>
</template>
