<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue';
import { renderSafeMarkdown } from '@/lib/markdown';

const props = defineProps<{
  content: string;
  streaming?: boolean;
}>();

const html = ref<string>(renderSafeMarkdown(props.content));
let rafId: number | null = null;
let lastRenderAt = 0;

function scheduleRender(src: string) {
  if (!props.streaming) {
    html.value = renderSafeMarkdown(src);
    return;
  }
  const now = performance.now();
  if (now - lastRenderAt >= 50) {
    lastRenderAt = now;
    html.value = renderSafeMarkdown(src);
    return;
  }
  if (rafId !== null) return;
  rafId = requestAnimationFrame(() => {
    rafId = null;
    lastRenderAt = performance.now();
    html.value = renderSafeMarkdown(props.content);
  });
}

watch(() => props.content, scheduleRender);

onBeforeUnmount(() => {
  if (rafId !== null) {
    cancelAnimationFrame(rafId);
  }
});
</script>

<template>
  <div
    class="cc-prose text-sm text-slate-200"
    v-html="html"
  />
</template>
