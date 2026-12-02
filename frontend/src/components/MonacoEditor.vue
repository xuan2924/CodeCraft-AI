<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';

const props = defineProps<{
  modelValue: string;
  path: string;
  readOnly: boolean;
}>();

const emit = defineEmits<{
  'update:modelValue': [value: string];
  save: [];
}>();

const container = ref<HTMLDivElement | null>(null);
const loading = ref(true);

type MonacoEditorInstance = import('monaco-editor').editor.IStandaloneCodeEditor;
let editor: MonacoEditorInstance | null = null;
let monacoRef: typeof import('monaco-editor') | null = null;
let suppressChange = false;
let disposed = false;

function detectLanguage(filePath: string): string {
  if (filePath.endsWith('.java')) return 'java';
  if (filePath.endsWith('.xml')) return 'xml';
  if (filePath.endsWith('.json')) return 'json';
  if (filePath.endsWith('.md')) return 'markdown';
  if (filePath.endsWith('.ts')) return 'typescript';
  if (filePath.endsWith('.py')) return 'python';
  if (filePath.endsWith('.go')) return 'go';
  return 'plaintext';
}

onMounted(async () => {
  if (!container.value) return;
  const monaco = await import('monaco-editor');
  monacoRef = monaco;
  // The lazy import can outlive the component; never create an editor for an unmounted owner.
  if (disposed || !container.value) return;
  loading.value = false;

  editor = monaco.editor.create(container.value, {
    value: props.modelValue,
    language: detectLanguage(props.path),
    theme: 'vs-dark',
    readOnly: props.readOnly,
    automaticLayout: true,
    minimap: { enabled: false },
    fontSize: 13,
    lineHeight: 20,
    scrollBeyondLastLine: false,
    tabSize: 4,
    padding: { top: 8, bottom: 8 },
  });

  editor.onDidChangeModelContent(() => {
    if (suppressChange || !editor) return;
    emit('update:modelValue', editor.getValue());
  });

  editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyS, () => {
    emit('save');
  });
});

watch(
  () => props.modelValue,
  (val) => {
    if (!editor) return;
    if (editor.getValue() !== val) {
      suppressChange = true;
      editor.setValue(val);
      suppressChange = false;
    }
  },
);

watch(
  () => props.path,
  (nextPath) => {
    if (!editor || !monacoRef) return;
    const model = editor.getModel();
    if (model) {
      monacoRef.editor.setModelLanguage(model, detectLanguage(nextPath));
    }
  },
);

watch(
  () => props.readOnly,
  (ro) => {
    editor?.updateOptions({ readOnly: ro });
  },
);

onBeforeUnmount(() => {
  disposed = true;
  editor?.dispose();
  editor = null;
});
</script>

<template>
  <div class="relative h-full w-full bg-[#1e1e1e]">
    <div
      v-if="loading"
      class="flex h-full items-center justify-center text-xs text-slate-400"
    >
      正在按需加载 Monaco 编辑器...
    </div>
    <div
      ref="container"
      class="h-full w-full"
    />
  </div>
</template>
