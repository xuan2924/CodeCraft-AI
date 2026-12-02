import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import type { ModelConfig, SkillItem } from '@/lib/types';
import SettingsView from './SettingsView.vue';

const apiMocks = vi.hoisted(() => ({
  authApi: {
    me: vi.fn(),
    logout: vi.fn(),
    listUsers: vi.fn(),
  },
  modelApi: {
    listPersonal: vi.fn(),
    usage: vi.fn(),
    listPlatform: vi.fn(),
    createPersonal: vi.fn(),
    updatePersonal: vi.fn(),
    deletePersonal: vi.fn(),
    testPersonal: vi.fn(),
    upsertPlatform: vi.fn(),
    testPlatform: vi.fn(),
  },
  skillApi: {
    list: vi.fn(),
    create: vi.fn(),
    update: vi.fn(),
    remove: vi.fn(),
  },
}));

vi.mock('@/lib/api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/lib/api')>();
  return {
    ...actual,
    authApi: apiMocks.authApi,
    modelApi: apiMocks.modelApi,
    skillApi: apiMocks.skillApi,
  };
});

const passthrough = { template: '<div><slot /></div>' };

function skill(overrides: Partial<SkillItem> = {}): SkillItem {
  return {
    id: 'skill-1',
    name: 'java-perf',
    description: 'JVM performance notes',
    content: 'Use primitive arrays',
    enabled: true,
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  };
}

function model(overrides: Partial<ModelConfig> = {}): ModelConfig {
  return {
    id: 'model-1',
    scope: 'PERSONAL',
    roleBinding: null,
    name: 'Local Model',
    preset: 'OPENAI',
    protocol: 'OPENAI_CHAT',
    baseUrl: 'http://127.0.0.1:9/v1',
    modelId: 'gpt-4o-mini',
    apiKeyMasked: 'sk-****1234',
    contextWindow: 128000,
    maxOutputTokens: 4096,
    thinkingMode: 'OFF',
    reasoningEffort: null,
    thinkingBudgetTokens: null,
    temperature: null,
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  };
}

async function mountSettings() {
  const pinia = createPinia();

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'dashboard', component: { template: '<div />' } },
      { path: '/settings', name: 'settings', component: { template: '<div />' } },
      { path: '/login', name: 'login', component: { template: '<div />' } },
    ],
  });
  await router.push('/settings');
  await router.isReady();

  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 0 } } });
  const wrapper = mount(SettingsView, {
    global: {
      plugins: [pinia, router, [VueQueryPlugin, { queryClient }]],
      stubs: {
        TabsRoot: passthrough,
        TabsList: passthrough,
        TabsTrigger: passthrough,
        TabsContent: passthrough,
      },
    },
  });
  await flushPromises();
  return wrapper;
}

describe('SettingsView', () => {
  beforeEach(() => {
    apiMocks.authApi.me.mockResolvedValue({ id: 'user-1', username: 'root', role: 'ADMIN' });
    apiMocks.modelApi.listPersonal.mockResolvedValue([]);
    apiMocks.modelApi.usage.mockResolvedValue({
      totalCalls: 0,
      inputTokens: 0,
      cachedTokens: 0,
      outputTokens: 0,
    });
    apiMocks.skillApi.list.mockResolvedValue([]);
    apiMocks.modelApi.listPlatform.mockResolvedValue([]);
    apiMocks.authApi.listUsers.mockResolvedValue([]);
  });

  it('renders explicit empty states for every admin and personal section', async () => {
    const wrapper = await mountSettings();

    expect(wrapper.text()).toContain('暂无个人模型配置');
    expect(wrapper.text()).toContain('暂无 Skill');
    expect(wrapper.text()).toContain('暂无平台角色模型配置');
    expect(wrapper.text()).toContain('暂无成员');
  });

  it('surfaces test and delete failures and labels icon-only actions', async () => {
    apiMocks.modelApi.listPersonal.mockResolvedValue([model()]);
    apiMocks.modelApi.testPersonal.mockRejectedValue(new Error('探测请求失败'));
    apiMocks.modelApi.deletePersonal.mockRejectedValue(new Error('删除请求失败'));

    const wrapper = await mountSettings();

    const testButton = wrapper.get('button[aria-label="测试模型 Local Model 的连通性"]');
    expect(testButton.attributes('type')).toBe('button');
    await testButton.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('探测请求失败');

    const deleteButton = wrapper.get('button[aria-label="删除模型配置 Local Model"]');
    expect(deleteButton.attributes('type')).toBe('button');
    await deleteButton.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('删除请求失败');
  });

  it('edits an existing skill through PUT with labelled fields', async () => {
    apiMocks.skillApi.list.mockResolvedValue([skill()]);
    apiMocks.skillApi.update.mockResolvedValue(skill({ name: 'java-perf-v2', description: 'updated' }));

    const wrapper = await mountSettings();
    expect(wrapper.find('label[for="skill-name"]').exists()).toBe(true);
    expect(wrapper.find('label[for="skill-description"]').exists()).toBe(true);
    expect(wrapper.find('label[for="skill-content"]').exists()).toBe(true);

    await wrapper.get('button[aria-label="编辑 Skill java-perf"]').trigger('click');
    await wrapper.get('#skill-name').setValue('java-perf-v2');
    await wrapper.get('#skill-description').setValue('updated');
    const skillForm = wrapper.findAll('form').find((form) => form.find('#skill-name').exists());
    await skillForm!.trigger('submit');
    await flushPromises();

    expect(apiMocks.skillApi.update).toHaveBeenCalledWith(
      'skill-1',
      expect.objectContaining({ name: 'java-perf-v2', description: 'updated', enabled: true }),
    );
    expect(apiMocks.skillApi.create).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain('Skill 已更新');
  });

  it('toggles the enabled flag through PUT', async () => {
    apiMocks.skillApi.list.mockResolvedValue([skill()]);
    apiMocks.skillApi.update.mockResolvedValue(skill({ enabled: false }));

    const wrapper = await mountSettings();
    await wrapper.get('input[aria-label="启用 Skill java-perf"]').setValue(false);
    await flushPromises();

    expect(apiMocks.skillApi.update).toHaveBeenCalledWith(
      'skill-1',
      expect.objectContaining({ name: 'java-perf', enabled: false }),
    );
  });

  it('prevents duplicate skill submissions while a save is in flight', async () => {
    let resolveCreate!: (value: SkillItem) => void;
    apiMocks.skillApi.create.mockImplementation(
      () => new Promise<SkillItem>((resolve) => { resolveCreate = resolve; }),
    );

    const wrapper = await mountSettings();
    await wrapper.get('#skill-name').setValue('concurrency');
    await wrapper.get('#skill-description').setValue('thread notes');
    await wrapper.get('#skill-content').setValue('body');
    const skillForm = wrapper.findAll('form').find((form) => form.find('#skill-name').exists());

    await skillForm!.trigger('submit');
    await skillForm!.trigger('submit');
    expect(apiMocks.skillApi.create).toHaveBeenCalledTimes(1);

    resolveCreate(skill({ id: 'skill-2', name: 'concurrency' }));
    await flushPromises();
  });

  it('surfaces skill deletion failures', async () => {
    apiMocks.skillApi.list.mockResolvedValue([skill()]);
    apiMocks.skillApi.remove.mockRejectedValue(new Error('删除 Skill 请求失败'));

    const wrapper = await mountSettings();
    await wrapper.get('button[aria-label="删除 Skill java-perf"]').trigger('click');
    await flushPromises();

    expect(wrapper.text()).toContain('删除 Skill 请求失败');
  });

  it('saves the platform form independently, clears the api key and shows the sync probe result', async () => {
    apiMocks.modelApi.upsertPlatform.mockResolvedValue({
      config: model({ scope: 'PLATFORM', roleBinding: 'INTERVIEWER', name: 'INTERVIEWER' }),
      probe: { ok: true, latencyMs: 42, modelId: 'gpt-4o-mini', preview: 'OK', error: null },
    });

    const wrapper = await mountSettings();

    const platformForm = wrapper
      .findAll('form')
      .find((form) => form.find('[aria-label="平台模型 API Key"]').exists());
    expect(platformForm).toBeDefined();

    await platformForm!.get('[aria-label="平台模型 API Key"]').setValue('sk-platform-secret-1234');
    await platformForm!.trigger('submit');
    await flushPromises();

    expect(apiMocks.modelApi.upsertPlatform).toHaveBeenCalledWith(
      'INTERVIEWER',
      expect.objectContaining({ apiKey: 'sk-platform-secret-1234' }),
    );
    expect(apiMocks.modelApi.createPersonal).not.toHaveBeenCalled();
    expect((platformForm!.get('[aria-label="平台模型 API Key"]').element as HTMLInputElement).value).toBe('');
    expect(wrapper.text()).toContain('连通成功 (42 ms): OK');
  });
});
