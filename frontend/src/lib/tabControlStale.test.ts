import { VueQueryPlugin } from '@tanstack/vue-query';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h, nextTick } from 'vue';
import { ApiError, aiApi, copilotApi, exerciseApi, modelApi } from './api';
import type { ExerciseSnapshot } from './types';
import { useWorkspaceStore } from '@/stores/workspace';
import WorkspaceView from '@/views/WorkspaceView.vue';

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'ex-1' } }),
  useRouter: () => ({ push: vi.fn() }),
}));

vi.mock('@/lib/sse', () => ({
  connectExerciseSse: () => ({ close: vi.fn() }),
}));

function makeSnapshot(overrides?: Partial<ExerciseSnapshot['exercise']>): ExerciseSnapshot {
  return {
    exercise: {
      id: 'ex-1',
      userId: 'u-1',
      problemId: 'cart-total',
      problemTitle: 'Cart Total',
      sandboxNodeId: 'default',
      state: 'ACTIVE',
      stage: 'BASE',
      revision: 3,
      durationSeconds: 2700,
      startedAt: '2026-12-01T00:00:00Z',
      endedAt: null,
      selectedModelId: null,
      approvalMode: 'AUTO',
      createdAt: '2026-12-01T00:00:00Z',
      updatedAt: '2026-12-01T00:00:00Z',
      ...overrides,
    },
    baseReadme: '# Base',
    challengeReadme: '',
    editableRoots: ['src/main/java'],
    files: {
      revision: 3,
      paths: ['src/main/java/Cart.java'],
      hashes: { 'src/main/java/Cart.java': 'h3' },
      editableRoots: ['src/main/java'],
    },
    recentTests: [],
    recentCommands: [],
    controlGeneration: 1,
    basePassed: true,
    reportState: null,
  };
}

const ChatThreadStub = defineComponent({
  name: 'ChatThread',
  props: {
    items: { type: Array, default: () => [] },
    streamingText: { type: String, default: '' },
    streamingThinking: { type: String, default: '' },
    running: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    allowSteer: { type: Boolean, default: false },
    followups: { type: Array, default: () => [] },
    pendingApproval: { type: Object, default: null },
  },
  emits: ['send', 'steer', 'followup', 'cancel-followup', 'stop', 'approve', 'reject'],
  setup(props) {
    return () => h('div', { class: 'chat-thread-stub', 'data-placeholder': props.placeholder });
  },
});

const SlotStub = { template: '<div><slot /></div>' };

function mountWorkspace(snapshot: ExerciseSnapshot) {
  vi.spyOn(modelApi, 'listPersonal').mockResolvedValue([]);
  vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
    status: 'ACQUIRED',
    token: 'tok-active',
    generation: 1,
  });
  vi.spyOn(exerciseApi, 'snapshot').mockResolvedValue(snapshot);
  vi.spyOn(exerciseApi, 'readFile').mockResolvedValue({
    path: 'src/main/java/Cart.java',
    content: 'class Cart {}',
    sha256: 'h3',
    revision: 3,
  });
  vi.spyOn(copilotApi, 'listConversations').mockResolvedValue([
    {
      id: 'conv-1',
      exerciseId: 'ex-1',
      title: 'Chat 1',
      summaryText: null,
      summaryThroughSeq: 0,
      createdAt: '2026-12-01T00:00:00Z',
      updatedAt: '2026-12-01T00:00:00Z',
    },
  ]);
  vi.spyOn(copilotApi, 'detail').mockResolvedValue({
    conversation: {
      id: 'conv-1',
      exerciseId: 'ex-1',
      title: 'Chat 1',
      summaryText: null,
      summaryThroughSeq: 0,
      createdAt: '2026-12-01T00:00:00Z',
      updatedAt: '2026-12-01T00:00:00Z',
    },
    messages: [],
    tasks: [],
    followups: [],
    btwMessages: [],
    pendingApproval: null,
  });
  vi.spyOn(aiApi, 'listInterviewer').mockResolvedValue([]);
  vi.spyOn(aiApi, 'getReport').mockResolvedValue(null);

  return mount(WorkspaceView, {
    global: {
      plugins: [VueQueryPlugin],
      stubs: {
        AppHeader: true,
        MonacoEditor: true,
        TerminalPane: true,
        MarkdownView: true,
        TestResultsPane: true,
        ReportSummaryCard: true,
        ChatThread: ChatThreadStub,
        TabsRoot: SlotStub,
        TabsList: SlotStub,
        TabsTrigger: SlotStub,
        TabsContent: SlotStub,
      },
    },
  });
}

describe('Multi-tab STALE_CONTROL and takeover handling', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('switches workspace store controlStatus to STALE on 409 STALE_CONTROL save and handles takeover conflict', async () => {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    store.controlStatus = 'ACQUIRED';
    store.controlToken = 'tok-old';
    store.controlGeneration = 1;
    store.openFilePath = 'src/main/java/Cart.java';
    store.baseContent = 'v1';
    store.draftContent = 'v2';

    vi.spyOn(exerciseApi, 'saveFile').mockRejectedValue(
      new ApiError(409, 'STALE_CONTROL', 'Exercise control is held by another tab'),
    );

    const ok = await store.saveCurrentFile();
    expect(ok).toBe(false);
    expect(store.controlStatus).toBe('STALE');
    expect(store.saveError).toContain('接管控制权');

    const takeoverSpy = vi.spyOn(exerciseApi, 'takeoverControl').mockRejectedValue(
      new ApiError(409, 'CONTROL_HELD', 'generation conflict'),
    );
    const acquireSpy = vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'HELD',
      token: '',
      generation: 2,
    });

    await expect(store.takeoverControl()).rejects.toThrow(/抢占|接管/);
    expect(takeoverSpy).toHaveBeenCalledWith('ex-1', 1);
    expect(acquireSpy).toHaveBeenCalledTimes(1);
    expect(store.controlStatus).toBe('HELD');
    expect(store.controlGeneration).toBe(2);
  });

  it('handles 409 STALE_CONTROL uniformly across every WorkspaceView write path without unhandled rejections', async () => {
    const staleErr = () => new ApiError(409, 'STALE_CONTROL', 'Exercise control is held by another tab');

    // 1. READY state: start
    const readyWrapper = mountWorkspace(makeSnapshot({ state: 'READY' }));
    await flushPromises();
    const store = useWorkspaceStore();
    vi.spyOn(exerciseApi, 'start').mockRejectedValue(staleErr());
    await readyWrapper.findAll('button').find((b) => b.text().includes('开始演练'))!.trigger('click');
    await flushPromises();
    expect(store.controlStatus).toBe('STALE');
    expect(readyWrapper.text()).toContain('接管控制权');
    readyWrapper.unmount();

    // 2. ACTIVE state write paths
    setActivePinia(createPinia());
    const activeWrapper = mountWorkspace(makeSnapshot({ state: 'ACTIVE', stage: 'BASE' }));
    await flushPromises();
    const activeStore = useWorkspaceStore();

    const resetAcquired = async () => {
      activeStore.controlStatus = 'ACQUIRED';
      await nextTick();
    };

    // runTest
    vi.spyOn(exerciseApi, 'runTest').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('运行隐藏测试'))!.trigger('click');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');
    expect(activeWrapper.text()).toContain('接管控制权');

    // advanceChallenge
    await resetAcquired();
    vi.spyOn(exerciseApi, 'advanceChallenge').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('进入 Challenge'))!.trigger('click');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    // end (and ensure end() aborts if ensureSaved fails with STALE_CONTROL)
    await resetAcquired();
    const endSpy = vi.spyOn(exerciseApi, 'end').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('结束并评测'))!.trigger('click');
    await flushPromises();
    expect(endSpy).toHaveBeenCalledTimes(1);
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    activeStore.draftContent = 'dirty-change';
    await nextTick();
    vi.spyOn(exerciseApi, 'saveFile').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('结束并评测'))!.trigger('click');
    await flushPromises();
    expect(endSpy).toHaveBeenCalledTimes(1);
    expect(activeStore.controlStatus).toBe('STALE');
    activeStore.draftContent = activeStore.baseContent;

    // new conversation (passes controlToken!)
    await resetAcquired();
    const createConvSpy = vi.spyOn(copilotApi, 'createConversation').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('+ 新会话'))!.trigger('click');
    await flushPromises();
    expect(createConvSpy).toHaveBeenCalledWith('ex-1', 'tok-active', expect.any(String));
    expect(activeStore.controlStatus).toBe('STALE');

    // settings change (passes controlToken!)
    await resetAcquired();
    const settingsSpy = vi.spyOn(exerciseApi, 'updateSettings').mockRejectedValue(staleErr());
    const selects = activeWrapper.findAll('select');
    await selects[2].setValue('ASK');
    await flushPromises();
    expect(settingsSpy).toHaveBeenCalledWith('ex-1', 'tok-active', { selectedModelId: null, approvalMode: 'ASK' });
    expect(activeStore.controlStatus).toBe('STALE');

    // history restore
    await resetAcquired();
    vi.spyOn(exerciseApi, 'history').mockResolvedValue({
      currentRevision: 3,
      entries: [{ commitHash: 'abc123', revision: 2, message: 'prev', timestampUnixMillis: 1000 }],
      diff: '',
    });
    await activeWrapper.findAll('button').find((b) => b.text().includes('历史'))!.trigger('click');
    await flushPromises();
    vi.spyOn(exerciseApi, 'restore').mockRejectedValue(staleErr());
    await activeWrapper.findAll('button').find((b) => b.text().includes('回滚'))!.trigger('click');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    // ChatThread emits: copilot send/steer/followup/cancel-followup/stop/approve, btw send, interviewer send
    const threads = activeWrapper.findAllComponents(ChatThreadStub);
    expect(threads).toHaveLength(3);
    const [copilotThread, btwThread, interviewerThread] = threads;

    await resetAcquired();
    vi.spyOn(copilotApi, 'send').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('send', 'fix bug');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    vi.spyOn(copilotApi, 'steer').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('steer', 'use array');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    vi.spyOn(copilotApi, 'addFollowup').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('followup', 'add tests');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    vi.spyOn(copilotApi, 'cancelFollowup').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('cancel-followup', 'f-1');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    vi.spyOn(copilotApi, 'stop').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('stop');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    vi.spyOn(copilotApi, 'decideApproval').mockRejectedValue(staleErr());
    copilotThread.vm.$emit('approve', 'ap-1');
    await flushPromises();
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    const btwSpy = vi.spyOn(copilotApi, 'askBtw').mockRejectedValue(staleErr());
    btwThread.vm.$emit('send', 'side question');
    await flushPromises();
    expect(btwSpy).toHaveBeenCalledWith('ex-1', 'conv-1', 'tok-active', 'side question');
    expect(activeStore.controlStatus).toBe('STALE');

    await resetAcquired();
    const interviewerSpy = vi.spyOn(aiApi, 'askInterviewer').mockRejectedValue(staleErr());
    interviewerThread.vm.$emit('send', 'clarify spec');
    await flushPromises();
    expect(interviewerSpy).toHaveBeenCalledWith('ex-1', 'tok-active', 'CLARIFY', 'clarify spec', 1);
    expect(activeStore.controlStatus).toBe('STALE');

    activeWrapper.unmount();

    // 3. ENDED state: retryReport (passes controlToken!) + takeover banner still accessible
    setActivePinia(createPinia());
    const endedWrapper = mountWorkspace(makeSnapshot({ state: 'ENDED' }));
    await flushPromises();
    const endedStore = useWorkspaceStore();
    const retrySpy = vi.spyOn(aiApi, 'retryReport').mockRejectedValue(staleErr());
    await endedWrapper.findAll('button').find((b) => b.text().includes('重新生成报告'))!.trigger('click');
    await flushPromises();
    expect(retrySpy).toHaveBeenCalledWith('ex-1', 'tok-active');
    expect(endedStore.controlStatus).toBe('STALE');
    expect(endedWrapper.text()).toContain('接管控制权');

    // Clicking takeover when CONTROL_HELD occurs shows clear conflict error without unhandled rejection
    vi.spyOn(exerciseApi, 'takeoverControl').mockRejectedValue(
      new ApiError(409, 'CONTROL_HELD', 'generation conflict'),
    );
    vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'HELD',
      token: '',
      generation: 2,
    });
    await endedWrapper.findAll('button').find((b) => b.text().trim() === '接管控制权')!.trigger('click');
    await flushPromises();
    expect(endedWrapper.text()).toContain('控制权已被其他标签页抢占');
    endedWrapper.unmount();
  });
});
