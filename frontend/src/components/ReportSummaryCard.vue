<script setup lang="ts">
import { computed } from 'vue';
import { parseReportSummary, type SuiteFactSummary } from '@/lib/reportSummary';

const props = defineProps<{
  summaryJson: string | null | undefined;
}>();

const summary = computed(() => parseReportSummary(props.summaryJson));

function formatSuiteCounts(suite: SuiteFactSummary | null): string {
  if (!suite) return '-';
  return `${suite.passed} / ${suite.total} (${suite.passRate.toFixed(1)}%)`;
}

function formatSuiteTiming(suite: SuiteFactSummary | null): string {
  if (!suite) return '-';
  return `编译 ${suite.compileMs}ms · 测试 ${suite.testMs}ms`;
}
</script>

<template>
  <section
    v-if="summary"
    aria-label="平台核验客观摘要"
    class="rounded-md border border-slate-700/80 bg-slate-900/80 p-3 text-xs text-slate-200"
  >
    <div class="mb-2 flex flex-wrap items-center justify-between gap-2 border-b border-slate-800 pb-2">
      <div class="flex items-center gap-2">
        <span class="font-semibold text-indigo-300">平台核验客观摘要</span>
        <span class="rounded bg-slate-800 px-1.5 py-0.5 font-mono text-[11px] text-slate-300">
          {{ summary.problemId }}
        </span>
      </div>
      <div class="flex items-center gap-2 text-[11px] text-slate-400">
        <span>到达阶段: {{ summary.stageReached }}</span>
        <span>·</span>
        <span>测试运行: {{ summary.totalTestRuns }} 次</span>
      </div>
    </div>

    <div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
      <div class="rounded border border-slate-800 bg-slate-950/60 p-2">
        <div class="mb-1 flex items-center justify-between">
          <span class="font-semibold text-slate-200">BASE 套件</span>
          <span
            class="rounded px-1.5 py-0.5 text-[10px] font-semibold"
            :class="
              summary.latestBase?.state === 'PASSED'
                ? 'bg-emerald-500/20 text-emerald-300'
                : summary.latestBase
                  ? 'bg-rose-500/20 text-rose-300'
                  : 'bg-slate-800 text-slate-400'
            "
          >
            {{ summary.latestBase ? summary.latestBase.state : '未运行' }}
          </span>
        </div>
        <div class="space-y-0.5 text-[11px] text-slate-300">
          <div>通过率: {{ formatSuiteCounts(summary.latestBase) }}</div>
          <div v-if="summary.latestBase">
            失败 {{ summary.latestBase.failed }} · 错误 {{ summary.latestBase.errors }} · 跳过 {{ summary.latestBase.skipped }}
          </div>
          <div v-else>
            统计: -
          </div>
          <div class="text-slate-400">
            {{ formatSuiteTiming(summary.latestBase) }}
          </div>
        </div>
      </div>

      <div class="rounded border border-slate-800 bg-slate-950/60 p-2">
        <div class="mb-1 flex items-center justify-between">
          <span class="font-semibold text-slate-200">CHALLENGE 套件</span>
          <span
            class="rounded px-1.5 py-0.5 text-[10px] font-semibold"
            :class="
              summary.latestChallenge?.state === 'PASSED'
                ? 'bg-emerald-500/20 text-emerald-300'
                : summary.latestChallenge
                  ? 'bg-rose-500/20 text-rose-300'
                  : 'bg-slate-800 text-slate-400'
            "
          >
            {{ summary.latestChallenge ? summary.latestChallenge.state : '未运行' }}
          </span>
        </div>
        <div class="space-y-0.5 text-[11px] text-slate-300">
          <div>通过率: {{ formatSuiteCounts(summary.latestChallenge) }}</div>
          <div v-if="summary.latestChallenge">
            失败 {{ summary.latestChallenge.failed }} · 错误 {{ summary.latestChallenge.errors }} · 跳过 {{ summary.latestChallenge.skipped }}
          </div>
          <div v-else>
            统计: -
          </div>
          <div class="text-slate-400">
            {{ formatSuiteTiming(summary.latestChallenge) }}
          </div>
        </div>
      </div>
    </div>
  </section>
</template>
