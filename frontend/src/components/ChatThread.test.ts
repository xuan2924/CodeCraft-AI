import { flushPromises, mount } from '@vue/test-utils';
import { describe, expect, it, vi } from 'vitest';
import ChatThread from './ChatThread.vue';
import type { PendingApproval } from '@/lib/types';

const pendingApproval: PendingApproval = {
  approvalId: 'ap-1',
  conversationId: 'conv-1',
  taskId: 'task-1',
  toolName: 'edit_file',
  args: { path: 'src/main/java/Cart.java' },
};

describe('ChatThread BTW bring-back', () => {
  it('offers bring-back only for assistant items and emits their conclusion', async () => {
    const wrapper = mount(ChatThread, {
      props: {
        allowBringBack: true,
        items: [
          { id: 'u1', role: 'USER', content: 'side question' },
          { id: 'a1', role: 'ASSISTANT', content: 'use a Map here' },
        ],
      },
    });

    const buttons = wrapper.findAll('button').filter((button) => button.text().includes('带回主线'));
    expect(buttons).toHaveLength(1);
    expect(buttons[0].attributes('aria-label')).toBe('将 BTW 回复带回主线：use a Map here');

    await buttons[0].trigger('click');
    expect(wrapper.emitted('bringBack')).toEqual([['use a Map here']]);
  });

  it('hides bring-back actions when the feature is not enabled', () => {
    const wrapper = mount(ChatThread, {
      props: {
        items: [{ id: 'a1', role: 'ASSISTANT', content: 'answer' }],
      },
    });

    expect(wrapper.findAll('button').filter((button) => button.text().includes('带回主线'))).toHaveLength(0);
  });
});

describe('ChatThread approval card', () => {
  it('emits the user rejection reason with the approval id', async () => {
    const wrapper = mount(ChatThread, {
      props: { items: [], pendingApproval },
    });

    await wrapper.find('#approval-reject-reason').setValue('keep the legacy structure');
    const rejectButton = wrapper.findAll('button').find((button) => button.text().includes('拒绝'));
    expect(rejectButton).toBeTruthy();
    await rejectButton!.trigger('click');

    expect(wrapper.emitted('reject')).toEqual([['ap-1', 'keep the legacy structure']]);
    expect(wrapper.emitted('approve')).toBeUndefined();
  });

  it('emits an empty reason when rejecting without input and clears it afterwards', async () => {
    const wrapper = mount(ChatThread, {
      props: { items: [], pendingApproval },
    });

    const input = wrapper.find('#approval-reject-reason');
    await input.setValue('temporary reason');
    await wrapper.findAll('button').find((button) => button.text().includes('拒绝'))!.trigger('click');
    expect(wrapper.emitted('reject')).toEqual([['ap-1', 'temporary reason']]);
    expect((input.element as HTMLInputElement).value).toBe('');

    await wrapper.findAll('button').find((button) => button.text().includes('拒绝'))!.trigger('click');
    expect(wrapper.emitted('reject')?.[1]).toEqual(['ap-1', '']);
  });
});

describe('ChatThread accessibility and streaming scroll', () => {
  it('labels the composer textarea and the follow-up cancel control', () => {
    const wrapper = mount(ChatThread, {
      props: {
        items: [],
        placeholder: '输入指令',
        followups: [
          {
            id: 'f-1',
            conversationId: 'conv-1',
            prompt: '继续补充边界测试',
            state: 'QUEUED',
            createdAt: '2026-12-01T00:00:00Z',
          },
        ],
      },
    });

    expect(wrapper.find('textarea').attributes('aria-label')).toBe('输入指令');
    const cancel = wrapper.find('button[aria-label*="取消跟进"]');
    expect(cancel.exists()).toBe(true);
  });

  it('coalesces streaming autoscroll into a single animation frame', async () => {
    const frames: FrameRequestCallback[] = [];
    const raf = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((callback) => {
      frames.push(callback);
      return frames.length;
    });
    const cancel = vi.spyOn(window, 'cancelAnimationFrame').mockImplementation(() => undefined);
    const wrapper = mount(ChatThread, {
      props: { items: [], streamingText: 'a' },
      global: { stubs: { MarkdownView: true } },
    });
    raf.mockClear();
    frames.length = 0;

    await wrapper.setProps({ streamingText: 'ab' });
    await flushPromises();
    await wrapper.setProps({ streamingText: 'abc' });
    await flushPromises();

    expect(raf).toHaveBeenCalledTimes(1);
    wrapper.unmount();
    expect(cancel).toHaveBeenCalledWith(1);
  });
});
