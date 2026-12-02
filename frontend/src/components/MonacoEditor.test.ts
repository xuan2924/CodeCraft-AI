import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import MonacoEditor from './MonacoEditor.vue';

const monacoMock = vi.hoisted(() => ({
  create: vi.fn(),
  setModelLanguage: vi.fn(),
}));

vi.mock('monaco-editor', () => ({
  editor: {
    create: monacoMock.create,
    setModelLanguage: monacoMock.setModelLanguage,
  },
  KeyMod: { CtrlCmd: 2048 },
  KeyCode: { KeyS: 49 },
}));

function stubEditor() {
  return {
    onDidChangeModelContent: vi.fn(),
    addCommand: vi.fn(),
    getValue: vi.fn(() => ''),
    setValue: vi.fn(),
    getModel: vi.fn(() => null),
    updateOptions: vi.fn(),
    dispose: vi.fn(),
  };
}

describe('MonacoEditor lifecycle', () => {
  beforeEach(() => {
    monacoMock.create.mockReset();
  });

  afterEach(() => {
    document.body.innerHTML = '';
  });

  it('disposes the editor instance on unmount', async () => {
    const fakeEditor = stubEditor();
    monacoMock.create.mockReturnValue(fakeEditor);
    const wrapper = mount(MonacoEditor, {
      props: { modelValue: 'class A {}', path: 'A.java', readOnly: false },
      attachTo: document.body,
    });

    await flushPromises();
    expect(monacoMock.create).toHaveBeenCalledTimes(1);

    wrapper.unmount();
    expect(fakeEditor.dispose).toHaveBeenCalledTimes(1);
  });

  it('does not create an editor when unmounted before the lazy import resolves', async () => {
    const wrapper = mount(MonacoEditor, {
      props: { modelValue: '', path: 'A.java', readOnly: false },
      attachTo: document.body,
    });

    // Unmount in the same tick as mount, before the onMounted dynamic import settles.
    wrapper.unmount();
    await flushPromises();

    expect(monacoMock.create).not.toHaveBeenCalled();
  });
});
