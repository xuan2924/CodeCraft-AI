import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
import { ApiError, exerciseApi } from '@/lib/api';
import type {
  BtwMessage,
  CopilotConversationDetail,
  CopilotFollowup,
  CopilotMessage,
  CopilotTask,
  EvaluationReport,
  ExerciseSnapshot,
  InterviewerMessage,
  PendingApproval,
  TestRunItem,
} from '@/lib/types';
import type { SseStatus } from '@/lib/sse';

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isString(value: unknown): value is string {
  return typeof value === 'string';
}

function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value);
}

function isStringArray(value: unknown): value is string[] {
  return Array.isArray(value) && value.every(isString);
}

function isStringRecord(value: unknown): value is Record<string, string> {
  return isRecord(value) && Object.values(value).every(isString);
}

function isTestRunItem(value: unknown): value is TestRunItem {
  return (
    isRecord(value) &&
    isString(value.id) &&
    (value.target === 'BASE' || value.target === 'CHALLENGE') &&
    isString(value.state) &&
    isFiniteNumber(value.revision)
  );
}

function isCopilotMessage(value: unknown): value is CopilotMessage {
  return (
    isRecord(value) &&
    isString(value.id) &&
    isString(value.conversationId) &&
    (value.role === 'USER' || value.role === 'ASSISTANT' || value.role === 'TOOL' || value.role === 'SYSTEM') &&
    isString(value.content)
  );
}

function isCopilotTask(value: unknown): value is CopilotTask {
  return (
    isRecord(value) &&
    isString(value.id) &&
    isString(value.conversationId) &&
    (value.kind === 'MAIN' || value.kind === 'SUBAGENT') &&
    isString(value.state)
  );
}

function isPendingApproval(value: unknown): value is PendingApproval {
  return (
    isRecord(value) &&
    isString(value.approvalId) &&
    isString(value.conversationId) &&
    isString(value.taskId) &&
    isString(value.toolName) &&
    isRecord(value.args)
  );
}

function isCopilotFollowup(value: unknown): value is CopilotFollowup {
  return (
    isRecord(value) &&
    isString(value.id) &&
    isString(value.conversationId) &&
    isString(value.prompt) &&
    isString(value.state)
  );
}

function isBtwMessage(value: unknown): value is BtwMessage {
  return (
    isRecord(value) &&
    isString(value.id) &&
    isString(value.conversationId) &&
    (value.role === 'USER' || value.role === 'ASSISTANT') &&
    isString(value.content)
  );
}

function isInterviewerMessage(value: unknown): value is InterviewerMessage {
  return (
    isRecord(value) &&
    isString(value.id) &&
    (value.mode === 'CLARIFY' || value.mode === 'HINT' || value.mode === 'DEFENSE') &&
    (value.role === 'USER' || value.role === 'ASSISTANT') &&
    isString(value.content)
  );
}

function isEvaluationReport(value: unknown): value is EvaluationReport {
  return (
    isRecord(value) &&
    isString(value.exerciseId) &&
    isString(value.state) &&
    isString(value.contentMarkdown) &&
    isString(value.summaryJson)
  );
}

export const useWorkspaceStore = defineStore('workspace', () => {
  const exerciseId = ref<string | null>(null);
  const snapshot = ref<ExerciseSnapshot | null>(null);
  const sseStatus = ref<SseStatus>('closed');

  // Multi-tab exclusive control state
  const controlToken = ref<string>('');
  const controlStatus = ref<'ACQUIRED' | 'HELD' | 'STALE'>('HELD');
  const controlGeneration = ref<number>(0);

  // Active editor buffer (baseContent = last committed snapshot; draftContent = live user buffer)
  const openFilePath = ref<string>('');
  const baseContent = ref<string>('');
  const draftContent = ref<string>('');
  const fileRevision = ref<number>(0);
  const saving = ref<boolean>(false);
  const saveError = ref<string>('');

  // Live Copilot / BTW / Interviewer / Report streaming state
  const activeConversationId = ref<string>('');
  const copilotDetail = ref<CopilotConversationDetail | null>(null);
  const copilotStreamText = ref<string>('');
  const copilotStreamThinking = ref<string>('');
  const pendingApproval = ref<PendingApproval | null>(null);

  const btwStreamText = ref<string>('');
  const btwStreamThinking = ref<string>('');
  const btwRequestId = ref<string>('');
  const btwError = ref<string>('');

  const interviewerMessages = ref<InterviewerMessage[]>([]);
  const interviewerStreamText = ref<string>('');

  const report = ref<EvaluationReport | null>(null);
  const reportStreamMarkdown = ref<string>('');

  const liveTestOutput = ref<string>('');

  const isDirty = computed(() => openFilePath.value !== '' && draftContent.value !== baseContent.value);

  const isCurrentFileEditable = computed(() => {
    if (!openFilePath.value || !snapshot.value) return false;
    if (snapshot.value.exercise.state !== 'ACTIVE') return false;
    if (controlStatus.value !== 'ACQUIRED') return false;
    return snapshot.value.editableRoots.some(
      (root) => openFilePath.value === root || openFilePath.value.startsWith(`${root}/`),
    );
  });

  let openRequestSeq = 0;
  let inFlightSave: Promise<boolean> | null = null;

  function reset(id: string) {
    exerciseId.value = id;
    openRequestSeq++;
    // Purge any legacy persisted control token from older builds; tokens stay memory-only.
    sessionStorage.removeItem(`cc_ctrl_${id}`);
    snapshot.value = null;
    openFilePath.value = '';
    baseContent.value = '';
    draftContent.value = '';
    fileRevision.value = 0;
    saving.value = false;
    saveError.value = '';
    activeConversationId.value = '';
    copilotDetail.value = null;
    copilotStreamText.value = '';
    copilotStreamThinking.value = '';
    pendingApproval.value = null;
    btwStreamText.value = '';
    btwStreamThinking.value = '';
    btwRequestId.value = '';
    btwError.value = '';
    interviewerMessages.value = [];
    interviewerStreamText.value = '';
    report.value = null;
    reportStreamMarkdown.value = '';
    liveTestOutput.value = '';
    // Control tokens are deliberately memory-only: never persisted to sessionStorage/localStorage.
    controlToken.value = '';
  }

  function handleWriteError(err: unknown, fallback: string): string {
    if (err instanceof ApiError && err.code === 'STALE_CONTROL') {
      controlStatus.value = 'STALE';
      return '当前标签页控制权已过期，请点击上方「接管控制权」后重试';
    }
    return err instanceof Error ? err.message : fallback;
  }

  async function acquireControl() {
    if (!exerciseId.value) return;
    const lease = await exerciseApi.acquireControl(exerciseId.value, controlToken.value || null);
    controlStatus.value = lease.status;
    controlGeneration.value = lease.generation;
    if (lease.status === 'ACQUIRED' && lease.token) {
      controlToken.value = lease.token;
    }
  }

  async function takeoverControl() {
    if (!exerciseId.value) return;
    try {
      const lease = await exerciseApi.takeoverControl(exerciseId.value, controlGeneration.value);
      controlStatus.value = 'ACQUIRED';
      controlGeneration.value = lease.generation;
      controlToken.value = lease.token;
      saveError.value = '';
    } catch (err) {
      if (err instanceof ApiError && err.code === 'CONTROL_HELD') {
        await acquireControl();
        throw new Error('控制权已被其他标签页抢占，状态已刷新，请再次点击「接管控制权」', { cause: err });
      }
      throw err;
    }
  }

  async function openFile(path: string, signal?: AbortSignal) {
    const id = exerciseId.value;
    if (!id) return;
    const seq = ++openRequestSeq;
    const data = await exerciseApi.readFile(id, path, signal);
    // Ignore responses that lost the race to a newer openFile call or an exercise reset.
    if (seq !== openRequestSeq || exerciseId.value !== id) return;
    openFilePath.value = data.path;
    baseContent.value = data.content;
    draftContent.value = data.content;
    fileRevision.value = data.revision;
    saveError.value = '';
  }

  /**
   * Preserves in-flight typing: baseContent is updated to `submitted`, NOT clobbering `draftContent`
   * if the user typed more characters while the network save was in flight.
   */
  async function performSave(id: string): Promise<boolean> {
    const path = openFilePath.value;
    const submitted = draftContent.value;
    const rev = snapshot.value?.files.revision ?? fileRevision.value;
    saving.value = true;
    saveError.value = '';
    try {
      const tree = await exerciseApi.saveFile(id, controlToken.value, path, submitted, rev);
      if (openFilePath.value === path) {
        baseContent.value = submitted;
        fileRevision.value = tree.revision;
      }
      if (snapshot.value) {
        snapshot.value = {
          ...snapshot.value,
          exercise: { ...snapshot.value.exercise, revision: tree.revision },
          files: tree,
        };
      }
      return true;
    } catch (err) {
      saveError.value = handleWriteError(err, '保存失败');
      return false;
    }
  }

  async function saveCurrentFile(): Promise<boolean> {
    if (!exerciseId.value || !openFilePath.value) return true;
    // Coalesce concurrent callers onto the in-flight save, then re-save any edits typed meanwhile.
    while (inFlightSave) {
      const previous = await inFlightSave;
      if (!isDirty.value) return previous;
    }
    const id = exerciseId.value;
    if (!id || !openFilePath.value) return true;
    if (!isDirty.value) return true;
    if (controlStatus.value !== 'ACQUIRED') {
      saveError.value = '当前标签页未持有控制权，请点击接管控制权';
      return false;
    }
    const run = performSave(id);
    inFlightSave = run;
    try {
      return await run;
    } finally {
      if (inFlightSave === run) {
        inFlightSave = null;
        saving.value = false;
      }
    }
  }

  async function ensureSaved(): Promise<boolean> {
    if (!isDirty.value && !inFlightSave) return true;
    return saveCurrentFile();
  }

  function applySseEvent(type: string, raw: unknown) {
    const data = isRecord(raw) ? raw : {};
    switch (type) {
      case 'exercise_state': {
        if (snapshot.value) {
          const nextState = data.state;
          const nextStage = data.stage;
          snapshot.value = {
            ...snapshot.value,
            exercise: {
              ...snapshot.value.exercise,
              state:
                nextState === 'READY' || nextState === 'ACTIVE' || nextState === 'ENDED'
                  ? nextState
                  : snapshot.value.exercise.state,
              stage:
                nextStage === 'BASE' || nextStage === 'CHALLENGE'
                  ? nextStage
                  : snapshot.value.exercise.stage,
            },
            reportState: isString(data.reportState) ? data.reportState : snapshot.value.reportState,
          };
        }
        break;
      }
      case 'control_changed': {
        const gen = isFiniteNumber(data.generation) ? data.generation : 0;
        if (gen > controlGeneration.value) {
          controlStatus.value = 'STALE';
          controlGeneration.value = gen;
        }
        break;
      }
      case 'workspace_updated': {
        if (!isFiniteNumber(data.revision)) break;
        const rev = data.revision;
        if (snapshot.value) {
          snapshot.value = {
            ...snapshot.value,
            exercise: { ...snapshot.value.exercise, revision: rev },
            files: {
              ...snapshot.value.files,
              revision: rev,
              paths: isStringArray(data.paths) ? data.paths : snapshot.value.files.paths,
              hashes: isStringRecord(data.hashes) ? data.hashes : snapshot.value.files.hashes,
            },
          };
        }
        // Reload open file only if no unsaved local edits
        if (
          isStringArray(data.paths) &&
          openFilePath.value &&
          !isDirty.value &&
          data.paths.includes(openFilePath.value)
        ) {
          void openFile(openFilePath.value).catch(() => undefined);
        }
        break;
      }
      case 'test_started': {
        liveTestOutput.value = '';
        break;
      }
      case 'test_output': {
        if (isString(data.chunk)) liveTestOutput.value += data.chunk;
        break;
      }
      case 'test_finished': {
        if (!isTestRunItem(raw)) break;
        const item = raw;
        if (snapshot.value) {
          const filtered = snapshot.value.recentTests.filter((t) => t.id !== item.id);
          const basePassed = snapshot.value.basePassed || (item.target === 'BASE' && item.state === 'PASSED');
          snapshot.value = {
            ...snapshot.value,
            basePassed,
            recentTests: [item, ...filtered].slice(0, 20),
          };
        }
        break;
      }
      case 'copilot_delta': {
        if (data.conversationId === activeConversationId.value && isString(data.delta)) {
          copilotStreamText.value += data.delta;
        }
        break;
      }
      case 'copilot_thinking': {
        if (data.conversationId === activeConversationId.value && isString(data.delta)) {
          copilotStreamThinking.value += data.delta;
        }
        break;
      }
      case 'copilot_message': {
        if (!isCopilotMessage(raw)) break;
        const msg = raw;
        if (copilotDetail.value && msg.conversationId === activeConversationId.value) {
          if (msg.role === 'ASSISTANT') {
            copilotStreamText.value = '';
            copilotStreamThinking.value = '';
          }
          if (!copilotDetail.value.messages.some((m) => m.id === msg.id)) {
            copilotDetail.value = {
              ...copilotDetail.value,
              messages: [...copilotDetail.value.messages, msg],
            };
          }
        }
        break;
      }
      case 'copilot_task': {
        if (!isCopilotTask(raw)) break;
        const task = raw;
        if (copilotDetail.value && task.conversationId === activeConversationId.value) {
          const rest = copilotDetail.value.tasks.filter((t) => t.id !== task.id);
          copilotDetail.value = { ...copilotDetail.value, tasks: [task, ...rest] };
          if (task.state !== 'WAITING_APPROVAL' && pendingApproval.value?.taskId === task.id) {
            pendingApproval.value = null;
          }
        }
        break;
      }
      case 'copilot_approval_required': {
        if (isPendingApproval(raw)) pendingApproval.value = raw;
        break;
      }
      case 'copilot_followup_queued': {
        if (!isCopilotFollowup(raw)) break;
        const f = raw;
        if (copilotDetail.value && f.conversationId === activeConversationId.value) {
          copilotDetail.value = {
            ...copilotDetail.value,
            followups: [...copilotDetail.value.followups.filter((x) => x.id !== f.id), f],
          };
        }
        break;
      }
      case 'copilot_followup_dispatched':
      case 'copilot_followup_cancelled': {
        const fid = isString(data.followupId) ? data.followupId : isString(data.id) ? data.id : '';
        if (copilotDetail.value && fid) {
          copilotDetail.value = {
            ...copilotDetail.value,
            followups: copilotDetail.value.followups.filter((x) => x.id !== fid),
          };
        }
        break;
      }
      case 'copilot_btw_message':
      case 'copilot_btw_done': {
        if (!isBtwMessage(raw)) break;
        const btw = raw;
        if (btw.conversationId === activeConversationId.value) {
          if (type === 'copilot_btw_done') {
            btwStreamText.value = '';
            btwStreamThinking.value = '';
            btwRequestId.value = '';
            btwError.value = '';
          } else if (btw.role === 'USER') {
            // Delta events carry this request id; only correlate replies from the active side question.
            btwRequestId.value = btw.id;
            btwError.value = '';
          }
        }
        if (copilotDetail.value && btw.conversationId === activeConversationId.value) {
          if (!copilotDetail.value.btwMessages.some((m) => m.id === btw.id)) {
            copilotDetail.value = {
              ...copilotDetail.value,
              btwMessages: [...copilotDetail.value.btwMessages, btw],
            };
          }
        }
        break;
      }
      case 'copilot_btw_delta': {
        const requestId = isString(data.requestId) ? data.requestId : '';
        if (
          data.conversationId === activeConversationId.value &&
          isString(data.delta) &&
          (!btwRequestId.value || !requestId || requestId === btwRequestId.value)
        ) {
          btwStreamText.value += data.delta;
        }
        break;
      }
      case 'copilot_btw_thinking': {
        const requestId = isString(data.requestId) ? data.requestId : '';
        if (
          data.conversationId === activeConversationId.value &&
          isString(data.delta) &&
          (!btwRequestId.value || !requestId || requestId === btwRequestId.value)
        ) {
          btwStreamThinking.value += data.delta;
        }
        break;
      }
      case 'copilot_btw_error': {
        if (data.conversationId !== activeConversationId.value) break;
        btwStreamText.value = '';
        btwStreamThinking.value = '';
        btwRequestId.value = '';
        btwError.value = isString(data.error) ? data.error : 'BTW 提问失败';
        break;
      }
      case 'interviewer_message':
      case 'interviewer_done': {
        if (!isInterviewerMessage(raw)) break;
        const im = raw;
        if (type === 'interviewer_done') {
          interviewerStreamText.value = '';
        }
        if (!interviewerMessages.value.some((m) => m.id === im.id)) {
          interviewerMessages.value = [...interviewerMessages.value, im];
        }
        break;
      }
      case 'interviewer_delta': {
        if (isString(data.delta)) interviewerStreamText.value += data.delta;
        break;
      }
      case 'report_state': {
        if (!isString(data.state)) break;
        const st = data.state;
        if (st === 'RUNNING') reportStreamMarkdown.value = '';
        if (snapshot.value) {
          snapshot.value = { ...snapshot.value, reportState: st };
        }
        break;
      }
      case 'report_delta': {
        if (isString(data.delta)) reportStreamMarkdown.value += data.delta;
        break;
      }
      case 'report_ready': {
        if (!isEvaluationReport(raw)) break;
        report.value = raw;
        reportStreamMarkdown.value = '';
        if (snapshot.value) {
          snapshot.value = { ...snapshot.value, reportState: 'READY' };
        }
        break;
      }
      default:
        break;
    }
  }

  return {
    exerciseId,
    snapshot,
    sseStatus,
    controlToken,
    controlStatus,
    controlGeneration,
    openFilePath,
    baseContent,
    draftContent,
    fileRevision,
    saving,
    saveError,
    isDirty,
    isCurrentFileEditable,
    activeConversationId,
    copilotDetail,
    copilotStreamText,
    copilotStreamThinking,
    pendingApproval,
    btwStreamText,
    btwStreamThinking,
    btwRequestId,
    btwError,
    interviewerMessages,
    interviewerStreamText,
    report,
    reportStreamMarkdown,
    liveTestOutput,
    reset,
    handleWriteError,
    acquireControl,
    takeoverControl,
    openFile,
    saveCurrentFile,
    ensureSaved,
    applySseEvent,
  };
});
