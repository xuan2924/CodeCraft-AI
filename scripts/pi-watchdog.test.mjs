import test from 'node:test';
import assert from 'node:assert/strict';
import { tick, message } from './pi-watchdog.mjs';

for (const status of ['idle', 'done', 'working', 'blocked', 'unknown']) {
  test(`status ${status}`, () => {
    const calls = [];
    tick('target', (args) => {
      calls.push(args);
      return { result: { agent: { agent: 'pi', agent_status: status } } };
    });
    assert.deepEqual(calls[0], ['agent', 'get', 'target']);
    assert.equal(calls.length, ['idle', 'done'].includes(status) ? 2 : 1);
    if (calls.length === 2) assert.deepEqual(calls[1], ['agent', 'prompt', 'target', message]);
  });
}
test('reject missing or replaced agent', () => {
  for (const agent of [undefined, { agent: 'codex', agent_status: 'idle' }]) {
    assert.throws(() => tick('target', () => ({ result: { agent } })));
  }
});
test('ambiguous send failure is not retried', () => {
  let calls = 0;
  assert.throws(() => tick('target', () => {
    calls++;
    if (calls === 2) throw new Error('timeout');
    return { result: { agent: { agent: 'pi', agent_status: 'idle' } } };
  }), /timeout/);
  assert.equal(calls, 2);
});
