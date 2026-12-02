import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { exerciseApi } from '@/lib/api';
import type { ExerciseSnapshot, FileContent, FileTree } from '@/lib/types';
import { useWorkspaceStore } from './workspace';

function fileTree(revision: number): FileTree {
  return {
    revision,
    paths: ['src/main/java/Cart.java'],
    hashes: { 'src/main/java/Cart.java': `h${revision}` },
    editableRoots: ['src/main/java'],
  };
}

function fileContent(path: string, content: string, revision: number): FileContent {
  return { path, content, sha256: `sha-${path}`, revision };
}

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
    files: fileTree(3),
    recentTests: [],
    recentCommands: [],
    controlGeneration: 1,
    basePassed: true,
    reportState: null,
  };
}

function seedDirtyStore() {
  const store = useWorkspaceStore();
  store.reset('ex-1');
  store.controlStatus = 'ACQUIRED';
  store.controlToken = 'tok-1';
  store.openFilePath = 'src/main/java/Cart.java';
  store.baseContent = 'v1';
  store.draftContent = 'v2';
  return store;
}

describe('workspace store save coalescing', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('coalesces concurrent saves and re-saves edits typed during the in-flight request', async () => {
    const store = seedDirtyStore();
    const resolvers: Array<(tree: FileTree) => void> = [];
    const saveSpy = vi.spyOn(exerciseApi, 'saveFile').mockImplementation(
      () => new Promise<FileTree>((resolve) => { resolvers.push(resolve); }),
    );

    const first = store.saveCurrentFile();
    const second = store.saveCurrentFile();

    expect(saveSpy).toHaveBeenCalledTimes(1);
    expect(saveSpy).toHaveBeenNthCalledWith(1, 'ex-1', 'tok-1', 'src/main/java/Cart.java', 'v2', 0);

    // User types again while the first save is in flight.
    store.draftContent = 'v3';
    resolvers[0](fileTree(2));
    await first;
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(2));

    expect(saveSpy).toHaveBeenNthCalledWith(2, 'ex-1', 'tok-1', 'src/main/java/Cart.java', 'v3', 2);

    resolvers[1](fileTree(3));
    await expect(second).resolves.toBe(true);
    expect(store.baseContent).toBe('v3');
    expect(store.draftContent).toBe('v3');
    expect(store.isDirty).toBe(false);
    expect(store.saving).toBe(false);
  });

  it('ensureSaved waits for an in-flight save and persists newer edits before resolving', async () => {
    const store = seedDirtyStore();
    const resolvers: Array<(tree: FileTree) => void> = [];
    const saveSpy = vi.spyOn(exerciseApi, 'saveFile').mockImplementation(
      () => new Promise<FileTree>((resolve) => { resolvers.push(resolve); }),
    );

    const manualSave = store.saveCurrentFile();
    store.draftContent = 'v2-after-typing';
    const ensured = store.ensureSaved();

    expect(saveSpy).toHaveBeenCalledTimes(1);
    resolvers[0](fileTree(2));
    await manualSave;
    await vi.waitFor(() => expect(saveSpy).toHaveBeenCalledTimes(2));
    expect(saveSpy).toHaveBeenNthCalledWith(2, 'ex-1', 'tok-1', 'src/main/java/Cart.java', 'v2-after-typing', 2);

    resolvers[1](fileTree(3));
    await expect(ensured).resolves.toBe(true);
    expect(store.baseContent).toBe('v2-after-typing');
    expect(store.isDirty).toBe(false);
  });
});

describe('workspace store control token persistence', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('never reads or writes the control token in sessionStorage', async () => {
    sessionStorage.setItem('cc_ctrl_ex-1', 'stale-persisted-token');
    const store = useWorkspaceStore();
    store.reset('ex-1');
    expect(store.controlToken).toBe('');

    const acquireSpy = vi.spyOn(exerciseApi, 'acquireControl').mockResolvedValue({
      status: 'ACQUIRED',
      token: 'tok-new',
      generation: 1,
    });
    store.controlStatus = 'HELD';
    await store.acquireControl();

    expect(acquireSpy).toHaveBeenCalledWith('ex-1', null);
    expect(store.controlToken).toBe('tok-new');
    expect(sessionStorage.getItem('cc_ctrl_ex-1')).toBeNull();

    vi.spyOn(exerciseApi, 'takeoverControl').mockResolvedValue({
      status: 'ACQUIRED',
      token: 'tok-takeover',
      generation: 2,
    });
    await store.takeoverControl();
    expect(store.controlToken).toBe('tok-takeover');
    expect(sessionStorage.getItem('cc_ctrl_ex-1')).toBeNull();
  });
});

describe('workspace store openFile ownership', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('ignores a stale readFile response when a newer file was opened afterwards', async () => {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    const resolvers: Array<(file: FileContent) => void> = [];
    vi.spyOn(exerciseApi, 'readFile').mockImplementation(
      () => new Promise<FileContent>((resolve) => { resolvers.push(resolve); }),
    );

    const openA = store.openFile('src/main/java/A.java');
    const openB = store.openFile('src/main/java/B.java');

    resolvers[1](fileContent('src/main/java/B.java', 'class B {}', 5));
    await openB;
    expect(store.openFilePath).toBe('src/main/java/B.java');
    expect(store.baseContent).toBe('class B {}');

    // Late response from the first, superseded open must not clobber B.
    resolvers[0](fileContent('src/main/java/A.java', 'class A {}', 4));
    await openA;
    expect(store.openFilePath).toBe('src/main/java/B.java');
    expect(store.baseContent).toBe('class B {}');
    expect(store.draftContent).toBe('class B {}');
    expect(store.fileRevision).toBe(5);
  });
});

describe('workspace store SSE payload validation', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('drops malformed SSE payloads instead of blindly casting them', () => {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    store.snapshot = makeSnapshot();

    store.applySseEvent('test_finished', { id: 42, target: 'BASE', state: 'PASSED' });
    expect(store.snapshot.recentTests).toHaveLength(0);

    store.applySseEvent('test_finished', { id: 't1', target: 'BASE', state: 'PASSED', revision: 4 });
    expect(store.snapshot.recentTests).toHaveLength(1);
    expect(store.snapshot.recentTests[0].id).toBe('t1');

    store.activeConversationId = 'conv-1';
    store.copilotDetail = {
      conversation: {
        id: 'conv-1',
        exerciseId: 'ex-1',
        title: 'Chat',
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
    };
    store.applySseEvent('copilot_message', { id: 1, conversationId: 'conv-1', role: 'ASSISTANT' });
    expect(store.copilotDetail.messages).toHaveLength(0);

    store.applySseEvent('workspace_updated', { revision: 4, paths: [1, 2], hashes: {} });
    expect(store.snapshot.files.paths).toEqual(['src/main/java/Cart.java']);

    store.applySseEvent('workspace_updated', { revision: 4, paths: ['src/main/java/Cart.java'], hashes: { 'src/main/java/Cart.java': 'h4' } });
    expect(store.snapshot.files.revision).toBe(4);
  });
});

describe('workspace store BTW correlation and errors', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  function seedBtwStore() {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    store.activeConversationId = 'conv-1';
    store.copilotDetail = {
      conversation: {
        id: 'conv-1',
        exerciseId: 'ex-1',
        title: 'Chat',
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
    };
    return store;
  }

  it('drops deltas from a stale request id and applies the active request id', () => {
    const store = seedBtwStore();
    store.btwRequestId = 'req-1';

    store.applySseEvent('copilot_btw_delta', { conversationId: 'conv-1', requestId: 'req-2', delta: 'stale' });
    store.applySseEvent('copilot_btw_thinking', { conversationId: 'conv-1', requestId: 'req-2', delta: 'stale-think' });
    expect(store.btwStreamText).toBe('');
    expect(store.btwStreamThinking).toBe('');

    store.applySseEvent('copilot_btw_delta', { conversationId: 'conv-1', requestId: 'req-1', delta: 'live' });
    store.applySseEvent('copilot_btw_thinking', { conversationId: 'conv-1', requestId: 'req-1', delta: 'live-think' });
    expect(store.btwStreamText).toBe('live');
    expect(store.btwStreamThinking).toBe('live-think');
  });

  it('tracks the user BTW message request id and surfaces copilot_btw_error', () => {
    const store = seedBtwStore();
    store.btwStreamText = 'partial';
    store.btwStreamThinking = 'partial-think';

    store.applySseEvent('copilot_btw_message', {
      id: 'btw-1',
      conversationId: 'conv-1',
      role: 'USER',
      content: 'side question',
      thinking: null,
      createdAt: '2026-12-01T00:00:00Z',
    });
    expect(store.btwRequestId).toBe('btw-1');

    // BTW events from another conversation must not hijack the active request correlation.
    store.applySseEvent('copilot_btw_message', {
      id: 'btw-other',
      conversationId: 'conv-2',
      role: 'USER',
      content: 'other',
      thinking: null,
      createdAt: '2026-12-01T00:00:00Z',
    });
    expect(store.btwRequestId).toBe('btw-1');

    store.applySseEvent('copilot_btw_error', {
      conversationId: 'conv-1',
      requestId: 'btw-1',
      error: 'provider down',
    });
    expect(store.btwError).toBe('provider down');
    expect(store.btwStreamText).toBe('');
    expect(store.btwStreamThinking).toBe('');
    expect(store.btwRequestId).toBe('');
  });

  it('clears the BTW request id after the reply is done', () => {
    const store = seedBtwStore();
    store.btwRequestId = 'btw-1';
    store.btwStreamText = 'partial';

    store.applySseEvent('copilot_btw_done', {
      id: 'btw-2',
      conversationId: 'conv-1',
      role: 'ASSISTANT',
      content: 'answer',
      thinking: null,
      createdAt: '2026-12-01T00:00:00Z',
    });

    expect(store.btwRequestId).toBe('');
    expect(store.btwStreamText).toBe('');
    expect(store.copilotDetail?.btwMessages.map((m) => m.id)).toEqual(['btw-2']);
  });
});
