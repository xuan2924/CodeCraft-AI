import { VueQueryPlugin } from '@tanstack/vue-query';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h } from 'vue';
import { aiApi, copilotApi, exerciseApi, modelApi } from '@/lib/api';
import type {
  ControlLease,
  CopilotConversation,
  CopilotConversationDetail,
  CopilotTask,
  ExerciseSnapshot,
} from '@/lib/types';
import WorkspaceView from './WorkspaceView.vue';

const sseMock = vi.hoisted(() => ({
  connect: vi.fn(() => ({ close: vi.fn() })),
}));

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'ex-1' } }),
  useRouter: () => ({ push: vi.fn() }),
}));

vi.mock('@/lib/sse', () => ({
  connectExerciseSse: sseMock.connect,
}));

const SlotStub = { template: '<div><slot /></div>' };

const ChatThreadStub = defineComponent({
  name: 'ChatThread',
  props: { allowBringBack: Boolean },
  emits: ['send', 'steer', 'bringBack'],
  setup(props, { emit }) {
    return () =>
      h('div', [
        h('button', { class: 'stub-send', onClick: () => emit('send', 'side question') }, 'send'),
        props.allowBringBack
          ? h('button', { class: 'stub-bringback', onClick: () => emit('bringBack', 'use a Map') }, 'bringback')
          : null,
      ]);
  },
});

function makeSnapshot(): ExerciseSnapshot {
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

function conversation(): CopilotConversation {
  return {
    id: 'conv-1',
    exerciseId: 'ex-1',
    title: 'Chat',
    summaryText: null,
    summaryThroughSeq: 0,
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-01T00:00:00Z',
  };
}

function runningMainTask(): CopilotTask {
  return {
    id: 'task-1',
    exerciseId: 'ex-1',
    conversationId: 'conv-1',
    parentTaskId: null,
    kind: 'MAIN',
    state: 'RUNNING',
    prompt: 'work',
    resultSummary: null,
    errorMessage: null,
    startedAt: '2026-12-01T00:00:00Z',
    finishedAt: null,
  };
}

function mountView(options: { conversations?: CopilotConversation[]; detail?: CopilotConversationDetail } = {}) {
  vi.spyOn(modelApi, 'listPersonal').mockResolvedValue([]);
  vi.spyOn(copilotApi, 'listConversations').mockResolvedValue(options.conversations ?? []);
  vi.spyOn(aiApi, 'listInterviewer').mockResolvedValue([]);
  vi.spyOn(aiApi, 'getReport').mockResolvedValue(null);
  if (options.detail) {
    vi.spyOn(copilotApi, 'detail').mockResolvedValue(options.detail);
  }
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

describe('WorkspaceView async mount ownership', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    sseMock.connect.mockClear();
  });

  it('does not open an EventSource when unmounted before control acquisition finishes', async () => {
    let resolveAcquire!: (lease: ControlLease) => void;
    vi.spyOn(exerciseApi, 'acquireControl').mockImplementation(
      () => new Promise<ControlLease>((resolve) => { resolveAcquire = resolve; }),
    );
    const snapshotSpy = vi.spyOn(exerciseApi, 'snapshot').mockResolvedValue(makeSnapshot());

    const wrapper = mountView();
    await flushPromises();
    wrapper.unmount();

    resolveAcquire({ status: 'ACQUIRED', token: 'tok-1', generation: 1 });
    await flushPromises();

    expect(snapshotSpy).not.toHaveBeenCalled();
    expect(sseMock.connect).not.toHaveBeenCalled();
  });

  it('does not open an EventSource when unmounted while loadAll is still in flight', async () => {
    vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'ACQUIRED',
      token: 'tok-1',
      generation: 1,
    });
    let resolveSnapshot!: (snap: ExerciseSnapshot) => void;
    vi.spyOn(exerciseApi, 'snapshot').mockImplementation(
      () => new Promise<ExerciseSnapshot>((resolve) => { resolveSnapshot = resolve; }),
    );
    const conversationsSpy = vi.spyOn(copilotApi, 'listConversations').mockResolvedValue([]);

    const wrapper = mountView();
    await flushPromises();
    // onMounted passed acquireControl and is awaiting the snapshot.
    expect(exerciseApi.snapshot).toHaveBeenCalledTimes(1);

    wrapper.unmount();
    resolveSnapshot(makeSnapshot());
    await flushPromises();

    expect(conversationsSpy).not.toHaveBeenCalled();
    expect(sseMock.connect).not.toHaveBeenCalled();
  });

  it('brings a BTW conclusion back by steering the running main task', async () => {
    vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'ACQUIRED',
      token: 'tok-1',
      generation: 1,
    });
    vi.spyOn(exerciseApi, 'snapshot').mockResolvedValue(makeSnapshot());
    vi.spyOn(exerciseApi, 'readFile').mockResolvedValue({
      path: 'src/main/java/Cart.java',
      content: 'class Cart {}',
      sha256: 'h3',
      revision: 3,
    });
    vi.spyOn(copilotApi, 'steer').mockResolvedValue(undefined);

    const wrapper = mountView({
      conversations: [conversation()],
      detail: {
        conversation: conversation(),
        messages: [],
        tasks: [runningMainTask()],
        followups: [],
        btwMessages: [],
      },
    });
    await flushPromises();

    await wrapper.get('.stub-bringback').trigger('click');
    await flushPromises();

    expect(copilotApi.steer).toHaveBeenCalledWith(
      'ex-1',
      'conv-1',
      'tok-1',
      '[BTW 结论带回]\nuse a Map',
    );
  });
});
