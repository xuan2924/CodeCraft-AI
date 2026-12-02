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
