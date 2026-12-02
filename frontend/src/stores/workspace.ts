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

  function reset(id: string) {
    exerciseId.value = id;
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
    interviewerMessages.value = [];
    interviewerStreamText.value = '';
    report.value = null;
    reportStreamMarkdown.value = '';
    liveTestOutput.value = '';
    controlToken.value = sessionStorage.getItem(`cc_ctrl_${id}`) ?? '';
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
      sessionStorage.setItem(`cc_ctrl_${exerciseId.value}`, lease.token);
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
      sessionStorage.setItem(`cc_ctrl_${exerciseId.value}`, lease.token);
    } catch (err) {
      if (err instanceof ApiError && err.code === 'CONTROL_HELD') {
        await acquireControl();
        throw new Error('控制权已被其他标签页抢占，状态已刷新，请再次点击「接管控制权」', { cause: err });
      }
      throw err;
    }
  }

  async function openFile(path: string) {
    if (!exerciseId.value) return;
    const data = await exerciseApi.readFile(exerciseId.value, path);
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
  async function saveCurrentFile(): Promise<boolean> {
    if (!exerciseId.value || !openFilePath.value || !isDirty.value) return true;
    if (controlStatus.value !== 'ACQUIRED') {
      saveError.value = '当前标签页未持有控制权，请点击接管控制权';
      return false;
    }
    saving.value = true;
    saveError.value = '';
    const path = openFilePath.value;
    const submitted = draftContent.value;
    const rev = snapshot.value?.files.revision ?? fileRevision.value;
    try {
      const tree = await exerciseApi.saveFile(exerciseId.value, controlToken.value, path, submitted, rev);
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
    } finally {
      saving.value = false;
    }
  }

  async function ensureSaved(): Promise<boolean> {
    if (!isDirty.value) return true;
    return saveCurrentFile();
  }

  function applySseEvent(type: string, raw: unknown) {
    const data = (raw ?? {}) as Record<string, unknown>;
    switch (type) {
      case 'exercise_state': {
        if (snapshot.value) {
          snapshot.value = {
            ...snapshot.value,
            exercise: {
              ...snapshot.value.exercise,
              state: (data.state as 'READY' | 'ACTIVE' | 'ENDED') ?? snapshot.value.exercise.state,
              stage: (data.stage as 'BASE' | 'CHALLENGE') ?? snapshot.value.exercise.stage,
            },
            reportState: (data.reportState as string | undefined) ?? snapshot.value.reportState,
          };
        }
        break;
      }
      case 'control_changed': {
        const gen = Number(data.generation ?? 0);
        if (gen > controlGeneration.value) {
          controlStatus.value = 'STALE';
          controlGeneration.value = gen;
        }
        break;
      }
      case 'workspace_updated': {
        const rev = Number(data.revision ?? 0);
        const paths = (data.paths as string[]) ?? [];
        const hashes = (data.hashes as Record<string, string>) ?? {};
        if (snapshot.value) {
          snapshot.value = {
            ...snapshot.value,
            exercise: { ...snapshot.value.exercise, revision: rev },
            files: { ...snapshot.value.files, revision: rev, paths, hashes },
          };
        }
        // Reload open file only if no unsaved local edits
        if (openFilePath.value && !isDirty.value && paths.includes(openFilePath.value)) {
          void openFile(openFilePath.value);
        }
        break;
      }
      case 'test_started': {
        liveTestOutput.value = '';
        break;
      }
      case 'test_output': {
        liveTestOutput.value += String(data.chunk ?? '');
        break;
      }
      case 'test_finished': {
        const item = raw as TestRunItem;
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
        if (data.conversationId === activeConversationId.value) {
          copilotStreamText.value += String(data.delta ?? '');
        }
        break;
      }
      case 'copilot_thinking': {
        if (data.conversationId === activeConversationId.value) {
          copilotStreamThinking.value += String(data.delta ?? '');
        }
        break;
      }
      case 'copilot_message': {
        const msg = raw as CopilotMessage;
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
        const task = raw as CopilotTask;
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
        pendingApproval.value = raw as PendingApproval;
        break;
      }
      case 'copilot_followup_queued': {
        const f = raw as CopilotFollowup;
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
        const fid = String(data.followupId ?? data.id ?? '');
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
        const btw = raw as BtwMessage;
        if (type === 'copilot_btw_done') {
          btwStreamText.value = '';
          btwStreamThinking.value = '';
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
        if (data.conversationId === activeConversationId.value) {
          btwStreamText.value += String(data.delta ?? '');
        }
        break;
      }
      case 'copilot_btw_thinking': {
        if (data.conversationId === activeConversationId.value) {
          btwStreamThinking.value += String(data.delta ?? '');
        }
        break;
      }
      case 'interviewer_message':
      case 'interviewer_done': {
        const im = raw as InterviewerMessage;
        if (type === 'interviewer_done') {
          interviewerStreamText.value = '';
        }
        if (!interviewerMessages.value.some((m) => m.id === im.id)) {
          interviewerMessages.value = [...interviewerMessages.value, im];
        }
        break;
      }
      case 'interviewer_delta': {
        interviewerStreamText.value += String(data.delta ?? '');
        break;
      }
      case 'report_state': {
        const st = String(data.state ?? '');
        if (st === 'RUNNING') reportStreamMarkdown.value = '';
        if (snapshot.value) {
          snapshot.value = { ...snapshot.value, reportState: st };
        }
        break;
      }
      case 'report_delta': {
        reportStreamMarkdown.value += String(data.delta ?? '');
        break;
      }
      case 'report_ready': {
        report.value = raw as EvaluationReport;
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
