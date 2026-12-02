<script setup lang="ts">
import { onErrorCaptured, ref } from 'vue';

const errorMessage = ref<string | null>(null);

onErrorCaptured((err) => {
  errorMessage.value = err instanceof Error ? err.message : String(err);
  return false;
});

function recover() {
  errorMessage.value = null;
}

function reloadPage() {
  globalThis.location.reload();
}
</script>

<template>
  <div
    v-if="errorMessage"
    class="flex min-h-screen flex-col items-center justify-center bg-slate-950 p-6 text-slate-100"
  >
    <div class="w-full max-w-md rounded-xl border border-rose-500/40 bg-slate-900 p-6 shadow-xl">
      <h2 class="text-lg font-semibold text-rose-400">
        界面渲染异常
      </h2>
      <p class="mt-2 break-words text-sm text-slate-300">
        {{ errorMessage }}
      </p>
      <div class="mt-4 flex gap-2">
        <button
          class="rounded-lg bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-500"
          @click="recover"
        >
          重试渲染
        </button>
        <button
          class="rounded-lg border border-slate-700 px-3 py-1.5 text-sm text-slate-300 hover:bg-slate-800"
          @click="reloadPage"
        >
          刷新页面
        </button>
      </div>
    </div>
  </div>
  <slot v-else />
</template>
