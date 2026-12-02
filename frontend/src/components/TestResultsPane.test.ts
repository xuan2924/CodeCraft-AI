import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import TestResultsPane from './TestResultsPane.vue';
import type { TestRunItem } from '@/lib/types';

function makeRun(overrides: Partial<TestRunItem> = {}): TestRunItem {
  return {
    id: 'run-1',
    target: 'BASE',
    revision: 1,
    state: 'PASSED',
    passedCount: 1,
    failedCount: 0,
    errorCount: 0,
    skippedCount: 0,
    compileMs: 12,
    testMs: 34,
    compileErrors: [],
    cases: [],
    output: '',
    startedAt: '2026-01-01T00:00:00Z',
    finishedAt: '2026-01-01T00:00:01Z',
    ...overrides,
  };
}

describe('TestResultsPane', () => {
  it('renders "-" instead of "0 ms" when state is RUNNING or timings are missing', () => {
    const runningRun = makeRun({
      id: 'run-running',
      state: 'RUNNING',
      compileMs: 0,
      testMs: 0,
      finishedAt: null,
      cases: [{ name: 'pendingCase', status: 'PASSED', message: '', durationMs: 0 }],
    });

    const wrapper = mount(TestResultsPane, {
      props: { runs: [runningRun], liveOutput: '' },
    });

    const text = wrapper.text();
    expect(text).toContain('编译 -');
    expect(text).toContain('单测 -');
    expect(text).not.toContain('0 ms');
  });

  it('renders real "0 ms" when finished and "-" when timing fields are nullish', () => {
    const zeroMsRun = makeRun({
      id: 'run-zero',
      state: 'PASSED',
      compileMs: 0,
      testMs: 0,
      cases: [
        { name: 'fastCase', status: 'PASSED', message: '', durationMs: 0 },
        {
          name: 'missingDurCase',
          status: 'PASSED',
          message: '',
          durationMs: undefined as unknown as number,
        },
      ],
    });

    const wrapper = mount(TestResultsPane, {
      props: { runs: [zeroMsRun], liveOutput: '' },
    });

    const text = wrapper.text();
    expect(text).toContain('编译 0 ms');
    expect(text).toContain('单测 0 ms');
    const caseDurations = wrapper.findAll('[data-testid="case-duration"]').map((el) => el.text());
    expect(caseDurations).toEqual(['0 ms', '-']);

    const missingRun = makeRun({
      id: 'run-missing',
      state: 'PASSED',
      compileMs: null as unknown as number,
      testMs: undefined as unknown as number,
    });
    const missingWrapper = mount(TestResultsPane, {
      props: { runs: [missingRun], liveOutput: '' },
    });
    expect(missingWrapper.text()).toContain('编译 -');
    expect(missingWrapper.text()).toContain('单测 -');
  });

  it('does not render red failure icon for SKIPPED test cases', () => {
    const run = makeRun({
      skippedCount: 1,
      cases: [
        { name: 'skippedCase', status: 'SKIPPED', message: 'disabled', durationMs: 0 },
        { name: 'failedCase', status: 'FAILED', message: 'boom', durationMs: 5 },
      ],
    });

    const wrapper = mount(TestResultsPane, {
      props: { runs: [run], liveOutput: '' },
    });

    const caseRows = wrapper.findAll('[data-testid="test-case-row"]');
    expect(caseRows).toHaveLength(2);
    expect(caseRows[0].find('.text-rose-400').exists()).toBe(false);
    expect(caseRows[0].find('[data-testid="icon-skipped"]').exists()).toBe(true);
    expect(caseRows[1].find('.text-rose-400').exists()).toBe(true);
  });

  it('sets type="button" and aria-current on history buttons', async () => {
    const run1 = makeRun({ id: 'run-1', revision: 1 });
    const run2 = makeRun({ id: 'run-2', revision: 2 });

    const wrapper = mount(TestResultsPane, {
      props: { runs: [run1, run2], liveOutput: '' },
    });

    const buttons = wrapper.findAll('aside button');
    expect(buttons).toHaveLength(2);
    for (const btn of buttons) {
      expect(btn.attributes('type')).toBe('button');
    }
    expect(buttons[0].attributes('aria-current')).toBe('true');
    expect(buttons[1].attributes('aria-current')).toBeUndefined();

    await buttons[1].trigger('click');
    expect(buttons[0].attributes('aria-current')).toBeUndefined();
    expect(buttons[1].attributes('aria-current')).toBe('true');
  });
});
