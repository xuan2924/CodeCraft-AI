<script setup lang="ts">
import { ArrowRight, Clock, Play, Trash2 } from '@lucide/vue';
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query';
import { ref } from 'vue';
import { useRouter } from 'vue-router';
import AppHeader from '@/components/AppHeader.vue';
import { ApiError, exerciseApi } from '@/lib/api';

const router = useRouter();
const queryClient = useQueryClient();
const errMsg = ref('');

const { data: problems, isLoading: loadingProblems } = useQuery({
  queryKey: ['problems'],
  queryFn: exerciseApi.listProblems,
});

const { data: exercises, isLoading: loadingExercises } = useQuery({
  queryKey: ['exercises'],
  queryFn: exerciseApi.list,
});

const createMutation = useMutation({
  mutationFn: (problemId: string) => exerciseApi.create(problemId),
  onSuccess: async (created) => {
    await queryClient.invalidateQueries({ queryKey: ['exercises'] });
    await router.push({ name: 'workspace', params: { id: created.id } });
  },
  onError: (err) => {
    errMsg.value = err instanceof Error ? err.message : '创建演练失败';
  },
});

const deleteMutation = useMutation({
  mutationFn: async (id: string) => {
    // Control tokens are memory-only per tab; an unstored acquire only succeeds when no tab holds control.
    const lease = await exerciseApi.acquireControl(id, null);
    if (lease.status !== 'ACQUIRED' || !lease.token) {
      throw new ApiError(409, 'STALE_CONTROL', '该演练正在其他标签页控制中，请先关闭或接管后再删除');
    }
    await exerciseApi.remove(id, lease.token);
  },
  onSuccess: () => {
    errMsg.value = '';
    return queryClient.invalidateQueries({ queryKey: ['exercises'] });
  },
  onError: (err) => {
    errMsg.value = err instanceof Error ? err.message : '删除演练失败';
  },
});

function diffClass(d: string) {
  if (d === 'EASY') return 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30';
  if (d === 'HARD') return 'bg-rose-500/15 text-rose-300 border-rose-500/30';
  return 'bg-amber-500/15 text-amber-300 border-amber-500/30';
}
</script>

<template>
  <div class="flex min-h-screen flex-col bg-slate-950">
    <AppHeader />
    <main class="mx-auto w-full max-w-6xl flex-1 space-y-8 p-6">
      <div
        v-if="errMsg"
        class="rounded-lg border border-rose-500/40 bg-rose-950/30 px-4 py-2.5 text-sm text-rose-300"
      >
        {{ errMsg }}
      </div>

      <section>
        <div class="mb-4 flex items-center justify-between">
          <div>
            <h1 class="text-lg font-semibold text-white">
              工程演练题库
            </h1>
            <p class="text-xs text-slate-400">
              每道题支持 Base + Challenge 两阶段隐藏验收、L2 热编译单测、常驻开发容器与 AI 结对编程
            </p>
          </div>
        </div>

        <div
          v-if="loadingProblems"
          class="text-sm text-slate-400"
        >
          正在加载题库...
        </div>
        <div
          v-else
          class="grid gap-4 md:grid-cols-3"
        >
          <div
            v-for="p in problems"
            :key="p.id"
            class="flex flex-col justify-between rounded-xl border border-slate-800 bg-slate-900/70 p-4 transition hover:border-indigo-500/50"
          >
            <div>
              <div class="flex items-center justify-between gap-2">
                <span
                  class="rounded border px-2 py-0.5 text-[11px] font-medium"
                  :class="diffClass(p.difficulty)"
                >{{ p.difficulty }}</span>
                <span class="flex items-center gap-1 text-xs text-slate-400">
                  <Clock class="h-3.5 w-3.5" /> {{ Math.round(p.durationSeconds / 60) }} 分钟
                </span>
              </div>
              <h2 class="mt-3 text-base font-semibold text-white">
                {{ p.title }}
              </h2>
              <p class="mt-1 text-xs text-slate-400">
                Challenge：{{ p.challengeTitle }}
              </p>
              <div class="mt-3 flex flex-wrap gap-1.5 text-[11px] text-slate-300">
                <span class="rounded bg-slate-800 px-2 py-0.5">Base {{ p.baseTestCount }} 用例</span>
                <span class="rounded bg-slate-800 px-2 py-0.5">Challenge {{ p.challengeTestCount }} 用例</span>
                <span class="rounded bg-slate-800 px-2 py-0.5">{{ p.language.toUpperCase() }}</span>
              </div>
            </div>
            <button
              :disabled="createMutation.isPending.value"
              class="mt-4 flex w-full items-center justify-center gap-1.5 rounded-lg bg-indigo-600 py-2 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
              @click="createMutation.mutate(p.id)"
            >
              <Play class="h-3.5 w-3.5" />
              <span>新建演练</span>
            </button>
          </div>
        </div>
      </section>

      <section>
        <h2 class="mb-3 text-base font-semibold text-white">
          我的演练记录
        </h2>
        <div
          v-if="loadingExercises"
          class="text-sm text-slate-400"
        >
          加载中...
        </div>
        <div
          v-else-if="!exercises || exercises.length === 0"
          class="rounded-xl border border-dashed border-slate-800 p-8 text-center text-sm text-slate-500"
        >
          暂无演练记录，点击上方题目立即开始。
        </div>
        <div
          v-else
          class="overflow-hidden rounded-xl border border-slate-800 bg-slate-900/50"
        >
          <table class="w-full text-left text-xs">
            <thead class="border-b border-slate-800 bg-slate-900 text-slate-400">
              <tr>
                <th class="px-4 py-2.5">
                  题目
                </th>
                <th class="px-4 py-2.5">
                  状态 / 阶段
                </th>
                <th class="px-4 py-2.5">
                  Revision
                </th>
                <th class="px-4 py-2.5">
                  创建时间
                </th>
                <th class="px-4 py-2.5 text-right">
                  操作
                </th>
              </tr>
            </thead>
            <tbody class="divide-y divide-slate-800/70">
              <tr
                v-for="ex in exercises"
                :key="ex.id"
                class="hover:bg-slate-800/40"
              >
                <td class="px-4 py-3 font-medium text-slate-100">
                  {{ ex.problemTitle }}
                </td>
                <td class="px-4 py-3">
                  <span class="mr-1.5 rounded bg-slate-800 px-2 py-0.5 font-medium text-indigo-300">{{ ex.state }}</span>
                  <span class="rounded bg-slate-800 px-2 py-0.5 text-slate-300">{{ ex.stage }}</span>
                </td>
                <td class="px-4 py-3 font-mono text-slate-300">
                  r{{ ex.revision }}
                </td>
                <td class="px-4 py-3 text-slate-400">
                  {{ new Date(ex.createdAt).toLocaleString() }}
                </td>
                <td class="px-4 py-3 text-right">
                  <div class="inline-flex items-center gap-2">
                    <router-link
                      :to="{ name: 'workspace', params: { id: ex.id } }"
                      class="inline-flex items-center gap-1 rounded-md bg-indigo-600/90 px-2.5 py-1 font-medium text-white hover:bg-indigo-500"
                    >
                      进入 <ArrowRight class="h-3 w-3" />
                    </router-link>
                    <button
                      aria-label="删除演练"
                      class="rounded-md border border-slate-700 p-1 text-slate-400 hover:border-rose-500/40 hover:text-rose-400"
                      @click="deleteMutation.mutate(ex.id)"
                    >
                      <Trash2 class="h-3.5 w-3.5" />
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </main>
  </div>
</template>
