import { VueQueryPlugin } from '@tanstack/vue-query';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent } from 'vue';
import { AUTH_ME_QUERY_KEY } from '@/lib/auth';
import { authApi } from '@/lib/api';
import { queryClient } from '@/lib/queryClient';
import type { UserInfo } from '@/lib/types';
import AppHeader from './AppHeader.vue';

const routerMocks = vi.hoisted(() => ({
  push: vi.fn(),
}));

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: routerMocks.push }),
}));

const RouterLinkStub = defineComponent({
  name: 'RouterLink',
  props: { to: { type: [String, Object], required: true } },
  template: '<a><slot /></a>',
});

const admin: UserInfo = { id: 'u-1', username: 'alice', role: 'ADMIN' };

function mountHeader() {
  const pinia = createPinia();
  setActivePinia(pinia);
  return mount(AppHeader, {
    global: {
      plugins: [pinia, [VueQueryPlugin, { queryClient }]],
      stubs: { RouterLink: RouterLinkStub },
    },
  });
}

describe('AppHeader', () => {
  beforeEach(() => {
    routerMocks.push.mockReset();
    queryClient.clear();
  });

  it('uses named routes for all static navigation targets', async () => {
    const wrapper = mountHeader();
    await flushPromises();

    const targets = wrapper.findAllComponents(RouterLinkStub).map((link) => link.props('to'));

    expect(targets).toContainEqual({ name: 'dashboard' });
    expect(targets).toContainEqual({ name: 'settings' });
    expect(targets.every((target) => typeof target === 'object' && target !== null)).toBe(true);
  });

  it('renders the session user from the TanStack Query cache', async () => {
    queryClient.setQueryData(AUTH_ME_QUERY_KEY, admin);

    const wrapper = mountHeader();
    await flushPromises();

    expect(wrapper.text()).toContain('alice');
    expect(wrapper.text()).toContain('ADMIN');
  });

  it('clears the cached session and navigates to the named login route on logout', async () => {
    queryClient.setQueryData(AUTH_ME_QUERY_KEY, admin);
    vi.spyOn(authApi, 'logout').mockResolvedValue(undefined);

    const wrapper = mountHeader();
    await flushPromises();
    await wrapper.get('button').trigger('click');
    await flushPromises();

    expect(routerMocks.push).toHaveBeenCalledWith({ name: 'login' });
    expect(queryClient.getQueryData(AUTH_ME_QUERY_KEY)).toBeNull();
  });
});
