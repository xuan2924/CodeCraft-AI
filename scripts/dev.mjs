#!/usr/bin/env node
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = resolve(import.meta.dirname, '..');
const isWin = process.platform === 'win32';

// Literal .env parser: no shell expansion. Values may be unquoted, or wrapped in
// single/double quotes so leading/trailing spaces and `#` survive verbatim.
export function parseEnvFile(text, base = {}) {
  const env = { ...base };
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq <= 0) continue;
    const key = trimmed.slice(0, eq).trim();
    if (!key || key in env) continue;
    const raw = trimmed.slice(eq + 1).trim();
    let value;
    if (raw.startsWith("'") || raw.startsWith('"')) {
      const quote = raw[0];
      const end = raw.indexOf(quote, 1);
      value = end === -1 ? raw.slice(1) : raw.slice(1, end);
    } else {
      value = raw.replace(/\s+#.*$/, '').trim();
    }
    env[key] = value;
  }
  return env;
}

// Kill the whole child tree: `cmd.exe` wrappers on Windows, process groups on POSIX.
export function killProcessTree(child, { force = false } = {}) {
  if (!child?.pid) return;
  if (isWin) {
    const args = ['/PID', String(child.pid), '/T'];
    if (force) args.push('/F');
    spawnSync('taskkill', args, { stdio: 'ignore', windowsHide: true });
    return;
  }
  try {
    process.kill(-child.pid, force ? 'SIGKILL' : 'SIGTERM');
  } catch {
    try {
      child.kill(force ? 'SIGKILL' : 'SIGTERM');
    } catch {
      // Process already exited.
    }
  }
}

function main() {
  const envPath = resolve(root, '.env');
  const env = existsSync(envPath)
    ? parseEnvFile(readFileSync(envPath, 'utf8'), process.env)
    : { ...process.env };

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

  const children = new Set();
  let shuttingDown = false;
  let started = false;

  const spawnChild = (file, args, cwd, label, { quiet = false } = {}) => {
    const child = spawn(file, args, {
      cwd,
      env,
      stdio: 'inherit',
      detached: !isWin,
      windowsHide: true,
    });
    children.add(child);
    child.on('exit', (code, signal) => {
      children.delete(child);
      if (!shuttingDown && !quiet && code !== 0 && code !== null) {
        console.error(`[${label}] exited with code ${code}${signal ? ` (${signal})` : ''}`);
      }
    });
    child.on('error', (error) => {
      children.delete(child);
      if (!shuttingDown && !quiet) console.error(`[${label}] failed to start: ${error.message}`);
    });
    return child;
  };

  const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
  const shutdown = async () => {
    if (shuttingDown) {
      for (const child of children) killProcessTree(child, { force: true });
      process.exit(0);
    }
    shuttingDown = true;
    console.log('\n[dev] Stopping child processes...');
    for (const child of children) killProcessTree(child);
    const deadline = Date.now() + 3000;
    while (children.size > 0 && Date.now() < deadline) await sleep(100);
    for (const child of children) killProcessTree(child, { force: true });
    await sleep(100);
    process.exit(0);
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
  process.on('exit', () => {
    if (!shuttingDown) for (const child of children) killProcessTree(child, { force: true });
  });

  const startServices = () => {
    if (started || shuttingDown) return;
    started = true;
    spawnChild('go', ['run', './cmd/sandbox'], resolve(root, 'backend/sandbox'), 'sandbox');
    if (isWin) {
      // .cmd wrappers must run through cmd.exe; arguments stay constant, so no injection surface.
      spawnChild('cmd.exe', ['/d', '/s', '/c', '.\\mvnw.cmd', 'spring-boot:run', '-q'], resolve(root, 'backend/server'), 'java');
      spawnChild('cmd.exe', ['/d', '/s', '/c', 'npm', 'run', 'dev'], resolve(root, 'frontend'), 'web');
    } else {
      spawnChild('./mvnw', ['spring-boot:run', '-q'], resolve(root, 'backend/server'), 'java');
      spawnChild('npm', ['run', 'dev'], resolve(root, 'frontend'), 'web');
    }
  };

  console.log('[dev] Starting PostgreSQL + Redis via docker compose (waiting for health)...');
  const compose = spawnChild('docker', ['compose', 'up', '-d', '--wait', 'postgres', 'redis'], root, 'compose', { quiet: true });
  compose.on('exit', (code) => {
    if (code !== 0 && !shuttingDown) {
      console.warn('[dev] docker compose up failed (is Docker running?). Continuing with local services...');
    }
    startServices();
  });
  compose.on('error', (error) => {
    if (!shuttingDown) {
      console.warn(`[dev] Could not start docker compose: ${error.message}. Continuing with local services...`);
    }
    startServices();
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main();
}
