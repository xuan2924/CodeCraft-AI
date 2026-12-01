#!/usr/bin/env node
import { spawn } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const env = { ...process.env };
const envPath = resolve(root, '.env');
if (existsSync(envPath)) {
  for (const line of readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq > 0 && !(trimmed.slice(0, eq) in env)) {
      env[trimmed.slice(0, eq).trim()] = trimmed.slice(eq + 1).trim();
    }
  }
}

const isWin = process.platform === 'win32';
const run = (cmd, args, cwd, label) => {
  const child = spawn(cmd, args, { cwd, env, stdio: 'inherit', shell: isWin });
  child.on('exit', (code) => {
    if (code && code !== 0) {
      console.error(`[${label}] exited with code ${code}`);
    }
  });
  return child;
};

console.log('[dev] Starting PostgreSQL + Redis via docker compose...');
const compose = spawn('docker', ['compose', 'up', '-d', 'postgres', 'redis'], {
  cwd: root,
  env,
  stdio: 'inherit',
  shell: isWin,
});

compose.on('exit', (code) => {
  if (code !== 0) {
    console.warn('[dev] docker compose up failed (is Docker running?). Continuing with local services...');
  }
  const procs = [
    run('go', ['run', './cmd/sandbox'], resolve(root, 'backend/sandbox'), 'sandbox'),
    run('mvn', ['spring-boot:run', '-q'], resolve(root, 'backend/server'), 'java'),
    run('npm', ['run', 'dev'], resolve(root, 'frontend'), 'web'),
  ];
  const shutdown = () => {
    console.log('\n[dev] Stopping child processes...');
    for (const p of procs) {
      try {
        p.kill('SIGTERM');
      } catch {
        // ignore
      }
    }
    process.exit(0);
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
});
