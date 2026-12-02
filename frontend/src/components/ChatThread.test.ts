import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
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
