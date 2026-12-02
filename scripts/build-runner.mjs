#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const tag = process.env.SANDBOX_RUNNER_IMAGE || 'codecraft-runner:latest';
console.log(`[build-runner] Building L2 runner image (${tag}, without embedded problems)...`);

const res = spawnSync('docker', ['build', '-f', 'runner/Dockerfile', '-t', tag, '.'], {
  cwd: root,
  stdio: 'inherit',
  shell: process.platform === 'win32',
});
process.exit(res.status ?? 1);
