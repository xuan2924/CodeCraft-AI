<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue';
import { renderSafeMarkdown } from '@/lib/markdown';

const THROTTLE_MS = 50;

const props = defineProps<{
  content: string;
  streaming?: boolean;
}>();

const html = ref<string>(renderSafeMarkdown(props.content));
let rafId: number | null = null;
let lastRenderAt = performance.now();

function cancelPendingRaf() {
  if (rafId !== null) {
    cancelAnimationFrame(rafId);
    rafId = null;
  }
}

function flushRender(src: string) {
  cancelPendingRaf();
  lastRenderAt = performance.now();
  html.value = renderSafeMarkdown(src);
}

function tick() {
  rafId = null;
  if (!props.streaming) {
    flushRender(props.content);
    return;
  }
  const now = performance.now();
  if (now - lastRenderAt >= THROTTLE_MS) {
    lastRenderAt = now;
    html.value = renderSafeMarkdown(props.content);
    return;
  }
  rafId = requestAnimationFrame(tick);
}

function scheduleRender(src: string) {
  if (!props.streaming) {
    flushRender(src);
    return;
  }
  const now = performance.now();
  if (now - lastRenderAt >= THROTTLE_MS) {
    flushRender(src);
    return;
  }
  if (rafId === null) {
    rafId = requestAnimationFrame(tick);
  }
}

watch(
  () => [props.content, props.streaming] as const,
  ([nextContent, nextStreaming], [, prevStreaming]) => {
    if (!nextStreaming && prevStreaming) {
      flushRender(nextContent);
      return;
    }
    scheduleRender(nextContent);
  },
);

onBeforeUnmount(cancelPendingRaf);
</script>

<template>
  <div
    class="cc-prose text-sm text-slate-200"
    aria-live="polite"
    v-html="html"
  />
</template>
