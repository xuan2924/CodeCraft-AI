#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const isWin = process.platform === 'win32';
const quick = process.argv.includes('--quick');

function execStep(title, cmd, args, cwd) {
  console.log(`\n=== ${title} ===`);
  const res = spawnSync(cmd, args, { cwd, stdio: 'inherit', shell: isWin });
  if (res.status !== 0) {
    console.error(`FAILED: ${title}`);
    process.exit(res.status ?? 1);
  }
}

function countLoc(dir, exts, skip = () => false) {
  let lines = 0;
  let files = 0;
  function walk(cur) {
    for (const entry of readdirSync(cur, { withFileTypes: true })) {
      const full = join(cur, entry.name);
      if (skip(full, entry.name)) continue;
      if (entry.isDirectory()) {
        walk(full);
      } else if (exts.includes(extname(entry.name))) {
        files++;
        lines += readFileSync(full, 'utf8').split(/\r?\n/).length;
      }
    }
  }
  walk(dir);
  return { files, lines };
}

// 1. Java checkstyle + compile + unit tests
execStep('Java Server (checkstyle + unit tests)', 'mvn', ['-q', 'test'], resolve(root, 'backend/server'));

// 2. Go vet + unit tests + build
execStep('Go Sandbox (vet + unit tests)', 'go', ['test', './...'], resolve(root, 'backend/sandbox'));
execStep('Go Sandbox (vet)', 'go', ['vet', './...'], resolve(root, 'backend/sandbox'));

// 3. Frontend typecheck + lint + unit tests + production build
execStep('Frontend (typecheck)', 'npm', ['run', 'typecheck'], resolve(root, 'frontend'));
execStep('Frontend (lint)', 'npm', ['run', 'lint'], resolve(root, 'frontend'));
execStep('Frontend (unit tests)', 'npm', ['run', 'test:unit'], resolve(root, 'frontend'));
if (!quick || process.argv.includes('--build')) {
  execStep('Frontend (production build)', 'npm', ['run', 'build'], resolve(root, 'frontend'));
  const indexHtml = readFileSync(resolve(root, 'frontend/dist/index.html'), 'utf8');
  const match = indexHtml.match(/src="\/assets\/([^"]+\.js)"/);
  if (match) {
    const entryFile = match[1];
    const kb = statSync(resolve(root, 'frontend/dist/assets', entryFile)).size / 1024;
    console.log(`Frontend entry chunk ${entryFile}: ${kb.toFixed(1)} KB (budget <= 300 KB)`);
    if (kb > 300) {
      console.error(`Entry bundle ${kb.toFixed(1)} KB exceeds 300 KB budget!`);
      process.exit(1);
    }
  }
}

// 4. Production LOC audit
const javaStats = countLoc(resolve(root, 'backend/server/src/main/java'), ['.java']);
const sqlStats = countLoc(resolve(root, 'backend/server/src/main/resources/db'), ['.sql']);
const goStats = countLoc(resolve(root, 'backend/sandbox'), ['.go'], (f, n) =>
  n === 'gen' || n.endsWith('_test.go'));
const runnerStats = countLoc(resolve(root, 'runner'), ['.java']);
const protoStats = countLoc(resolve(root, 'backend/proto'), ['.proto']);
const feStats = countLoc(resolve(root, 'frontend/src'), ['.ts', '.vue', '.css'], (f, n) =>
  n.endsWith('.test.ts'));
const scriptStats = countLoc(resolve(root, 'scripts'), ['.mjs']);

const totalLoc = javaStats.lines + sqlStats.lines + goStats.lines + runnerStats.lines
  + protoStats.lines + feStats.lines + scriptStats.lines;

console.log('\n=== Production LOC Audit ===');
console.table([
  { module: 'Java Server', ...javaStats },
  { module: 'SQL Migrations', ...sqlStats },
  { module: 'Go Sandbox (handwritten)', ...goStats },
  { module: 'L2 Hot Runner', ...runnerStats },
  { module: 'Proto Contract', ...protoStats },
  { module: 'Vue 3 Frontend', ...feStats },
  { module: 'Scripts', ...scriptStats },
  { module: 'TOTAL', files: javaStats.files + sqlStats.files + goStats.files + runnerStats.files + protoStats.files + feStats.files + scriptStats.files, lines: totalLoc },
]);

if (totalLoc > 23000) {
  console.error(`Total production LOC (${totalLoc}) exceeded 23,000 budget!`);
  process.exit(1);
}
console.log(`\nALL VERIFICATION CHECKS PASSED (Total prod LOC: ${totalLoc}).`);
