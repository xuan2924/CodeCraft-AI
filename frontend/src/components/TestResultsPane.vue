<script setup lang="ts">
import { CheckCircle2, Clock, MinusCircle, Play, XCircle } from '@lucide/vue';
import { computed, ref } from 'vue';
import type { TestRunItem } from '@/lib/types';

const props = defineProps<{
  runs: TestRunItem[];
  liveOutput: string;
}>();

const selectedId = ref<string | null>(null);
const activeRun = computed(() => {
  if (selectedId.value) {
    return props.runs.find((r) => r.id === selectedId.value) ?? props.runs[0] ?? null;
  }
  return props.runs[0] ?? null;
});

function badgeClass(state: TestRunItem['state']): string {
  if (state === 'PASSED') return 'bg-emerald-500/20 text-emerald-300 border-emerald-500/40';
  if (state === 'RUNNING') return 'bg-indigo-500/20 text-indigo-300 border-indigo-500/40';
  return 'bg-rose-500/20 text-rose-300 border-rose-500/40';
}

function formatDuration(ms: number | null | undefined, running = false): string {
  if (running || ms === null || ms === undefined || !Number.isFinite(ms)) {
    return '-';
  }
  return `${ms} ms`;
}
</script>

<template>
  <div class="flex h-full flex-col overflow-hidden bg-slate-950 text-xs">
    <div
      v-if="runs.length === 0"
      class="flex flex-1 items-center justify-center text-slate-500"
    >
      <Play class="mr-1.5 h-3.5 w-3.5" />
      点击顶部「运行隐藏测试」执行 L2 热编译与 AppCDS JUnit 验收
    </div>
    <div
      v-else
      class="flex min-h-0 flex-1"
    >
      <aside class="w-48 shrink-0 overflow-y-auto border-r border-slate-800 p-2 space-y-1">
        <button
          v-for="r in runs"
          :key="r.id"
          type="button"
          :aria-current="activeRun?.id === r.id ? 'true' : undefined"
          class="flex w-full items-center justify-between rounded-md border px-2 py-1.5 text-left transition"
          :class="activeRun?.id === r.id ? 'border-indigo-500/60 bg-slate-800/90' : 'border-transparent hover:bg-slate-900'"
          @click="selectedId = r.id"
        >
          <div>
            <div class="font-medium text-slate-200">
              {{ r.target }} · rev {{ r.revision }}
            </div>
            <div class="text-[11px] text-slate-400">
              {{ r.passedCount }}✓ / {{ r.failedCount + r.errorCount }}✗
            </div>
          </div>
          <span
            class="rounded border px-1.5 py-0.5 text-[10px] font-medium"
            :class="badgeClass(r.state)"
          >{{ r.state }}</span>
        </button>
      </aside>

      <div
        v-if="activeRun"
        class="flex-1 overflow-y-auto p-3 space-y-3"
      >
        <div class="flex flex-wrap items-center gap-2">
          <span
            class="rounded border px-2 py-0.5 font-semibold"
            :class="badgeClass(activeRun.state)"
          >{{ activeRun.state }}</span>
          <span class="text-slate-300">
            通过 {{ activeRun.passedCount }} · 失败 {{ activeRun.failedCount }} · 错误 {{ activeRun.errorCount }}
          </span>
          <span class="flex items-center gap-1 rounded bg-slate-800 px-2 py-0.5 text-indigo-300">
            <Clock class="h-3 w-3" />
            编译 {{ formatDuration(activeRun.compileMs, activeRun.state === 'RUNNING') }} · 单测 {{ formatDuration(activeRun.testMs, activeRun.state === 'RUNNING') }}
          </span>
        </div>

        <div
          v-if="activeRun.compileErrors.length > 0"
          class="rounded-lg border border-rose-500/30 bg-rose-950/20 p-2.5 space-y-1"
        >
          <div class="font-semibold text-rose-300">
            编译错误 ({{ activeRun.compileErrors.length }})
          </div>
          <div
            v-for="(ce, idx) in activeRun.compileErrors"
            :key="idx"
            class="font-mono text-[11px] text-rose-200"
          >
            {{ ce.file }}:{{ ce.line }}:{{ ce.column }} — {{ ce.message }}
          </div>
        </div>

        <div
          v-if="activeRun.cases.length > 0"
          class="space-y-1"
        >
          <div
            v-for="c in activeRun.cases"
            :key="c.name"
            data-testid="test-case-row"
            class="flex items-start justify-between rounded-md border border-slate-800/80 bg-slate-900/60 px-2.5 py-1.5"
          >
            <div class="flex items-start gap-2">
              <CheckCircle2
                v-if="c.status === 'PASSED'"
                class="mt-0.5 h-3.5 w-3.5 shrink-0 text-emerald-400"
              />
              <MinusCircle
                v-else-if="c.status === 'SKIPPED'"
                data-testid="icon-skipped"
                class="mt-0.5 h-3.5 w-3.5 shrink-0 text-slate-400"
              />
              <XCircle
                v-else
                class="mt-0.5 h-3.5 w-3.5 shrink-0 text-rose-400"
              />
              <div>
                <div class="font-mono text-slate-200">
                  {{ c.name }}
                </div>
                <div
                  v-if="c.message"
                  class="mt-0.5 font-mono text-[11px]"
                  :class="c.status === 'SKIPPED' ? 'text-slate-400' : 'text-rose-300'"
                >
                  {{ c.message }}
                </div>
              </div>
            </div>
            <span
              data-testid="case-duration"
              class="shrink-0 font-mono text-[11px] text-slate-400"
            >{{ formatDuration(c.durationMs, activeRun.state === 'RUNNING') }}</span>
          </div>
        </div>

        <pre
          v-if="activeRun.output || liveOutput"
          class="max-h-48 overflow-auto rounded-lg border border-slate-800 bg-slate-900 p-2 font-mono text-[11px] text-slate-300 whitespace-pre-wrap"
        >{{ activeRun.output || liveOutput }}</pre>
      </div>
    </div>
  </div>
</template>
