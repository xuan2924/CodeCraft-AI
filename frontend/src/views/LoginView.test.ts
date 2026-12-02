import { VueQueryPlugin } from '@tanstack/vue-query';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AUTH_ME_QUERY_KEY } from '@/lib/auth';
import { authApi } from '@/lib/api';
import { queryClient } from '@/lib/queryClient';
import type { UserInfo } from '@/lib/types';
import LoginView from './LoginView.vue';

const routerMocks = vi.hoisted(() => ({
  push: vi.fn(),
  route: { query: {} as Record<string, unknown> },
}));

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: routerMocks.push }),
  useRoute: () => routerMocks.route,
}));

const alice: UserInfo = { id: 'u-1', username: 'alice', role: 'USER' };

function mountLogin() {
  const pinia = createPinia();
  setActivePinia(pinia);
  return mount(LoginView, {
    global: { plugins: [pinia, [VueQueryPlugin, { queryClient }]] },
  });
}

async function fillAndSubmit(wrapper: ReturnType<typeof mountLogin>, username = 'alice', password = 'password123') {
  await wrapper.get('#login-username').setValue(username);
  await wrapper.get('#login-password').setValue(password);
  await wrapper.get('form').trigger('submit');
  await flushPromises();
}

describe('LoginView', () => {
  beforeEach(() => {
    routerMocks.push.mockReset();
    routerMocks.route.query = {};
    queryClient.clear();
  });

  it('starts with an empty username instead of a hardcoded admin default', () => {
    const wrapper = mountLogin();

    expect((wrapper.get('#login-username').element as HTMLInputElement).value).toBe('');
    expect((wrapper.get('#login-password').element as HTMLInputElement).value).toBe('');
  });

  it('associates labels with inputs and announces errors through role=alert', async () => {
    const wrapper = mountLogin();

    expect(wrapper.get('label[for="login-username"]').text()).toContain('用户名');
    expect(wrapper.get('label[for="login-password"]').text()).toContain('密码');

    vi.spyOn(authApi, 'login').mockRejectedValue(new Error('用户名或密码错误'));
    await fillAndSubmit(wrapper);

    expect(wrapper.get('[role="alert"]').text()).toContain('用户名或密码错误');
  });

  it('navigates to the named dashboard route and caches the authenticated user in TanStack Query', async () => {
    const loginSpy = vi.spyOn(authApi, 'login').mockResolvedValue(alice);
    const wrapper = mountLogin();

    await fillAndSubmit(wrapper);

    expect(loginSpy).toHaveBeenCalledWith('alice', 'password123');
    expect(routerMocks.push).toHaveBeenCalledWith({ name: 'dashboard' });
    expect(queryClient.getQueryData(AUTH_ME_QUERY_KEY)).toEqual(alice);
  });

  it('honours a safe in-app redirect target', async () => {
    routerMocks.route.query = { redirect: '/exercises/ex-1' };
    vi.spyOn(authApi, 'login').mockResolvedValue(alice);
    const wrapper = mountLogin();

    await fillAndSubmit(wrapper);

    expect(routerMocks.push).toHaveBeenCalledWith('/exercises/ex-1');
  });

  it('rejects protocol-relative redirect targets and falls back to the named dashboard route', async () => {
    routerMocks.route.query = { redirect: '//evil.example/phish' };
    vi.spyOn(authApi, 'login').mockResolvedValue(alice);
    const wrapper = mountLogin();

    await fillAndSubmit(wrapper);

    expect(routerMocks.push).toHaveBeenCalledWith({ name: 'dashboard' });
  });
});
