import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { exerciseApi } from './api';
import { renderSafeMarkdown } from './markdown';
import { useWorkspaceStore } from '@/stores/workspace';

describe('Frontend core invariants', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
  });

  it('sanitizes XSS payloads in unified Markdown renderer', () => {
    const html = renderSafeMarkdown('# Safe\n<script>alert(1)</script><img src=x onerror="alert(2)">');
    expect(html).toContain('Safe');
    expect(html).not.toContain('<script>');
    expect(html).not.toContain('onerror');
  });

  it('preserves in-flight user edits during save (baseContent = submitted)', async () => {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    store.controlStatus = 'ACQUIRED';
    store.controlToken = 'tok-1';
    store.openFilePath = 'src/main/java/CartTotal.java';
    store.baseContent = 'v1';
    store.draftContent = 'v2';

    let resolveSave!: (v: { revision: number; paths: string[]; hashes: Record<string, string>; editableRoots: string[] }) => void;
    vi.spyOn(exerciseApi, 'saveFile').mockImplementation(
      () => new Promise((r) => { resolveSave = r; }),
    );

    const savePromise = store.saveCurrentFile();
    // User continues typing while save is in flight!
    store.draftContent = 'v2-plus-typing';

    resolveSave({
      revision: 2,
      paths: ['src/main/java/CartTotal.java'],
      hashes: { 'src/main/java/CartTotal.java': 'h2' },
      editableRoots: ['src/main/java'],
    });
    const ok = await savePromise;
    expect(ok).toBe(true);
    expect(store.baseContent).toBe('v2');
    expect(store.draftContent).toBe('v2-plus-typing');
    expect(store.isDirty).toBe(true);
  });

  it('applies SSE control_changed generation bump to stale state cleanly', () => {
    const store = useWorkspaceStore();
    store.reset('ex-1');
    store.controlStatus = 'ACQUIRED';
    store.controlGeneration = 1;

    store.applySseEvent('control_changed', { generation: 2 });
    expect(store.controlStatus).toBe('STALE');
    expect(store.controlGeneration).toBe(2);
  });
});
