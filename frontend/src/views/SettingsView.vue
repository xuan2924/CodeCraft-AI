<script setup lang="ts">
import { CheckCircle2, Plus, Trash2, Zap } from '@lucide/vue';
import { useQuery, useQueryClient } from '@tanstack/vue-query';
import { TabsContent, TabsList, TabsRoot, TabsTrigger } from 'reka-ui';
import { computed, reactive, ref } from 'vue';
import AppHeader from '@/components/AppHeader.vue';
import { authApi, modelApi, skillApi } from '@/lib/api';
import { meQueryOptions } from '@/lib/auth';
import type { ModelProtocol, SkillItem, TestConnectionResult } from '@/lib/types';

const { data: me } = useQuery(meQueryOptions);
const qc = useQueryClient();
const notice = ref('');
const testResult = ref<Record<string, TestConnectionResult>>({});

const { data: models } = useQuery({ queryKey: ['models'], queryFn: modelApi.listPersonal });
const { data: usage } = useQuery({ queryKey: ['usage'], queryFn: () => modelApi.usage() });
const { data: skills } = useQuery({ queryKey: ['skills'], queryFn: skillApi.list });
const { data: platformModels } = useQuery({
  queryKey: ['platform-models'],
  queryFn: modelApi.listPlatform,
  enabled: () => me.value?.role === 'ADMIN',
});
const { data: users } = useQuery({
  queryKey: ['admin-users'],
  queryFn: authApi.listUsers,
  enabled: () => me.value?.role === 'ADMIN',
});

const modelForm = reactive({
  name: '',
  preset: 'OPENAI',
  protocol: 'OPENAI_CHAT' as ModelProtocol,
  baseUrl: 'https://api.openai.com/v1',
  modelId: 'gpt-4o-mini',
  apiKey: '',
  contextWindow: 128000,
  maxOutputTokens: 8192,
  thinkingMode: 'OFF' as 'OFF' | 'ON',
});

const platformForm = reactive({
  name: '',
  preset: 'OPENAI',
  protocol: 'OPENAI_CHAT' as ModelProtocol,
  baseUrl: 'https://api.openai.com/v1',
  modelId: 'gpt-4o-mini',
  apiKey: '',
});

const skillForm = reactive({ name: '', description: '', content: '', enabled: true });
const skillSaving = ref(false);
const skillEditingId = ref<string | null>(null);
const skillPending = reactive<Record<string, boolean>>({});
const userForm = reactive({ username: '', password: '', role: 'USER' as 'USER' | 'ADMIN' });
const platformRole = ref<'INTERVIEWER' | 'EVALUATOR'>('INTERVIEWER');
const platformTestKey = computed(() => `platform:${platformRole.value}`);

function failedProbe(message: string): TestConnectionResult {
  return { ok: false, latencyMs: 0, modelId: '', preview: null, error: message };
}

function probeNotice(prefix: string, probe: TestConnectionResult): string {
  return probe.ok
    ? `${prefix}；连通成功 (${probe.latencyMs} ms)${probe.preview ? `: ${probe.preview}` : ''}`
    : `${prefix}；连通失败: ${probe.error ?? '未知错误'}`;
}

async function addModel() {
  notice.value = '';
  try {
    const result = await modelApi.createPersonal({ ...modelForm });
    modelForm.name = '';
    modelForm.apiKey = '';
    await qc.invalidateQueries({ queryKey: ['models'] });
    notice.value = probeNotice('模型配置已加密保存（AES-256-GCM）', result.probe);
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '保存失败';
  }
}

async function deleteModel(id: string) {
  notice.value = '';
  try {
    await modelApi.deletePersonal(id);
    const remaining = { ...testResult.value };
    delete remaining[id];
    testResult.value = remaining;
    await qc.invalidateQueries({ queryKey: ['models'] });
    notice.value = '模型配置已删除';
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '删除模型失败';
  }
}

async function testModel(id: string) {
  notice.value = '';
  try {
    testResult.value = { ...testResult.value, [id]: await modelApi.testPersonal(id) };
  } catch (err) {
    testResult.value = {
      ...testResult.value,
      [id]: failedProbe(err instanceof Error ? err.message : '测试连通失败'),
    };
  }
}

async function savePlatformModel() {
  notice.value = '';
  try {
    const result = await modelApi.upsertPlatform(platformRole.value, {
      ...platformForm,
      name: platformForm.name || platformRole.value,
    });
    platformForm.apiKey = '';
    await qc.invalidateQueries({ queryKey: ['platform-models'] });
    notice.value = probeNotice(`平台角色 ${platformRole.value} 模型已更新`, result.probe);
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '保存失败';
  }
}

async function testPlatformModel() {
  notice.value = '';
  try {
    testResult.value = {
      ...testResult.value,
      [platformTestKey.value]: await modelApi.testPlatform(platformRole.value),
    };
  } catch (err) {
    testResult.value = {
      ...testResult.value,
      [platformTestKey.value]: failedProbe(err instanceof Error ? err.message : '测试连通失败'),
    };
  }
}

function resetSkillForm() {
  skillForm.name = '';
  skillForm.description = '';
  skillForm.content = '';
  skillForm.enabled = true;
}

function editSkill(skill: SkillItem) {
  notice.value = '';
  skillEditingId.value = skill.id;
  skillForm.name = skill.name;
  skillForm.description = skill.description;
  skillForm.content = skill.content;
  skillForm.enabled = skill.enabled;
}

function cancelEditSkill() {
  skillEditingId.value = null;
  resetSkillForm();
}

async function saveSkill() {
  if (skillSaving.value) return;
  notice.value = '';
  skillSaving.value = true;
  try {
    if (skillEditingId.value) {
      await skillApi.update(skillEditingId.value, { ...skillForm });
      notice.value = 'Skill 已更新';
    } else {
      await skillApi.create({ ...skillForm });
      notice.value = 'Skill 已保存，将在 Copilot 对话中渐进式注入';
    }
    skillEditingId.value = null;
    resetSkillForm();
    await qc.invalidateQueries({ queryKey: ['skills'] });
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '保存 Skill 失败';
  } finally {
    skillSaving.value = false;
  }
}

async function toggleSkill(skill: SkillItem) {
  if (skillPending[skill.id]) return;
  notice.value = '';
  skillPending[skill.id] = true;
  try {
    await skillApi.update(skill.id, {
      name: skill.name,
      description: skill.description,
      content: skill.content,
      enabled: !skill.enabled,
    });
    await qc.invalidateQueries({ queryKey: ['skills'] });
    notice.value = skill.enabled ? `Skill ${skill.name} 已停用` : `Skill ${skill.name} 已启用`;
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '切换 Skill 状态失败';
  } finally {
    delete skillPending[skill.id];
  }
}

async function deleteSkill(id: string) {
  if (skillPending[id]) return;
  notice.value = '';
  skillPending[id] = true;
  try {
    await skillApi.remove(id);
    if (skillEditingId.value === id) cancelEditSkill();
    await qc.invalidateQueries({ queryKey: ['skills'] });
    notice.value = 'Skill 已删除';
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '删除 Skill 失败';
  } finally {
    delete skillPending[id];
  }
}

async function addUser() {
  notice.value = '';
  try {
    await authApi.createUser(userForm.username, userForm.password, userForm.role);
    userForm.username = '';
    userForm.password = '';
    await qc.invalidateQueries({ queryKey: ['admin-users'] });
    notice.value = '用户已创建';
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '创建用户失败';
  }
}
</script>

<template>
  <div class="flex min-h-screen flex-col bg-slate-950">
    <AppHeader />
    <main class="mx-auto w-full max-w-5xl flex-1 p-6">
      <div
        v-if="notice"
        role="status"
        aria-live="polite"
        class="mb-4 rounded-lg border border-indigo-500/40 bg-indigo-950/30 px-4 py-2 text-xs text-indigo-200"
      >
        {{ notice }}
      </div>

      <TabsRoot default-value="models">
        <TabsList class="mb-5 flex gap-1 border-b border-slate-800 pb-2 text-xs">
          <TabsTrigger
            value="models"
            class="rounded-md px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
          >
            个人模型与用量
          </TabsTrigger>
          <TabsTrigger
            value="skills"
            class="rounded-md px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
          >
            渐进式 Skills
          </TabsTrigger>
          <TabsTrigger
            v-if="me?.role === 'ADMIN'"
            value="platform"
            class="rounded-md px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
          >
            平台角色模型
          </TabsTrigger>
          <TabsTrigger
            v-if="me?.role === 'ADMIN'"
            value="users"
            class="rounded-md px-3 py-1.5 text-slate-400 data-[state=active]:bg-slate-800 data-[state=active]:text-white"
          >
            成员管理
          </TabsTrigger>
        </TabsList>

        <TabsContent
          value="models"
          class="space-y-6"
        >
          <div
            v-if="usage"
            class="grid grid-cols-4 gap-3 text-xs"
          >
            <div class="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
              <div class="text-slate-400">
                总调用次数
              </div>
              <div class="mt-1 font-mono text-lg text-white">
                {{ usage.totalCalls }}
              </div>
            </div>
            <div class="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
              <div class="text-slate-400">
                Input Tokens
              </div>
              <div class="mt-1 font-mono text-lg text-white">
                {{ usage.inputTokens.toLocaleString() }}
              </div>
            </div>
            <div class="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
              <div class="text-slate-400">
                Cached Tokens
              </div>
              <div class="mt-1 font-mono text-lg text-emerald-300">
                {{ usage.cachedTokens.toLocaleString() }}
              </div>
            </div>
            <div class="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
              <div class="text-slate-400">
                Output Tokens
              </div>
              <div class="mt-1 font-mono text-lg text-white">
                {{ usage.outputTokens.toLocaleString() }}
              </div>
            </div>
          </div>

          <form
            class="grid gap-3 rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-xs md:grid-cols-3"
            @submit.prevent="addModel"
          >
            <input
              v-model="modelForm.name"
              required
              aria-label="个人模型配置名称"
              placeholder="配置名称（如 DeepSeek V3）"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
            <select
              v-model="modelForm.protocol"
              aria-label="个人模型协议"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
              <option value="OPENAI_CHAT">
                OPENAI_CHAT
              </option>
              <option value="OPENAI_RESPONSES">
                OPENAI_RESPONSES
              </option>
              <option value="ANTHROPIC">
                ANTHROPIC
              </option>
            </select>
            <input
              v-model="modelForm.modelId"
              required
              aria-label="个人模型 modelId"
              placeholder="modelId"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
            <input
              v-model="modelForm.baseUrl"
              required
              aria-label="个人模型 Base URL"
              placeholder="Base URL"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white md:col-span-2"
            >
            <input
              v-model="modelForm.apiKey"
              required
              type="password"
              aria-label="个人模型 API Key"
              placeholder="API Key (AES-GCM 加密存储)"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
            <button
              type="submit"
              class="flex items-center justify-center gap-1 rounded-lg bg-indigo-600 px-3 py-2 font-medium text-white hover:bg-indigo-500"
            >
              <Plus class="h-3.5 w-3.5" /> 添加个人模型
            </button>
          </form>

          <div class="space-y-2">
            <div
              v-for="m in models"
              :key="m.id"
              class="flex items-center justify-between rounded-xl border border-slate-800 bg-slate-900/60 p-3.5 text-xs"
            >
              <div>
                <div class="font-semibold text-white">
                  {{ m.name }} <span class="ml-2 font-mono text-indigo-300">{{ m.modelId }}</span>
                </div>
                <div class="mt-0.5 text-slate-400">
                  {{ m.protocol }} · {{ m.baseUrl }} · Key {{ m.apiKeyMasked }}
                </div>
                <div
                  v-if="testResult[m.id]"
                  class="mt-1 text-[11px]"
                  :class="testResult[m.id].ok ? 'text-emerald-400' : 'text-rose-400'"
                >
                  {{ testResult[m.id].ok ? `连通成功 (${testResult[m.id].latencyMs} ms): ${testResult[m.id].preview}` : testResult[m.id].error }}
                </div>
              </div>
              <div class="flex items-center gap-2">
                <button
                  type="button"
                  :aria-label="`测试模型 ${m.name} 的连通性`"
                  class="flex items-center gap-1 rounded border border-slate-700 px-2.5 py-1 text-slate-200 hover:bg-slate-800"
                  @click="testModel(m.id)"
                >
                  <Zap class="h-3.5 w-3.5 text-amber-400" /> 测连通
                </button>
                <button
                  type="button"
                  :aria-label="`删除模型配置 ${m.name}`"
                  class="rounded border border-slate-700 p-1.5 text-slate-400 hover:text-rose-400"
                  @click="deleteModel(m.id)"
                >
                  <Trash2 class="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
            <div
              v-if="models && models.length === 0"
              class="rounded-xl border border-dashed border-slate-800 p-4 text-center text-slate-500"
            >
              暂无个人模型配置
            </div>
          </div>
        </TabsContent>

        <TabsContent
          value="skills"
          class="space-y-5"
        >
          <form
            class="space-y-3 rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-xs"
            @submit.prevent="saveSkill"
          >
            <div class="grid gap-3 md:grid-cols-2">
              <label
                for="skill-name"
                class="flex flex-col gap-1"
              >
                <span class="text-slate-400">Skill 名称</span>
                <input
                  id="skill-name"
                  v-model="skillForm.name"
                  required
                  aria-label="Skill 名称"
                  placeholder="Skill 名称（如 java-concurrency）"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
              <label
                for="skill-description"
                class="flex flex-col gap-1"
              >
                <span class="text-slate-400">简短描述</span>
                <input
                  id="skill-description"
                  v-model="skillForm.description"
                  required
                  aria-label="Skill 简短描述"
                  placeholder="简短描述（注入系统提示词元数据）"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
            </div>
            <label
              for="skill-content"
              class="flex flex-col gap-1"
            >
              <span class="text-slate-400">Markdown 指令内容</span>
              <textarea
                id="skill-content"
                v-model="skillForm.content"
                required
                rows="4"
                aria-label="Skill Markdown 指令内容"
                placeholder="完整 Markdown 指令内容（Copilot 按需调用 read_skill 读取）"
                class="w-full rounded border border-slate-700 bg-slate-950 p-3 text-white"
              />
            </label>
            <div class="flex flex-wrap items-center gap-2">
              <button
                type="submit"
                :disabled="skillSaving"
                class="rounded-lg bg-indigo-600 px-4 py-2 font-medium text-white hover:bg-indigo-500 disabled:opacity-40"
              >
                {{ skillSaving ? '保存中…' : skillEditingId ? '保存 Skill 修改' : '创建 Skill' }}
              </button>
              <button
                v-if="skillEditingId"
                type="button"
                aria-label="取消编辑 Skill"
                class="rounded border border-slate-700 px-3 py-2 text-slate-300 hover:bg-slate-800"
                @click="cancelEditSkill"
              >
                取消编辑
              </button>
            </div>
          </form>

          <div class="space-y-2">
            <div
              v-for="s in skills"
              :key="s.id"
              class="flex items-start justify-between rounded-xl border border-slate-800 bg-slate-900/60 p-3.5 text-xs"
            >
              <div>
                <div class="font-semibold text-white">
                  {{ s.name }}
                  <span
                    class="ml-2 rounded px-1.5 py-0.5 text-[10px]"
                    :class="s.enabled ? 'bg-emerald-500/15 text-emerald-300' : 'bg-slate-800 text-slate-400'"
                  >{{ s.enabled ? '已启用' : '已停用' }}</span>
                </div>
                <div class="text-slate-400">
                  {{ s.description }}
                </div>
              </div>
              <div class="flex items-center gap-2">
                <label class="flex items-center gap-1 text-slate-300">
                  <input
                    type="checkbox"
                    :checked="s.enabled"
                    :disabled="Boolean(skillPending[s.id])"
                    :aria-label="`启用 Skill ${s.name}`"
                    @change="toggleSkill(s)"
                  >
                  <span>启用</span>
                </label>
                <button
                  type="button"
                  :aria-label="`编辑 Skill ${s.name}`"
                  class="rounded border border-slate-700 px-2 py-1 text-slate-300 hover:bg-slate-800"
                  @click="editSkill(s)"
                >
                  编辑
                </button>
                <button
                  type="button"
                  :disabled="Boolean(skillPending[s.id])"
                  :aria-label="`删除 Skill ${s.name}`"
                  class="rounded border border-slate-700 p-1.5 text-slate-400 hover:text-rose-400 disabled:opacity-40"
                  @click="deleteSkill(s.id)"
                >
                  <Trash2 class="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
            <div
              v-if="skills && skills.length === 0"
              class="rounded-xl border border-dashed border-slate-800 p-4 text-center text-slate-500"
            >
              暂无 Skill，创建后可被 Copilot 按需读取
            </div>
          </div>
        </TabsContent>

        <TabsContent
          v-if="me?.role === 'ADMIN'"
          value="platform"
          class="space-y-4 text-xs"
        >
          <form
            class="space-y-3 rounded-xl border border-slate-800 bg-slate-900/60 p-4"
            @submit.prevent="savePlatformModel"
          >
            <div class="grid gap-3 md:grid-cols-3">
              <label class="flex flex-col gap-1">
                <span class="text-slate-400">平台角色</span>
                <select
                  v-model="platformRole"
                  aria-label="平台模型角色"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
                  <option value="INTERVIEWER">
                    INTERVIEWER (面试官)
                  </option>
                  <option value="EVALUATOR">
                    EVALUATOR (评测官)
                  </option>
                </select>
              </label>
              <label class="flex flex-col gap-1">
                <span class="text-slate-400">配置名称（默认使用角色名）</span>
                <input
                  v-model="platformForm.name"
                  aria-label="平台模型配置名称"
                  placeholder="可选"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
              <label class="flex flex-col gap-1">
                <span class="text-slate-400">协议</span>
                <select
                  v-model="platformForm.protocol"
                  aria-label="平台模型协议"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
                  <option value="OPENAI_CHAT">
                    OPENAI_CHAT
                  </option>
                  <option value="OPENAI_RESPONSES">
                    OPENAI_RESPONSES
                  </option>
                  <option value="ANTHROPIC">
                    ANTHROPIC
                  </option>
                </select>
              </label>
              <label class="flex flex-col gap-1 md:col-span-2">
                <span class="text-slate-400">Base URL</span>
                <input
                  v-model="platformForm.baseUrl"
                  required
                  aria-label="平台模型 Base URL"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
              <label class="flex flex-col gap-1">
                <span class="text-slate-400">modelId</span>
                <input
                  v-model="platformForm.modelId"
                  required
                  aria-label="平台模型 modelId"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
              <label class="flex flex-col gap-1 md:col-span-2">
                <span class="text-slate-400">API Key（留空则保留已存密钥）</span>
                <input
                  v-model="platformForm.apiKey"
                  type="password"
                  aria-label="平台模型 API Key"
                  autocomplete="new-password"
                  placeholder="API Key (AES-GCM 加密存储)"
                  class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
                >
              </label>
            </div>
            <div class="flex flex-wrap items-center gap-2">
              <button
                type="submit"
                class="flex items-center gap-1 rounded-lg bg-indigo-600 px-3 py-2 font-medium text-white hover:bg-indigo-500"
              >
                <CheckCircle2 class="h-3.5 w-3.5" /> 保存平台角色模型
              </button>
              <button
                type="button"
                aria-label="测试当前平台角色模型连通性"
                class="flex items-center gap-1 rounded border border-slate-700 px-2.5 py-1.5 text-slate-200 hover:bg-slate-800"
                @click="testPlatformModel"
              >
                <Zap class="h-3.5 w-3.5 text-amber-400" /> 测连通
              </button>
            </div>
            <div
              v-if="testResult[platformTestKey]"
              class="text-[11px]"
              :class="testResult[platformTestKey].ok ? 'text-emerald-400' : 'text-rose-400'"
            >
              {{ testResult[platformTestKey].ok ? `连通成功 (${testResult[platformTestKey].latencyMs} ms): ${testResult[platformTestKey].preview}` : testResult[platformTestKey].error }}
            </div>
          </form>
          <div class="space-y-2">
            <div
              v-for="pm in platformModels"
              :key="pm.id"
              class="rounded-xl border border-slate-800 bg-slate-900/60 p-3.5"
            >
              <div class="font-semibold text-indigo-300">
                {{ pm.roleBinding }} · {{ pm.modelId }}
              </div>
              <div class="text-slate-400">
                {{ pm.protocol }} · {{ pm.baseUrl }} · Key {{ pm.apiKeyMasked }}
              </div>
            </div>
            <div
              v-if="platformModels && platformModels.length === 0"
              class="rounded-xl border border-dashed border-slate-800 p-4 text-center text-slate-500"
            >
              暂无平台角色模型配置
            </div>
          </div>
        </TabsContent>

        <TabsContent
          v-if="me?.role === 'ADMIN'"
          value="users"
          class="space-y-4 text-xs"
        >
          <form
            class="flex flex-wrap gap-2"
            @submit.prevent="addUser"
          >
            <input
              v-model="userForm.username"
              required
              aria-label="新成员用户名"
              placeholder="用户名"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
            <input
              v-model="userForm.password"
              required
              type="password"
              aria-label="新成员初始密码"
              placeholder="初始密码 (>=8位)"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
            <select
              v-model="userForm.role"
              aria-label="新成员角色"
              class="rounded border border-slate-700 bg-slate-950 px-3 py-2 text-white"
            >
              <option value="USER">
                USER
              </option>
              <option value="ADMIN">
                ADMIN
              </option>
            </select>
            <button
              type="submit"
              class="rounded-lg bg-indigo-600 px-4 py-2 font-medium text-white hover:bg-indigo-500"
            >
              新增成员
            </button>
          </form>
          <div class="divide-y divide-slate-800 rounded-xl border border-slate-800 bg-slate-900/50">
            <div
              v-for="u in users"
              :key="u.id"
              class="flex items-center justify-between px-4 py-2.5"
            >
              <div>
                <span class="font-medium text-white">{{ u.username }}</span>
                <span class="ml-2 rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-indigo-300">{{ u.role }}</span>
              </div>
              <span class="text-slate-400">{{ u.disabled ? '已禁用' : '正常' }}</span>
            </div>
            <div
              v-if="users && users.length === 0"
              class="px-4 py-4 text-center text-slate-500"
            >
              暂无成员
            </div>
          </div>
        </TabsContent>
      </TabsRoot>
    </main>
  </div>
</template>
