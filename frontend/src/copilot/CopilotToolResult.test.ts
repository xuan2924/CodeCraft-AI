import { mount } from '@vue/test-utils';
import { expect, it } from 'vitest';
import CopilotToolResult from './CopilotToolResult.vue';

it.each([
  ['read', '读取文件', '{"code":"OK","path":"src/Main.java","startLine":1,"endLine":20,"totalLines":80,"revision":"3","truncated":true}'],
  ['grep', '代码检索', '{"code":"OK","pattern":"RoundingMode","matchCount":4,"truncated":false}'],
  ['find', '查找文件', '{"code":"OK","pattern":"src/**/*.java","paths":["src/Main.java","src/Tax.java"]}'],
  ['edit', '局部编辑', '{"code":"OK","baseRevision":"3","fileCount":2,"mode":"ASK"}'],
  ['write', '写入文件', '{"code":"OK","path":"src/NewFile.java","fileCount":1,"mode":"AUTO"}'],
  ['view_file', '读取文件', '{"code":"OK","path":"src/Legacy.java"}'],
  ['propose_changes', '整批提案', '{"code":"OK","fileCount":1}'],
])('renders %s tool receipt cleanly with friendly label and metadata chips', (tool, label, payload) => {
  const wrapper = mount(CopilotToolResult, { props: { result: { toolName: tool, callId: 'call_1', body: payload } } });
  expect(wrapper.text()).toContain(tool);
  expect(wrapper.text()).toContain(label);
  expect(wrapper.text()).toContain('OK');
  wrapper.unmount();
});

it('renders hostile payload text safely without HTML execution and expands large payloads in a drawer', () => {
  const large = JSON.stringify({ code: 'OK', path: 'src/Main.java', content: '<script>xss()</script>' + 'a'.repeat(400) });
  const wrapper = mount(CopilotToolResult, { props: { result: { toolName: 'read', callId: 'call_9', body: large } } });
  expect(wrapper.find('script').exists()).toBe(false);
  expect(wrapper.find('details.tool-payload-drawer').exists()).toBe(true);
  expect(wrapper.get('pre').text()).toContain('<script>xss()</script>');
  wrapper.unmount();
});
