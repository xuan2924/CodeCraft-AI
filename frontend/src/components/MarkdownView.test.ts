import { mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nextTick } from 'vue';
import * as markdownLib from '@/lib/markdown';
import MarkdownView from './MarkdownView.vue';

describe('MarkdownView streaming throttle and lifecycle', () => {
  let nowMs = 1000;
  let nextRafId = 1;
  let rafQueue: Map<number, FrameRequestCallback>;

  beforeEach(() => {
    nowMs = 1000;
    nextRafId = 1;
    rafQueue = new Map();
    vi.spyOn(performance, 'now').mockImplementation(() => nowMs);
    vi.stubGlobal('requestAnimationFrame', vi.fn((cb: FrameRequestCallback) => {
      const id = nextRafId++;
      rafQueue.set(id, cb);
      return id;
    }));
    vi.stubGlobal('cancelAnimationFrame', vi.fn((id: number) => {
      rafQueue.delete(id);
    }));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function flushOneFrame() {
    const entries = Array.from(rafQueue.entries());
    rafQueue.clear();
    for (const [, cb] of entries) {
      cb(nowMs);
    }
  }

  it('sets aria-live="polite" and throttles streaming rAF renders to at least 50ms', async () => {
    const renderSpy = vi.spyOn(markdownLib, 'renderSafeMarkdown');
    const wrapper = mount(MarkdownView, {
      props: { content: 'start', streaming: true },
    });

    expect(wrapper.find('div').attributes('aria-live')).toBe('polite');
    expect(renderSpy).toHaveBeenCalledTimes(1);

    // Update within 50ms -> schedules rAF, does not render synchronously
    nowMs += 10;
    await wrapper.setProps({ content: 'chunk-1' });
    expect(renderSpy).toHaveBeenCalledTimes(1);
    expect(rafQueue.size).toBe(1);

    // Intermediate 16ms frame (26ms elapsed < 50ms) -> must NOT render yet, re-schedules rAF
    nowMs += 16;
    flushOneFrame();
    expect(renderSpy).toHaveBeenCalledTimes(1);
    expect(rafQueue.size).toBe(1);

    // Another update arrives before 50ms
    await wrapper.setProps({ content: 'chunk-2' });
    expect(renderSpy).toHaveBeenCalledTimes(1);

    // Frame at 52ms elapsed (>= 50ms) -> renders latest content once
    nowMs += 26;
    flushOneFrame();
    await nextTick();
    expect(renderSpy).toHaveBeenCalledTimes(2);
    expect(renderSpy).toHaveBeenLastCalledWith('chunk-2');
    expect(wrapper.html()).toContain('chunk-2');
    expect(rafQueue.size).toBe(0);
  });

  it('cancels pending rAF and flushes final content when streaming becomes false', async () => {
    const wrapper = mount(MarkdownView, {
      props: { content: 'initial', streaming: true },
    });

    nowMs += 5;
    await wrapper.setProps({ content: 'buffered-final' });
    expect(rafQueue.size).toBe(1);
    const pendingId = Array.from(rafQueue.keys())[0];

    await wrapper.setProps({ streaming: false });
    await nextTick();

    expect(cancelAnimationFrame).toHaveBeenCalledWith(pendingId);
    expect(rafQueue.size).toBe(0);
    expect(wrapper.html()).toContain('buffered-final');
  });

  it('cancels pending rAF on unmount', async () => {
    const wrapper = mount(MarkdownView, {
      props: { content: 'initial', streaming: true },
    });

    nowMs += 5;
    await wrapper.setProps({ content: 'pending' });
    expect(rafQueue.size).toBe(1);
    const pendingId = Array.from(rafQueue.keys())[0];

    wrapper.unmount();
    expect(cancelAnimationFrame).toHaveBeenCalledWith(pendingId);
    expect(rafQueue.size).toBe(0);
  });
});
