import { flushPromises, mount } from '@vue/test-utils';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import TerminalPane from './TerminalPane.vue';

const terminalMock = vi.hoisted(() => {
  const instances: FakeTerminal[] = [];
  class FakeTerminal {
    cols = 100;
    rows = 16;
    open = vi.fn();
    clear = vi.fn();
    write = vi.fn();
    writeln = vi.fn();
    dispose = vi.fn();
    resize = vi.fn();
    onData = vi.fn();
    constructor() {
      instances.push(this);
    }
  }
  return { instances, FakeTerminal };
});

vi.mock('@xterm/xterm', () => ({ Terminal: terminalMock.FakeTerminal }));
vi.mock('@xterm/xterm/css/xterm.css', () => ({}));

interface FakeCloseEvent {
  code: number;
  reason: string;
}

class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeWebSocket[] = [];

  readonly url: string;
  readyState = FakeWebSocket.CONNECTING;
  sent: string[] = [];
  onopen: (() => void) | null = null;
  onmessage: ((ev: { data: string }) => void) | null = null;
  onerror: (() => void) | null = null;
  onclose: ((ev: FakeCloseEvent) => void) | null = null;

  constructor(url: string) {
    this.url = url;
    FakeWebSocket.instances.push(this);
  }

  send(data: string) {
    this.sent.push(data);
  }

  close() {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.({ code: 1000, reason: '' });
  }

  simulateOpen() {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.();
  }

  simulateMessage(payload: unknown) {
    this.onmessage?.({ data: JSON.stringify(payload) });
  }

  simulateServerClose(code: number, reason = '') {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.({ code, reason });
  }
}

class FakeResizeObserver {
  observe = vi.fn();
  disconnect = vi.fn();
  unobserve = vi.fn();
}

function latestSocket(): FakeWebSocket {
  const socket = FakeWebSocket.instances.at(-1);
  if (!socket) throw new Error('no WebSocket created');
  return socket;
}

function sentPayloads(socket: FakeWebSocket): Array<Record<string, unknown>> {
  return socket.sent.map((raw) => JSON.parse(raw) as Record<string, unknown>);
}

async function mountPane(overrides: Partial<{ controlToken: string; active: boolean; exerciseId: string }> = {}) {
  const wrapper = mount(TerminalPane, {
    props: {
      exerciseId: 'ex-1',
      controlToken: 'tok-1',
      active: true,
      ...overrides,
    },
  });
  await flushPromises();
  return wrapper;
}

describe('TerminalPane', () => {
  beforeEach(() => {
    FakeWebSocket.instances = [];
    terminalMock.instances.length = 0;
    vi.stubGlobal('WebSocket', FakeWebSocket);
    vi.stubGlobal('ResizeObserver', FakeResizeObserver);
  });

  it('sends the control token in the first auth frame, never in the URL', async () => {
    const wrapper = await mountPane();
    const socket = latestSocket();

    expect(socket.url).toContain('/api/exercises/ex-1/terminal');
    expect(socket.url).not.toContain('controlToken');
    expect(socket.url).not.toContain('tok-1');

    socket.simulateOpen();
    const frames = sentPayloads(socket);
    expect(frames).toHaveLength(1);
    expect(frames[0]).toMatchObject({
      type: 'auth',
      controlToken: 'tok-1',
      cols: 100,
      rows: 16,
    });

    socket.simulateMessage({ type: 'opened' });
    await flushPromises();
    expect(wrapper.get('[role="status"]').text()).toContain('已连接');
  });

  it('does not open a socket when unmounted before the lazy terminal chunk resolves', async () => {
    const wrapper = mount(TerminalPane, {
      props: { exerciseId: 'ex-1', controlToken: 'tok-1', active: true },
    });
    wrapper.unmount();
    await flushPromises();

    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(terminalMock.instances).toHaveLength(0);
  });

  it('reconnects with a fresh auth frame when the control token changes and detaches old handlers', async () => {
    const wrapper = await mountPane();
    const first = latestSocket();
    first.simulateOpen();
    expect(sentPayloads(first)[0]).toMatchObject({ type: 'auth', controlToken: 'tok-1' });

    await wrapper.setProps({ controlToken: 'tok-2' });
    await flushPromises();

    expect(first.onopen).toBeNull();
    expect(first.onmessage).toBeNull();
    expect(first.onclose).toBeNull();
    expect(first.readyState).toBe(FakeWebSocket.CLOSED);
    expect(FakeWebSocket.instances).toHaveLength(2);

    const second = latestSocket();
    second.simulateOpen();
    expect(sentPayloads(second)[0]).toMatchObject({ type: 'auth', controlToken: 'tok-2' });
  });

  it('tears down the socket and reports accessibly when the tab loses control', async () => {
    const wrapper = await mountPane();
    const socket = latestSocket();
    socket.simulateOpen();

    await wrapper.setProps({ active: false, controlToken: '' });
    await flushPromises();

    expect(socket.readyState).toBe(FakeWebSocket.CLOSED);
    expect(wrapper.get('[role="status"]').text()).toContain('已断开');
    expect(wrapper.get('[role="alert"]').text()).toContain('控制权');
    expect(wrapper.get('[role="region"]').attributes('aria-label')).toBe('开发容器终端');
    expect(wrapper.find('button[aria-label="重连终端"]').exists()).toBe(true);
    expect(wrapper.find('button[aria-label="同步文件变更"]').exists()).toBe(true);
  });

  it('clears the terminal and reconnects when the exercise changes', async () => {
    const wrapper = await mountPane();
    const first = latestSocket();
    first.simulateOpen();
    const term = terminalMock.instances[0];

    await wrapper.setProps({ exerciseId: 'ex-2' });
    await flushPromises();

    expect(term.clear).toHaveBeenCalled();
    expect(FakeWebSocket.instances).toHaveLength(2);
    expect(latestSocket().url).toContain('/api/exercises/ex-2/terminal');
  });

  it('shows server kick messages and reconnects from the button', async () => {
    const wrapper = await mountPane();
    const first = latestSocket();
    first.simulateOpen();
    first.simulateMessage({ type: 'kicked', message: '控制权已被其他标签页接管' });
    await flushPromises();

    expect(wrapper.get('[role="status"]').text()).toContain('已断开');
    expect(wrapper.get('[role="alert"]').text()).toContain('接管');

    await wrapper.get('button[aria-label="重连终端"]').trigger('click');
    await flushPromises();
    expect(FakeWebSocket.instances).toHaveLength(2);
  });

  it('ignores a late close from a superseded socket', async () => {
    const wrapper = await mountPane();
    const first = latestSocket();
    first.simulateOpen();

    await wrapper.setProps({ controlToken: 'tok-2' });
    await flushPromises();
    const second = latestSocket();
    second.simulateOpen();

    // The old socket's handlers were detached, so its close cannot mutate the new connection state.
    first.simulateServerClose(1006, 'stale');
    await flushPromises();

    expect(wrapper.get('[role="status"]').text()).toContain('连接中');
  });
});
