import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { connectExerciseSse } from './sse';

type Listener = (ev: MessageEvent) => void;

class FakeEventSource {
  static instances: FakeEventSource[] = [];

  readonly url: string;
  closed = false;
  onerror: ((ev: Event) => void) | null = null;
  private readonly listeners = new Map<string, Listener[]>();

  constructor(url: string) {
    this.url = url;
    FakeEventSource.instances.push(this);
  }

  addEventListener(name: string, listener: Listener) {
    const existing = this.listeners.get(name) ?? [];
    existing.push(listener);
    this.listeners.set(name, existing);
  }

  close() {
    this.closed = true;
  }

  emit(name: string, data: string) {
    for (const listener of this.listeners.get(name) ?? []) {
      listener({ data } as MessageEvent);
    }
  }

  fail() {
    this.onerror?.(new Event('error'));
  }
}

describe('connectExerciseSse', () => {
  beforeEach(() => {
    FakeEventSource.instances = [];
    vi.stubGlobal('EventSource', FakeEventSource);
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('reconnects once with the old timer cleared when error fires repeatedly', () => {
    const subscribe = () => connectExerciseSse('ex-1', vi.fn(), vi.fn(), vi.fn());
    const sub = subscribe();
    const first = FakeEventSource.instances[0];

    first.fail();
    first.fail();

    vi.advanceTimersByTime(500);
    expect(FakeEventSource.instances).toHaveLength(1);

    vi.advanceTimersByTime(500);
    expect(FakeEventSource.instances).toHaveLength(2);
    sub.close();
  });

  it('ignores events, errors and reconnects after close', () => {
    const onStatus = vi.fn();
    const onEvent = vi.fn();
    const onReconnect = vi.fn();
    const sub = connectExerciseSse('ex-1', onStatus, onEvent, onReconnect);
    const source = FakeEventSource.instances[0];

    sub.close();
    expect(onStatus).toHaveBeenLastCalledWith('closed');
    onStatus.mockClear();

    source.emit('connected', '{"ok":true}');
    source.emit('copilot_delta', '{"delta":"late"}');
    source.fail();
    vi.runAllTimers();

    expect(onStatus).not.toHaveBeenCalled();
    expect(onEvent).not.toHaveBeenCalled();
    expect(onReconnect).not.toHaveBeenCalled();
    expect(FakeEventSource.instances).toHaveLength(1);
  });

  it('does not reconnect after close while a reconnect timer is pending', () => {
    const onStatus = vi.fn();
    const sub = connectExerciseSse('ex-1', onStatus, vi.fn(), vi.fn());
    FakeEventSource.instances[0].fail();

    sub.close();
    vi.runAllTimers();

    expect(FakeEventSource.instances).toHaveLength(1);
    expect(onStatus).toHaveBeenLastCalledWith('closed');
  });

  it('invokes onReconnect only after a re-established connection', () => {
    const onReconnect = vi.fn();
    const sub = connectExerciseSse('ex-1', vi.fn(), vi.fn(), onReconnect);

    FakeEventSource.instances[0].emit('connected', '{"ok":true}');
    expect(onReconnect).not.toHaveBeenCalled();

    FakeEventSource.instances[0].fail();
    vi.advanceTimersByTime(500);
    FakeEventSource.instances[1].emit('connected', '{"ok":true}');

    expect(onReconnect).toHaveBeenCalledTimes(1);
    expect(onReconnect.mock.calls[0][0]).toBeDefined();
    sub.close();
  });

  it('parses JSON payloads and falls back to raw text', () => {
    const onEvent = vi.fn();
    const sub = connectExerciseSse('ex-1', vi.fn(), onEvent, vi.fn());
    const source = FakeEventSource.instances[0];

    source.emit('copilot_delta', '{"delta":"hi"}');
    source.emit('copilot_delta', 'not-json');

    expect(onEvent).toHaveBeenNthCalledWith(1, 'copilot_delta', { delta: 'hi' });
    expect(onEvent).toHaveBeenNthCalledWith(2, 'copilot_delta', 'not-json');
    sub.close();
  });
});
