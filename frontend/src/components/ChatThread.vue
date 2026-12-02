<script setup lang="ts">
import { Bot, Check, CornerDownLeft, OctagonX, ShieldAlert, User, Wrench, X } from '@lucide/vue';
import { nextTick, onBeforeUnmount, ref, watch } from 'vue';
import MarkdownView from './MarkdownView.vue';
import type { CopilotFollowup, PendingApproval, ToolCallItem } from '@/lib/types';

export interface UnifiedChatItem {
  id: string;
  role: 'USER' | 'ASSISTANT' | 'TOOL' | 'SYSTEM';
  content: string;
  thinking?: string | null;
  toolCalls?: ToolCallItem[];
  toolName?: string | null;
  badge?: string | null;
}

const props = defineProps<{
  items: UnifiedChatItem[];
  streamingText?: string;
  streamingThinking?: string;
  running?: boolean;
  disabled?: boolean;
  placeholder?: string;
  allowSteer?: boolean;
  allowBringBack?: boolean;
  followups?: CopilotFollowup[];
  pendingApproval?: PendingApproval | null;
}>();

const emit = defineEmits<{
  send: [prompt: string];
  steer: [prompt: string];
  followup: [prompt: string];
  cancelFollowup: [id: string];
  stop: [];
  approve: [approvalId: string];
  reject: [approvalId: string, reason: string];
  bringBack: [content: string];
}>();

const input = ref('');
const rejectReason = ref('');
const scrollEl = ref<HTMLDivElement | null>(null);
let scrollFrame: number | null = null;

function scheduleScroll() {
  if (scrollFrame !== null) return;
  scrollFrame = window.requestAnimationFrame(() => {
    scrollFrame = null;
    if (scrollEl.value) {
      scrollEl.value.scrollTop = scrollEl.value.scrollHeight;
    }
  });
}

watch(
  () => [props.items.length, props.streamingText?.length ?? 0],
  async () => {
    await nextTick();
    scheduleScroll();
  },
);

onBeforeUnmount(() => {
  if (scrollFrame !== null) {
    window.cancelAnimationFrame(scrollFrame);
    scrollFrame = null;
  }
});

function submitPrimary() {
  const val = input.value.trim();
  if (!val || props.disabled) return;
  input.value = '';
  if (props.running && props.allowSteer) {
    emit('steer', val);
  } else {
    emit('send', val);
  }
}

function submitFollowup() {
  const val = input.value.trim();
  if (!val || props.disabled) return;
  input.value = '';
  emit('followup', val);
}

function approvePending() {
  if (!props.pendingApproval) return;
  rejectReason.value = '';
  emit('approve', props.pendingApproval.approvalId);
}

function rejectPending() {
  if (!props.pendingApproval) return;
  const reason = rejectReason.value.trim();
  rejectReason.value = '';
  emit('reject', props.pendingApproval.approvalId, reason);
}
</script>

<template>
  <div class="flex h-full flex-col overflow-hidden">
    <div
      ref="scrollEl"
      class="min-h-0 flex-1 space-y-3 overflow-y-auto p-3"
    >
      <div
        v-for="item in items"
        :key="item.id"
        v-memo="[item.id, item.content, item.thinking, item.badge, item.toolCalls, item.toolName]"
        class="rounded-lg border p-2.5 text-sm"
        :class="
          item.role === 'USER'
            ? 'ml-6 border-indigo-500/30 bg-indigo-950/30'
            : item.role === 'TOOL'
              ? 'border-slate-800 bg-slate-900/60 font-mono text-xs'
              : 'mr-2 border-slate-800 bg-slate-900/90'
        "
      >
        <div class="mb-1 flex items-center gap-1.5 text-[11px] font-medium text-slate-400">
          <User
            v-if="item.role === 'USER'"
            class="h-3.5 w-3.5 text-indigo-400"
          />
          <Wrench
            v-else-if="item.role === 'TOOL'"
            class="h-3.5 w-3.5 text-amber-400"
          />
          <Bot
            v-else
            class="h-3.5 w-3.5 text-emerald-400"
          />
          <span>{{ item.role === 'TOOL' ? `Tool: ${item.toolName ?? 'call'}` : item.role }}</span>
          <span
            v-if="item.badge"
            class="rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-slate-300"
          >{{ item.badge }}</span>
        </div>

        <details
          v-if="item.thinking"
          class="mb-2 rounded border border-slate-800 bg-slate-950/60 px-2 py-1 text-xs text-slate-400"
        >
          <summary class="cursor-pointer select-none text-slate-400 hover:text-slate-200">
            思考过程 ({{ item.thinking.length }} chars)
          </summary>
          <pre class="mt-1 whitespace-pre-wrap font-mono text-[11px] text-slate-400">{{ item.thinking }}</pre>
        </details>

        <pre
          v-if="item.role === 'TOOL'"
          class="max-h-36 overflow-auto whitespace-pre-wrap text-[11px] text-slate-300"
        >{{ item.content }}</pre>
        <MarkdownView
          v-else-if="item.content"
          :content="item.content"
        />

        <button
          v-if="allowBringBack && item.role === 'ASSISTANT' && item.content"
          type="button"
          :disabled="disabled"
          :aria-label="`将 BTW 回复带回主线：${item.content.slice(0, 100)}`"
          class="mt-2 rounded border border-emerald-500/40 bg-emerald-950/30 px-2 py-1 text-[11px] text-emerald-200 hover:bg-emerald-900/40 disabled:opacity-40"
          @click="emit('bringBack', item.content)"
        >
          带回主线
        </button>

        <div
          v-if="item.toolCalls && item.toolCalls.length > 0"
          class="mt-2 space-y-1"
        >
          <div
            v-for="tc in item.toolCalls"
            :key="tc.id"
            class="rounded border border-amber-500/20 bg-amber-950/20 px-2 py-1 font-mono text-[11px] text-amber-200"
          >
            ⚡ {{ tc.name }}({{ tc.arguments.slice(0, 140) }}{{ tc.arguments.length > 140 ? '...' : '' }})
          </div>
        </div>
      </div>

      <!-- Streaming bubble -->
      <div
        v-if="streamingText || streamingThinking"
        class="mr-2 rounded-lg border border-emerald-500/30 bg-slate-900 p-2.5"
      >
        <div class="mb-1 flex items-center gap-1.5 text-[11px] text-emerald-400">
          <Bot class="h-3.5 w-3.5 animate-pulse" />
          <span>流式输出中...</span>
        </div>
        <pre
          v-if="streamingThinking"
          class="mb-2 max-h-24 overflow-auto rounded bg-slate-950/70 p-1.5 font-mono text-[11px] text-slate-400 whitespace-pre-wrap"
        >{{ streamingThinking }}</pre>
        <MarkdownView
          v-if="streamingText"
          :content="streamingText"
          streaming
        />
      </div>

      <!-- Pending ASK-mode Approval Card -->
      <div
        v-if="pendingApproval"
        class="rounded-lg border border-amber-500/50 bg-amber-950/30 p-3 text-xs"
      >
        <div class="flex items-center gap-1.5 font-semibold text-amber-300">
          <ShieldAlert class="h-4 w-4" />
          <span>需要审批：{{ pendingApproval.toolName }}</span>
        </div>
        <pre class="mt-1.5 max-h-32 overflow-auto rounded bg-slate-950/80 p-2 font-mono text-[11px] text-slate-200">{{ JSON.stringify(pendingApproval.args, null, 2) }}</pre>
        <label
          class="mt-2 block text-[11px] text-amber-200/80"
          for="approval-reject-reason"
        >拒绝理由（可选，将完整反馈给模型）</label>
        <input
          id="approval-reject-reason"
          v-model="rejectReason"
          type="text"
          placeholder="例如：这是遗留文件，请改用新增方法"
          class="mt-1 w-full rounded border border-amber-500/30 bg-slate-950 px-2 py-1 text-[11px] text-slate-100 placeholder-slate-500 focus:border-amber-400 focus:outline-none"
        >
        <div class="mt-2 flex gap-2">
          <button
            class="flex items-center gap-1 rounded bg-emerald-600 px-2.5 py-1 font-medium text-white hover:bg-emerald-500"
            @click="approvePending"
          >
            <Check class="h-3.5 w-3.5" /> 批准执行
          </button>
          <button
            class="flex items-center gap-1 rounded bg-rose-600 px-2.5 py-1 font-medium text-white hover:bg-rose-500"
            @click="rejectPending"
          >
            <X class="h-3.5 w-3.5" /> 拒绝
          </button>
        </div>
      </div>
    </div>

    <!-- Queued Follow-ups -->
    <div
      v-if="followups && followups.length > 0"
      class="border-t border-slate-800 bg-slate-900/60 px-3 py-1.5 text-xs space-y-1"
    >
      <div class="text-[11px] font-medium text-slate-400">
        待自动续发 Follow-up ({{ followups.length }})
      </div>
      <div
        v-for="f in followups"
        :key="f.id"
        class="flex items-center justify-between rounded bg-slate-800/80 px-2 py-1 text-slate-200"
      >
        <span class="truncate">{{ f.prompt }}</span>
        <button
          class="ml-2 text-slate-400 hover:text-rose-400"
          :aria-label="`取消跟进：${f.prompt}`"
          @click="emit('cancelFollowup', f.id)"
        >
          <X class="h-3.5 w-3.5" />
        </button>
      </div>
    </div>

    <!-- Composer -->
    <div class="border-t border-slate-800 bg-slate-900/90 p-2.5">
      <textarea
        v-model="input"
        rows="2"
        :disabled="disabled"
        :aria-label="placeholder ?? '输入指令（Ctrl+Enter 发送）...'"
        :placeholder="placeholder ?? '输入指令（Ctrl+Enter 发送）...'"
        class="w-full resize-none rounded-lg border border-slate-700 bg-slate-950 p-2 text-xs text-slate-100 placeholder-slate-500 focus:border-indigo-500 focus:outline-none disabled:opacity-50"
        @keydown.ctrl.enter.prevent="submitPrimary"
        @keydown.meta.enter.prevent="submitPrimary"
      />
      <div class="mt-1.5 flex items-center justify-between gap-2">
        <div class="flex items-center gap-1.5">
          <button
            v-if="running && allowSteer"
            class="flex items-center gap-1 rounded-md border border-rose-500/40 bg-rose-950/40 px-2 py-1 text-xs text-rose-300 hover:bg-rose-900/50"
            @click="emit('stop')"
          >
            <OctagonX class="h-3.5 w-3.5" /> 停止
          </button>
          <button
            v-if="running && allowSteer"
            :disabled="!input.trim() || disabled"
            class="rounded-md border border-slate-700 px-2 py-1 text-xs text-slate-300 hover:bg-slate-800 disabled:opacity-40"
            @click="submitFollowup"
          >
            加入 Follow-up
          </button>
        </div>
        <button
          :disabled="!input.trim() || disabled"
          class="flex items-center gap-1 rounded-md bg-indigo-600 px-3 py-1 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-40"
          @click="submitPrimary"
        >
          <CornerDownLeft class="h-3.5 w-3.5" />
          <span>{{ running && allowSteer ? 'Steer 纠偏' : '发送' }}</span>
        </button>
      </div>
    </div>
  </div>
</template>
