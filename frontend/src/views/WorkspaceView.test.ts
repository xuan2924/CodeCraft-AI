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
  ExerciseSnapshot,
  PendingApproval,
} from '@/lib/types';
import { useWorkspaceStore } from '@/stores/workspace';
import WorkspaceView from './WorkspaceView.vue';

type SseConnect = (
  exerciseId: string,
  onStatus: (status: string) => void,
  onEvent: (type: string, data: unknown) => void,
  onReconnect: (signal: AbortSignal) => void,
) => { close: () => void };

const sseMock = vi.hoisted(() => ({
  connect: vi.fn<SseConnect>(() => ({ close: vi.fn() })),
}));

let reconnectHandler: ((signal: AbortSignal) => void) | null = null;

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
  setup() {
    return () => h('div');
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

function makeConversation(id = 'conv-1'): CopilotConversation {
  return {
    id,
    exerciseId: 'ex-1',
    title: 'Chat 1',
    summaryText: null,
    summaryThroughSeq: 0,
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-01T00:00:00Z',
  };
}

function makeDetail(pendingApproval: PendingApproval | null): CopilotConversationDetail {
  return {
    conversation: makeConversation(),
    messages: [],
    tasks: [],
    followups: [],
    btwMessages: [],
    pendingApproval,
  };
}

function mountView(options: {
  conversations?: CopilotConversation[];
  detail?: CopilotConversationDetail;
} = {}) {
  vi.spyOn(modelApi, 'listPersonal').mockResolvedValue([]);
  vi.spyOn(copilotApi, 'listConversations').mockResolvedValue(options.conversations ?? []);
  vi.spyOn(copilotApi, 'detail').mockResolvedValue(options.detail ?? makeDetail(null));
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

describe('WorkspaceView async mount ownership', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    reconnectHandler = null;
    sseMock.connect.mockClear();
    sseMock.connect.mockImplementation((...args) => {
      reconnectHandler = args[3];
      return { close: vi.fn() };
    });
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
});

describe('WorkspaceView SSE reconnect reconciliation', () => {
  const pendingApproval: PendingApproval = {
    approvalId: 'ap-1',
    conversationId: 'conv-1',
    taskId: 'task-1',
    toolName: 'edit_file',
    args: { path: 'src/main/java/Cart.java' },
  };

  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    reconnectHandler = null;
    sseMock.connect.mockClear();
    sseMock.connect.mockImplementation((...args) => {
      reconnectHandler = args[3];
      return { close: vi.fn() };
    });
  });

  async function mountLoadedView() {
    vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'ACQUIRED',
      token: 'tok-1',
      generation: 1,
    });
    vi.spyOn(exerciseApi, 'snapshot').mockResolvedValue(makeSnapshot());
    const readFile = vi.spyOn(exerciseApi, 'readFile').mockImplementation(async (_id, path) => ({
      path,
      content: 'class Cart {}',
      sha256: 'h3',
      revision: 3,
    }));
    const wrapper = mountView({
      conversations: [makeConversation()],
      detail: makeDetail(pendingApproval),
    });
    await flushPromises();
    return { wrapper, readFile };
  }

  it('clears stream residue, restores pending approval and reloads an opened non-dirty file', async () => {
    const { wrapper, readFile } = await mountLoadedView();
    const store = useWorkspaceStore();

    expect(store.openFilePath).toBe('src/main/java/Cart.java');
    expect(store.pendingApproval).toEqual(pendingApproval);
    expect(readFile).toHaveBeenCalledTimes(1);

    store.copilotStreamText = 'stale delta';
    store.copilotStreamThinking = 'stale thinking';
    store.pendingApproval = null;

    expect(reconnectHandler).toBeTypeOf('function');
    reconnectHandler!(new AbortController().signal);
    await flushPromises();

    expect(store.copilotStreamText).toBe('');
    expect(store.copilotStreamThinking).toBe('');
    expect(store.pendingApproval).toEqual(pendingApproval);
    expect(readFile).toHaveBeenCalledTimes(2);
    expect(store.baseContent).toBe('class Cart {}');
    expect(store.draftContent).toBe('class Cart {}');
    wrapper.unmount();
  });

  it('keeps dirty editor content when reconciling after reconnect', async () => {
    const { wrapper, readFile } = await mountLoadedView();
    const store = useWorkspaceStore();

    store.draftContent = 'local unsaved edit';
    expect(store.isDirty).toBe(true);
    store.copilotStreamText = 'stale delta';

    expect(reconnectHandler).toBeTypeOf('function');
    reconnectHandler!(new AbortController().signal);
    await flushPromises();

    expect(store.copilotStreamText).toBe('');
    expect(readFile).toHaveBeenCalledTimes(1);
    expect(store.draftContent).toBe('local unsaved edit');
    wrapper.unmount();
  });
});
