<script setup lang="ts">
import {
  AlertTriangle,
  BookOpen,
  FileCode2,
  Flag,
  FolderTree,
  History,
  Play,
  RefreshCw,
  Save,
  Sparkles,
  Square,
  Terminal,
  Wifi,
  WifiOff,
} from '@lucide/vue';
import { useQuery } from '@tanstack/vue-query';
import { TabsContent, TabsList, TabsRoot, TabsTrigger } from 'reka-ui';
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { useRoute } from 'vue-router';
import AppHeader from '@/components/AppHeader.vue';
import ChatThread, { type UnifiedChatItem } from '@/components/ChatThread.vue';
import MarkdownView from '@/components/MarkdownView.vue';
import MonacoEditor from '@/components/MonacoEditor.vue';
import ReportSummaryCard from '@/components/ReportSummaryCard.vue';
import TerminalPane from '@/components/TerminalPane.vue';
import TestResultsPane from '@/components/TestResultsPane.vue';
import { aiApi, copilotApi, exerciseApi, modelApi } from '@/lib/api';
import { connectExerciseSse, type SseSubscription } from '@/lib/sse';
import type { CopilotConversation, HistoryResponse } from '@/lib/types';
import { useWorkspaceStore } from '@/stores/workspace';

const route = useRoute();
const exerciseId = computed(() => String(route.params.id));
const store = useWorkspaceStore();

const loading = ref(true);
const actionError = ref('');
const bottomTab = ref('tests');
const leftTab = ref('files');
const rightTab = ref('copilot');
const interviewerMode = ref<'CLARIFY' | 'HINT' | 'DEFENSE'>('CLARIFY');
const hintLevel = ref(1);
const conversations = ref<CopilotConversation[]>([]);
const historyData = ref<HistoryResponse | null>(null);
const showHistory = ref(false);

const { data: personalModels } = useQuery({
  queryKey: ['models'],
  queryFn: modelApi.listPersonal,
});

let sseSub: SseSubscription | null = null;
let disposed = false;
let loadController: AbortController | null = null;

function isAbortError(err: unknown): boolean {
  return err instanceof Error && err.name === 'AbortError';
}

const isCopilotRunning = computed(() => {
  const tasks = store.copilotDetail?.tasks ?? [];
  return tasks.some((t) => t.kind === 'MAIN' && (t.state === 'RUNNING' || t.state === 'WAITING_APPROVAL'));
});

const copilotChatItems = computed<UnifiedChatItem[]>(() =>
  (store.copilotDetail?.messages ?? []).map((m) => ({
    id: m.id,
    role: m.role,
    content: m.content,
    thinking: m.thinking,
    toolCalls: m.toolCalls,
    toolName: m.toolName,
    badge: m.subagentTaskId ? 'Subagent' : null,
  })),
);

const btwChatItems = computed<UnifiedChatItem[]>(() =>
  (store.copilotDetail?.btwMessages ?? []).map((m) => ({
    id: m.id,
    role: m.role,
    content: m.content,
    thinking: m.thinking,
    badge: 'BTW',
  })),
);

const interviewerChatItems = computed<UnifiedChatItem[]>(() =>
  store.interviewerMessages.map((m) => ({
    id: m.id,
    role: m.role,
    content: m.content,
    badge: m.mode === 'HINT' ? `HINT L${m.hintLevel ?? 1}` : m.mode,
  })),
);

const canMutate = computed(
  () => store.snapshot?.exercise.state === 'ACTIVE' && store.controlStatus === 'ACQUIRED',
);

async function loadAll(signal?: AbortSignal, reconcile = false) {
  if (reconcile) {
    // Drop transient stream tails that may have arrived before the connection dropped;
    // the authoritative conversation detail below rebuilds the visible state.
    store.copilotStreamText = '';
    store.copilotStreamThinking = '';
  }
  const snap = await exerciseApi.snapshot(exerciseId.value, signal);
  if (disposed || signal?.aborted) return;
  store.snapshot = snap;
  if (!store.openFilePath) {
    const firstJava = snap.files.paths.find((p) => p.endsWith('.java')) ?? snap.files.paths[0];
    if (firstJava) {
      await store.openFile(firstJava, signal);
      if (disposed || signal?.aborted) return;
    }
  }
  const [convs, ims, rep] = await Promise.all([
    copilotApi.listConversations(exerciseId.value, signal),
    aiApi.listInterviewer(exerciseId.value, signal),
    aiApi.getReport(exerciseId.value, signal),
  ]);
  if (disposed || signal?.aborted) return;
  conversations.value = convs;
  store.interviewerMessages = ims;
  store.report = rep;
  const activeId = store.activeConversationId || convs[0]?.id;
  if (activeId) {
    store.activeConversationId = activeId;
    const detail = await copilotApi.detail(exerciseId.value, activeId, signal);
    if (disposed || signal?.aborted) return;
    store.copilotDetail = detail;
    store.pendingApproval = detail.pendingApproval ?? null;
  }
  if (reconcile && store.openFilePath && !store.isDirty && snap.files.paths.includes(store.openFilePath)) {
    await store.openFile(store.openFilePath, signal);
  }
}

onMounted(async () => {
  store.reset(exerciseId.value);
  loadController = new AbortController();
  try {
    await store.acquireControl();
    if (disposed) return;
    await loadAll(loadController.signal);
    if (disposed || loadController.signal.aborted) return;
    sseSub = connectExerciseSse(
      exerciseId.value,
      (st) => {
        store.sseStatus = st;
      },
      (type, data) => store.applySseEvent(type, data),
      (signal) => {
        void loadAll(signal, true).catch((err: unknown) => {
          if (disposed || isAbortError(err)) return;
          actionError.value = err instanceof Error ? err.message : '刷新工作区失败';
        });
      },
    );
    // Guard the tiny window where unmount ran between the check above and connect returning.
    if (disposed) {
      sseSub.close();
      sseSub = null;
    }
  } catch (err) {
    if (!disposed && !isAbortError(err)) {
      actionError.value = err instanceof Error ? err.message : '加载工作区失败';
    }
  } finally {
    if (!disposed) loading.value = false;
  }
});

onBeforeUnmount(() => {
  disposed = true;
  loadController?.abort();
  loadController = null;
  sseSub?.close();
  sseSub = null;
});

async function runWrite<T>(fallback: string, fn: () => Promise<T>): Promise<T | undefined> {
  actionError.value = '';
  try {
    return await fn();
  } catch (err) {
    actionError.value = store.handleWriteError(err, fallback);
    return undefined;
  }
}

async function handleTakeover() {
  actionError.value = '';
  try {
    await store.takeoverControl();
  } catch (err) {
    actionError.value = err instanceof Error ? err.message : '接管控制权失败';
  }
}

async function handleOpenFile(path: string) {
  await runWrite('打开文件失败', () => store.openFile(path));
}

async function handleSaveFile() {
  await runWrite('保存失败', () => store.saveCurrentFile());
}

async function handleStart() {
  await runWrite('启动失败', async () => {
    const updated = await exerciseApi.start(exerciseId.value, store.controlToken);
    if (store.snapshot) store.snapshot = { ...store.snapshot, exercise: updated };
  });
}

async function handleAdvanceChallenge() {
  await runWrite('进入 Challenge 失败', async () => {
    await exerciseApi.advanceChallenge(exerciseId.value, store.controlToken);
    await loadAll();
  });
}

async function handleEnd() {
  actionError.value = '';
  const saved = await store.ensureSaved();
  if (!saved) return;
  await runWrite('结束演练失败', async () => {
    const updated = await exerciseApi.end(exerciseId.value, store.controlToken);
    if (store.snapshot) store.snapshot = { ...store.snapshot, exercise: updated, reportState: 'QUEUED' };
    bottomTab.value = 'report';
  });
}

async function handleRunTests() {
  actionError.value = '';
  const saved = await store.ensureSaved();
  if (!saved) return;
  await runWrite('运行测试失败', async () => {
    bottomTab.value = 'tests';
    await exerciseApi.runTest(exerciseId.value, store.controlToken, store.snapshot?.files.revision ?? 0);
  });
}

async function handleSelectConversation(convId: string) {
  await runWrite('切换会话失败', async () => {
    store.activeConversationId = convId;
    const detail = await copilotApi.detail(exerciseId.value, convId);
    store.copilotDetail = detail;
    store.pendingApproval = detail.pendingApproval ?? null;
  });
}

async function handleNewConversation() {
  await runWrite('新建会话失败', async () => {
    const c = await copilotApi.createConversation(
      exerciseId.value,
      store.controlToken,
      `Chat ${conversations.value.length + 1}`,
    );
    conversations.value = [...conversations.value, c];
    await handleSelectConversation(c.id);
  });
}

async function handleCopilotSend(prompt: string) {
  actionError.value = '';
  const saved = await store.ensureSaved();
  if (!saved || !store.activeConversationId) return;
  const convId = store.activeConversationId;
  await runWrite('Copilot 发送失败', () =>
    copilotApi.send(exerciseId.value, convId, store.controlToken, prompt),
  );
}

async function handleCopilotSteer(prompt: string) {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  await runWrite('Copilot 转向失败', () =>
    copilotApi.steer(exerciseId.value, convId, store.controlToken, prompt),
  );
}

async function handleCopilotFollowup(prompt: string) {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  await runWrite('添加跟进失败', () =>
    copilotApi.addFollowup(exerciseId.value, convId, store.controlToken, prompt),
  );
}

async function handleCancelFollowup(fid: string) {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  await runWrite('取消跟进失败', () =>
    copilotApi.cancelFollowup(exerciseId.value, convId, fid, store.controlToken),
  );
}

async function handleCopilotStop() {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  await runWrite('停止 Copilot 失败', () =>
    copilotApi.stop(exerciseId.value, convId, store.controlToken),
  );
}

async function handleApproval(approvalId: string, approved: boolean, reason = '') {
  await runWrite('提交审批失败', async () => {
    await copilotApi.decideApproval(exerciseId.value, store.controlToken, approvalId, approved, reason);
    store.pendingApproval = null;
  });
}

async function handleAskBtw(prompt: string) {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  store.btwError = '';
  const asked = await runWrite('BTW 提问失败', () =>
    copilotApi.askBtw(exerciseId.value, convId, store.controlToken, prompt),
  );
  if (asked) store.btwRequestId = asked.id;
}

/** Explicit bring-back: BTW stays isolated until the user chooses to steer or start a main turn with it. */
async function handleBringBack(content: string) {
  if (!store.activeConversationId) return;
  const convId = store.activeConversationId;
  const marked = `[BTW 结论带回]\n${content}`;
  if (isCopilotRunning.value) {
    await runWrite('带回主线失败', () =>
      copilotApi.steer(exerciseId.value, convId, store.controlToken, marked),
    );
    return;
  }
  const saved = await store.ensureSaved();
  if (!saved) return;
  await runWrite('带回主线失败', () =>
    copilotApi.send(exerciseId.value, convId, store.controlToken, marked),
  );
}

async function handleAskInterviewer(prompt: string) {
  await runWrite('面试官提问失败', () =>
    aiApi.askInterviewer(exerciseId.value, store.controlToken, interviewerMode.value, prompt, hintLevel.value),
  );
}

async function handleSettingsChange(selectedModelId: string | null, approvalMode: 'AUTO' | 'ASK') {
  await runWrite('更新设置失败', async () => {
    const updated = await exerciseApi.updateSettings(exerciseId.value, store.controlToken, {
      selectedModelId,
      approvalMode,
    });
    if (store.snapshot) store.snapshot = { ...store.snapshot, exercise: updated };
  });
}

async function toggleHistory() {
  showHistory.value = !showHistory.value;
  if (showHistory.value) {
    await runWrite('加载历史失败', async () => {
      historyData.value = await exerciseApi.history(exerciseId.value);
    });
  }
}

async function handleRestore(commitHash: string) {
  await runWrite('回滚失败', async () => {
    await exerciseApi.restore(exerciseId.value, store.controlToken, store.snapshot?.files.revision ?? 0, commitHash);
    await loadAll();
    if (store.openFilePath) await store.openFile(store.openFilePath);
  });
}

async function handleRetryReport() {
  await runWrite('重新生成报告失败', async () => {
    store.report = await aiApi.retryReport(exerciseId.value, store.controlToken);
  });
}
</script>

<template>
  <div class="flex h-screen flex-col overflow-hidden bg-slate-950 text-slate-100">
    <AppHeader />

    <!-- Multi-tab Control Takeover Banner -->
    <div
      v-if="store.controlStatus !== 'ACQUIRED'"
      class="flex items-center justify-between border-b border-amber-500/40 bg-amber-950/50 px-4 py-1.5 text-xs text-amber-200"
    >
      <div class="flex items-center gap-2">
        <AlertTriangle class="h-4 w-4 text-amber-400" />
        <span v-if="store.controlStatus === 'STALE'">
          当前标签页控制权已过期（已被其他标签页接管，代次 #{{ store.controlGeneration }}），写操作已暂停，请点击「接管控制权」恢复。
        </span>
        <span v-else>
          当前演练控制权被其他标签页持有（代次 #{{ store.controlGeneration }}），当前页处于只读浏览模式。
        </span>
      </div>
      <button
        class="rounded-md bg-amber-500 px-3 py-1 font-semibold text-slate-950 hover:bg-amber-400"
        @click="handleTakeover"
      >
        接管控制权
      </button>
    </div>

    <!-- Exercise Action Bar -->
    <div
      v-if="store.snapshot"
      class="flex h-11 shrink-0 items-center justify-between border-b border-slate-800 bg-slate-900/70 px-4 text-xs"
    >
      <div class="flex items-center gap-3">
        <span class="font-semibold text-white">{{ store.snapshot.exercise.problemTitle }}</span>
        <span class="rounded bg-indigo-500/20 px-2 py-0.5 font-medium text-indigo-300">
          {{ store.snapshot.exercise.state }}
        </span>
        <span class="rounded bg-slate-800 px-2 py-0.5 text-slate-300">
          {{ store.snapshot.exercise.stage }} · r{{ store.snapshot.files.revision }}
        </span>
        <span
          class="flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px]"
          :class="
            store.sseStatus === 'connected'
              ? 'border-emerald-500/30 bg-emerald-950/30 text-emerald-300'
              : 'border-amber-500/30 bg-amber-950/30 text-amber-300'
          "
        >
          <Wifi
            v-if="store.sseStatus === 'connected'"
            class="h-3 w-3"
          />
          <WifiOff
            v-else
            class="h-3 w-3"
          />
          <span>SSE: {{ store.sseStatus }}</span>
        </span>
      </div>

      <div class="flex items-center gap-2">
        <span
          v-if="actionError || store.saveError"
          class="max-w-xs truncate text-rose-400"
        >{{ actionError || store.saveError }}</span>
        <button
          v-if="store.snapshot.exercise.state === 'READY'"
          :disabled="store.controlStatus !== 'ACQUIRED'"
          class="flex items-center gap-1 rounded-md bg-emerald-600 px-3 py-1.5 font-medium text-white hover:bg-emerald-500 disabled:opacity-40"
          @click="handleStart"
        >
          <Play class="h-3.5 w-3.5" /> 开始演练
        </button>
        <template v-if="store.snapshot.exercise.state === 'ACTIVE'">
          <button
            :disabled="!store.isDirty || store.saving || !canMutate"
            class="flex items-center gap-1 rounded-md border border-slate-700 px-2.5 py-1 text-slate-200 hover:bg-slate-800 disabled:opacity-40"
            @click="handleSaveFile"
          >
            <Save class="h-3.5 w-3.5" /> {{ store.saving ? '保存中' : store.isDirty ? '保存*' : '已保存' }}
          </button>
          <button
            :disabled="!canMutate"
            class="flex items-center gap-1 rounded-md bg-indigo-600 px-3 py-1 font-medium text-white hover:bg-indigo-500 disabled:opacity-40"
            @click="handleRunTests"
          >
            <Play class="h-3.5 w-3.5" /> 运行隐藏测试
          </button>
          <button
            v-if="store.snapshot.exercise.stage === 'BASE'"
            :disabled="!store.snapshot.basePassed || !canMutate"
            title="需先通过 BASE 隐藏测试"
            class="flex items-center gap-1 rounded-md border border-amber-500/40 bg-amber-500/15 px-2.5 py-1 text-amber-200 hover:bg-amber-500/25 disabled:opacity-35"
            @click="handleAdvanceChallenge"
          >
            <Sparkles class="h-3.5 w-3.5" /> 进入 Challenge
          </button>
          <button
            :disabled="!canMutate"
            class="flex items-center gap-1 rounded-md border border-rose-500/40 px-2.5 py-1 text-rose-300 hover:bg-rose-950/50 disabled:opacity-40"
            @click="handleEnd"
          >
            <Square class="h-3 w-3" /> 结束并评测
          </button>
        </template>
      </div>
    </div>

    <div
      v-if="loading"
      class="flex flex-1 items-center justify-center text-sm text-slate-400"
    >
      正在加载工作区快照...
    </div>

    <!-- Main 3-Column IDE Grid -->
    <div
      v-else-if="store.snapshot"
      class="grid min-h-0 flex-1 grid-cols-12"
    >
      <!-- Left Column: Files & Requirements -->
      <div class="col-span-3 flex min-h-0 flex-col border-r border-slate-800 bg-slate-900/40">
        <TabsRoot
          v-model="leftTab"
          class="flex min-h-0 flex-1 flex-col"
        >
          <TabsList class="flex shrink-0 border-b border-slate-800 px-2 pt-1.5 text-xs">
            <TabsTrigger
              value="files"
              class="flex items-center gap-1 rounded-t px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
            >
              <FolderTree class="h-3.5 w-3.5" /> 文件
            </TabsTrigger>
            <TabsTrigger
              value="readme"
              class="flex items-center gap-1 rounded-t px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
            >
              <BookOpen class="h-3.5 w-3.5" /> 题目需求
            </TabsTrigger>
          </TabsList>

          <TabsContent
            value="files"
            class="flex min-h-0 flex-1 flex-col overflow-hidden p-2 text-xs"
          >
            <div class="mb-2 flex items-center justify-between text-slate-400">
              <span>工作区文件 ({{ store.snapshot.files.paths.length }})</span>
              <button
                class="flex items-center gap-1 rounded border border-slate-700 px-1.5 py-0.5 hover:bg-slate-800"
                @click="toggleHistory"
              >
                <History class="h-3 w-3" /> 历史
              </button>
            </div>
            <div
              v-if="showHistory && historyData"
              class="mb-2 max-h-40 space-y-1 overflow-y-auto rounded border border-slate-800 bg-slate-950 p-1.5"
            >
              <div
                v-for="h in historyData.entries"
                :key="h.commitHash"
                class="flex items-center justify-between gap-1 text-[11px]"
              >
                <span class="truncate text-slate-300">{{ h.message }}</span>
                <button
                  v-if="canMutate"
                  class="shrink-0 text-indigo-400 hover:underline"
                  @click="handleRestore(h.commitHash)"
                >
                  回滚
                </button>
              </div>
            </div>
            <div class="flex-1 space-y-0.5 overflow-y-auto">
              <button
                v-for="p in store.snapshot.files.paths"
                :key="p"
                class="flex w-full items-center gap-1.5 rounded px-2 py-1 text-left font-mono text-[11px] transition"
                :class="store.openFilePath === p ? 'bg-indigo-600/25 text-indigo-200' : 'text-slate-300 hover:bg-slate-800'"
                @click="handleOpenFile(p)"
              >
                <FileCode2 class="h-3.5 w-3.5 shrink-0 text-slate-500" />
                <span class="truncate">{{ p }}</span>
              </button>
            </div>
          </TabsContent>

          <TabsContent
            value="readme"
            class="min-h-0 flex-1 overflow-y-auto p-3"
          >
            <MarkdownView :content="store.snapshot.baseReadme" />
            <div
              v-if="store.snapshot.challengeReadme"
              class="mt-6 border-t border-amber-500/30 pt-4"
            >
              <div class="mb-2 inline-flex items-center gap-1 rounded bg-amber-500/15 px-2 py-0.5 text-xs font-semibold text-amber-300">
                <Flag class="h-3.5 w-3.5" /> Challenge 阶段需求
              </div>
              <MarkdownView :content="store.snapshot.challengeReadme" />
            </div>
          </TabsContent>
        </TabsRoot>
      </div>

      <!-- Center Column: Monaco Editor + Bottom Tests / Terminal / Report -->
      <div class="col-span-5 flex min-h-0 flex-col border-r border-slate-800">
        <div class="flex h-8 shrink-0 items-center justify-between border-b border-slate-800 bg-slate-900/60 px-3 text-xs">
          <span class="truncate font-mono text-slate-300">{{ store.openFilePath || '未选择文件' }}</span>
          <span
            v-if="!store.isCurrentFileEditable"
            class="rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-slate-400"
          >只读</span>
        </div>
        <div class="min-h-0 flex-1">
          <MonacoEditor
            v-if="store.openFilePath"
            v-model="store.draftContent"
            :path="store.openFilePath"
            :read-only="!store.isCurrentFileEditable"
            @save="handleSaveFile"
          />
        </div>

        <div class="flex h-64 shrink-0 flex-col border-t border-slate-800">
          <TabsRoot
            v-model="bottomTab"
            class="flex min-h-0 flex-1 flex-col"
          >
            <TabsList class="flex shrink-0 border-b border-slate-800 bg-slate-900/70 px-2 pt-1 text-xs">
              <TabsTrigger
                value="tests"
                class="rounded-t px-3 py-1 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
              >
                隐藏测试 ({{ store.snapshot.recentTests.length }})
              </TabsTrigger>
              <TabsTrigger
                value="terminal"
                class="flex items-center gap-1 rounded-t px-3 py-1 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
              >
                <Terminal class="h-3.5 w-3.5" /> 终端 PTY
              </TabsTrigger>
              <TabsTrigger
                value="report"
                class="rounded-t px-3 py-1 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
              >
                评测报告 {{ store.snapshot.reportState ? `(${store.snapshot.reportState})` : '' }}
              </TabsTrigger>
            </TabsList>

            <TabsContent
              value="tests"
              class="min-h-0 flex-1 overflow-hidden"
            >
              <TestResultsPane
                :runs="store.snapshot.recentTests"
                :live-output="store.liveTestOutput"
              />
            </TabsContent>
            <TabsContent
              value="terminal"
              class="min-h-0 flex-1 overflow-hidden"
            >
              <TerminalPane
                v-if="bottomTab === 'terminal'"
                :exercise-id="exerciseId"
                :control-token="store.controlToken"
                :active="canMutate"
              />
            </TabsContent>
            <TabsContent
              value="report"
              class="min-h-0 flex-1 overflow-y-auto p-3 text-xs"
            >
              <div
                v-if="store.report?.contentMarkdown || store.reportStreamMarkdown || (store.report?.summaryJson && store.report.summaryJson !== '{}')"
                class="space-y-3"
              >
                <ReportSummaryCard :summary-json="store.report?.summaryJson" />
                <MarkdownView
                  v-if="store.report?.contentMarkdown || store.reportStreamMarkdown"
                  :content="store.report?.contentMarkdown || store.reportStreamMarkdown"
                  :streaming="Boolean(store.reportStreamMarkdown)"
                />
              </div>
              <div
                v-else
                class="flex h-full flex-col items-center justify-center gap-2 text-slate-400"
              >
                <span>{{ store.snapshot.exercise.state === 'ENDED' ? `报告状态：${store.snapshot.reportState ?? '等待生成'}` : '结束演练后将通过 Redis Streams 异步生成 Markdown 评测报告' }}</span>
                <button
                  v-if="store.snapshot.exercise.state === 'ENDED'"
                  :disabled="store.controlStatus !== 'ACQUIRED'"
                  class="flex items-center gap-1 rounded border border-slate-700 px-3 py-1 text-slate-200 hover:bg-slate-800 disabled:opacity-40"
                  @click="handleRetryReport"
                >
                  <RefreshCw class="h-3.5 w-3.5" /> 重新生成报告
                </button>
              </div>
            </TabsContent>
          </TabsRoot>
        </div>
      </div>

      <!-- Right Column: Unified Copilot / BTW / Interviewer -->
      <div class="col-span-4 flex min-h-0 flex-col bg-slate-900/30">
        <TabsRoot
          v-model="rightTab"
          class="flex min-h-0 flex-1 flex-col"
        >
          <TabsList class="flex shrink-0 border-b border-slate-800 px-2 pt-1.5 text-xs">
            <TabsTrigger
              value="copilot"
              class="rounded-t px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
            >
              Copilot Agent
            </TabsTrigger>
            <TabsTrigger
              value="btw"
              class="rounded-t px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
            >
              BTW 旁路
            </TabsTrigger>
            <TabsTrigger
              value="interviewer"
              class="rounded-t px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
            >
              AI 面试官
            </TabsTrigger>
          </TabsList>

          <TabsContent
            value="copilot"
            class="flex min-h-0 flex-1 flex-col overflow-hidden"
          >
            <div class="flex shrink-0 flex-wrap items-center gap-1.5 border-b border-slate-800 bg-slate-900/50 px-2.5 py-1.5 text-[11px]">
              <select
                :value="store.activeConversationId"
                aria-label="Copilot 会话"
                class="rounded border border-slate-700 bg-slate-950 px-1.5 py-0.5 text-slate-200"
                @change="(e) => handleSelectConversation((e.target as HTMLSelectElement).value)"
              >
                <option
                  v-for="c in conversations"
                  :key="c.id"
                  :value="c.id"
                >
                  {{ c.title }}
                </option>
              </select>
              <button
                :disabled="store.controlStatus !== 'ACQUIRED'"
                class="rounded border border-slate-700 px-1.5 py-0.5 text-slate-300 hover:bg-slate-800 disabled:opacity-40"
                @click="handleNewConversation"
              >
                + 新会话
              </button>
              <select
                :value="store.snapshot.exercise.selectedModelId ?? ''"
                :disabled="store.controlStatus !== 'ACQUIRED'"
                aria-label="Copilot 模型"
                class="max-w-[130px] rounded border border-slate-700 bg-slate-950 px-1.5 py-0.5 text-slate-200 disabled:opacity-40"
                @change="(e) => handleSettingsChange((e.target as HTMLSelectElement).value || null, store.snapshot!.exercise.approvalMode)"
              >
                <option value="">
                  默认个人模型
                </option>
                <option
                  v-for="m in personalModels"
                  :key="m.id"
                  :value="m.id"
                >
                  {{ m.name }}
                </option>
              </select>
              <select
                :value="store.snapshot.exercise.approvalMode"
                :disabled="store.controlStatus !== 'ACQUIRED'"
                aria-label="Copilot 审批模式"
                class="rounded border border-slate-700 bg-slate-950 px-1.5 py-0.5 text-slate-200 disabled:opacity-40"
                @change="(e) => handleSettingsChange(store.snapshot!.exercise.selectedModelId, (e.target as HTMLSelectElement).value as 'AUTO' | 'ASK')"
              >
                <option value="AUTO">
                  AUTO 自动执行
                </option>
                <option value="ASK">
                  ASK 修改/命令审批
                </option>
              </select>
            </div>
            <div class="min-h-0 flex-1 overflow-hidden">
              <ChatThread
                :items="copilotChatItems"
                :streaming-text="store.copilotStreamText"
                :streaming-thinking="store.copilotStreamThinking"
                :running="isCopilotRunning"
                :disabled="!canMutate"
                allow-steer
                :followups="store.copilotDetail?.followups ?? []"
                :pending-approval="store.pendingApproval"
                placeholder="让 Copilot 读代码、编辑、跑单测、调用 Subagent 或 Skills..."
                @send="handleCopilotSend"
                @steer="handleCopilotSteer"
                @followup="handleCopilotFollowup"
                @cancel-followup="handleCancelFollowup"
                @stop="handleCopilotStop"
                @approve="(id) => handleApproval(id, true)"
                @reject="(id, reason) => handleApproval(id, false, reason)"
              />
            </div>
          </TabsContent>

          <TabsContent
            value="btw"
            class="flex min-h-0 flex-1 flex-col overflow-hidden"
          >
            <div
              v-if="store.btwError"
              role="alert"
              class="m-2 shrink-0 rounded border border-rose-500/40 bg-rose-950/40 px-2.5 py-1.5 text-[11px] text-rose-200"
            >
              BTW 旁路失败：{{ store.btwError }}
            </div>
            <div class="min-h-0 flex-1 overflow-hidden">
              <ChatThread
                :items="btwChatItems"
                :streaming-text="store.btwStreamText"
                :streaming-thinking="store.btwStreamThinking"
                :disabled="store.controlStatus !== 'ACQUIRED'"
                allow-bring-back
                placeholder="并行旁路提问（只读，不打断也不污染主会话上下文）..."
                @send="handleAskBtw"
                @bring-back="handleBringBack"
              />
            </div>
          </TabsContent>

          <TabsContent
            value="interviewer"
            class="flex min-h-0 flex-1 flex-col overflow-hidden"
          >
            <div class="flex shrink-0 items-center gap-2 border-b border-slate-800 bg-slate-900/50 px-2.5 py-1.5 text-[11px]">
              <label
                for="interviewer-mode-select"
                class="sr-only"
              >
                面试官模式
              </label>
              <select
                id="interviewer-mode-select"
                v-model="interviewerMode"
                aria-label="面试官模式"
                class="rounded border border-slate-700 bg-slate-950 px-2 py-0.5 text-slate-200"
              >
                <option value="CLARIFY">
                  需求澄清 (CLARIFY)
                </option>
                <option value="HINT">
                  分级提示 (HINT)
                </option>
                <option value="DEFENSE">
                  技术追问 (DEFENSE)
                </option>
              </select>
              <label
                v-if="interviewerMode === 'HINT'"
                for="interviewer-hint-level-select"
                class="sr-only"
              >
                提示等级
              </label>
              <select
                v-if="interviewerMode === 'HINT'"
                id="interviewer-hint-level-select"
                v-model.number="hintLevel"
                aria-label="提示等级"
                class="rounded border border-slate-700 bg-slate-950 px-2 py-0.5 text-slate-200"
              >
                <option :value="1">
                  Level 1 方向
                </option>
                <option :value="2">
                  Level 2 边界
                </option>
                <option :value="3">
                  Level 3 思路
                </option>
              </select>
            </div>
            <div class="min-h-0 flex-1 overflow-hidden">
              <ChatThread
                :items="interviewerChatItems"
                :streaming-text="store.interviewerStreamText"
                :disabled="store.controlStatus !== 'ACQUIRED'"
                placeholder="向平台 AI 面试官提问..."
                @send="handleAskInterviewer"
              />
            </div>
          </TabsContent>
        </TabsRoot>
      </div>
    </div>
  </div>
</template>
