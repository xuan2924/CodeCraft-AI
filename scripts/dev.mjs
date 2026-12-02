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
    if (eq <= 0) continue;
    const key = trimmed.slice(0, eq).trim();
    if (!key || key in env) continue;
    let val = trimmed.slice(eq + 1).trim();
    if (val.length >= 2 && ((val.startsWith("'") && val.endsWith("'")) || (val.startsWith('"') && val.endsWith('"')))) {
      val = val.slice(1, -1);
    }
    env[key] = val;
  }
}

if (!env.POSTGRES_PASSWORD) {
  console.error('[dev] POSTGRES_PASSWORD is required. Copy .env.example to .env and set POSTGRES_PASSWORD (and BOOTSTRAP_ADMIN_PASSWORD for first-time admin bootstrap).');
  process.exit(1);
}
if (!env.APP_ENCRYPTION_KEY && !env.SPRING_PROFILES_ACTIVE) {
  env.SPRING_PROFILES_ACTIVE = 'dev';
}
if (!env.BOOTSTRAP_ADMIN_PASSWORD) {
  console.warn('[dev] BOOTSTRAP_ADMIN_PASSWORD is unset; initial admin creation will be skipped if the database is empty.');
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
