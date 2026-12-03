#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { basename, dirname, extname, join, relative, resolve, sep } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const isWin = process.platform === 'win32';
const quick = process.argv.includes('--quick');
const docsMode = process.argv.includes('--docs');

const currentDocs = [
  'AGENTS.md',
  'README.md',
  'GLOSSARY.md',
  'docs/README.md',
  'docs/agents/domain.md',
  'docs/agents/issue-tracker.md',
  'docs/agents/risk-first-delivery.md',
  'docs/agents/triage-labels.md',
  'backend/AGENTS.md',
  'frontend/AGENTS.md',
  'docs/adr/0001-copilot-application-owned-loop.md',
  'docs/adr/0009-persistence-and-schema-boundaries.md',
  'docs/design/architecture.md',
  'docs/design/copilot-loop-and-tools.md',
  'docs/design/interview-evaluation.md',
  'docs/design/model-access-and-security.md',
  'docs/design/task-recovery-and-realtime.md',
  'docs/design/web-ide-and-toolchain.md',
  'docs/design/workspace-and-sandbox.md',
  'docs/verification-evidence-ledger.md',
];

const currentAllowed = new Set([...currentDocs, 'docs/agents/gpt-codex.md']);

const retiredPaths = [
  'docs/mynote/index.html',
  'docs/mynote/interview-grilling-bank.md',
  'docs/mynote/note.md',
  'docs/mynote/stage-0-backbone.html',
  'docs/mynote/stage-1-copilot-loop.html',
  'docs/mynote/stage-2-async-budget.html',
  'docs/mynote/stage-3-concurrency-sandbox.html',
  'docs/mynote/stage-4-security-interviewer.html',
  'docs/mynote/stage-theme.css',
  'docs/architecture-defense-and-tradeoffs.md',
  'docs/cursor-demo-playbook.md',
  'docs/interview-backend-agent-evidence.md',
  'docs/interview-failure-drills.md',
  'docs/interview-mastery-map.md',
  'docs/interview-source-walkthrough.md',
  'docs/evolution/01-foundation.md',
  'docs/evolution/02-copilot-loop.md',
  'docs/evolution/03-agent-experience.md',
  'docs/evolution/04-interview-ui.md',
  'docs/evolution/05-minimal-tools-depth.md',
  'docs/evolution/06-cas-harness-and-golden-path.md',
  'docs/evolution/07-execution-attribution-and-family-budget.md',
  'docs/evolution/08-v3-refactor.md',
];

const retiredBasenames = [
  'architecture-defense-and-tradeoffs.md',
  'cursor-demo-playbook.md',
  'interview-backend-agent-evidence.md',
  'interview-failure-drills.md',
  'interview-mastery-map.md',
  'interview-source-walkthrough.md',
];

const bannedTerms = [
  'ai.codecraft.modules',
  'gateEpoch',
  'hostEpoch',
  'meterEpoch',
  'X-Operation-Credential',
  'test-execution.mjs',
  'test-tracer.mjs',
  'clean-docker-images.mjs',
  'publish-problem.mjs',
  'validate-problem.mjs',
  'generate-proto.ps1',
  'verify.mjs --all',
  '512 MiB',
  'V63',
  'V64',
  'V74',
  'workspace.proto',
  'layoutStore',
  'useTaskStream',
  'tokens.ts',
  'src/routes.ts',
  'src/api/',
  'PAUSING',
  'PAUSED',
  'RESUMING',
  'CLOSING',
  'FINAL_TESTING',
];

function listMarkdown(dir) {
  const abs = resolve(root, dir);
  if (!existsSync(abs)) return [];
  const out = [];
  const walk = (cur) => {
    for (const entry of readdirSync(cur, { withFileTypes: true })) {
      const full = join(cur, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith('.md')) out.push(relative(root, full).replaceAll(sep, '/'));
    }
  };
  walk(abs);
  return out.sort();
}

function listFiles(dir, ...exts) {
  const abs = resolve(root, dir);
  if (!existsSync(abs)) return [];
  const out = [];
  const walk = (cur) => {
    for (const entry of readdirSync(cur, { withFileTypes: true })) {
      const full = join(cur, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (exts.includes(extname(entry.name))) out.push(relative(root, full).replaceAll(sep, '/'));
    }
  };
  walk(abs);
  return out.sort();
}

function fileIndex() {
  const index = new Map();
  const skip = new Set(['.git', 'node_modules', 'target', 'dist', 'build', '.runtime', '.tools']);
  const walk = (cur) => {
    for (const entry of readdirSync(cur, { withFileTypes: true })) {
      if (skip.has(entry.name)) continue;
      const full = join(cur, entry.name);
      if (entry.isDirectory()) walk(full);
      else {
        if (!index.has(entry.name)) index.set(entry.name, []);
        index.get(entry.name).push(full);
      }
    }
  };
  walk(root);
  return index;
}

function lineOf(text, index) {
  return text.slice(0, index).split(/\r?\n/).length;
}

function runDocsChecks() {
  const errors = [];
  const fail = (file, line, message) => errors.push({ file, line, message });
  const read = (rel) => readFileSync(resolve(root, rel), 'utf8');
  const scanned = new Set();

  // 1. Design docs and the evidence ledger are CURRENT (no status marker); evolution
  // notes must carry a HISTORICAL/STALE marker. ADRs use frontmatter.
  for (const rel of listMarkdown('docs/design')) {
    scanned.add(rel);
    if (!currentDocs.includes(rel)) fail(rel, 1, 'docs/design 文档必须列入 CURRENT 清单');
  }
  const statusDocs = [
    ...listMarkdown('docs/evolution'),
    ...listMarkdown('docs/experiments'),
  ];
  for (const rel of statusDocs) {
    scanned.add(rel);
    const text = read(rel);
    if (!/文档状态：(STALE|SUPERSEDED|HISTORICAL)/.test(text)) {
      fail(rel, 1, '缺少 STALE/SUPERSEDED/HISTORICAL 状态标记');
    }
  }

  for (const rel of listMarkdown('docs/adr')) {
    scanned.add(rel);
    const text = read(rel);
    const fm = text.match(/^---\r?\n([\s\S]*?)\r?\n---/);
    if (!fm) {
      fail(rel, 1, '缺少 frontmatter');
      continue;
    }
    const frontmatter = fm[1];
    const status = frontmatter.match(/^status:\s*(\S+)/m)?.[1];
    if (!status) {
      fail(rel, 1, 'frontmatter 缺少 status');
      continue;
    }
    if (status === 'superseded') {
      if (!/^superseded-by:\s*\S+/m.test(frontmatter)) fail(rel, 1, 'superseded 缺少 superseded-by');
      if (!text.includes('本文决策已被 v3 架构取代')) fail(rel, 1, 'superseded 缺少正文说明');
    } else if (status === 'accepted') {
      const v3 = frontmatter.match(/^v3:\s*(\S+)/m)?.[1];
      if (!v3 || !['current', 'amended'].includes(v3)) fail(rel, 1, 'accepted 缺少 v3: current|amended');
    } else {
      fail(rel, 1, `未知 ADR status: ${status}`);
    }
  }

  // 2. Local Markdown links in CURRENT docs must resolve and point to CURRENT docs.
  for (const rel of currentDocs) {
    scanned.add(rel);
    const text = read(rel);
    const linkRe = /\[[^\]]*\]\(([^)]+)\)/g;
    let match;
    while ((match = linkRe.exec(text)) !== null) {
      const target = match[1].trim();
      if (/^(https?:|mailto:|file:)/i.test(target) || target.startsWith('#') || target.startsWith('<')) continue;
      const clean = target.split('#')[0];
      if (!clean) continue;
      const abs = resolve(dirname(join(root, rel)), clean);
      const relTarget = relative(root, abs).replaceAll(sep, '/');
      if (!existsSync(abs)) {
        fail(rel, lineOf(text, match.index), `链接目标不存在: ${target}`);
        continue;
      }
      if (clean.endsWith('.md') && !currentAllowed.has(relTarget)) {
        fail(rel, lineOf(text, match.index), `CURRENT 文档链接到非 CURRENT 文档: ${relTarget}`);
      }
    }
  }

  // 3. Backticked repo paths in CURRENT docs must exist.
  const index = fileIndex();
  const knownExt = new Set([
    '.java', '.go', '.ts', '.vue', '.mjs', '.sql', '.proto', '.yml', '.yaml',
    '.json', '.md', '.ps1', '.sh', '.cmd', '.css', '.html', '.xml',
  ]);
  for (const rel of currentDocs) {
    const text = read(rel);
    const tickRe = /`([^`\r\n]+)`/g;
    let match;
    while ((match = tickRe.exec(text)) !== null) {
      const token = match[1].trim();
      if (!token || /[\s*<>{}$=?#]/.test(token) || token.includes('://') || token.endsWith('/')) continue;
      if (!knownExt.has(extname(token))) continue;
      if (token.includes('/')) {
        const fromRoot = resolve(root, token);
        const fromDoc = resolve(dirname(join(root, rel)), token);
        if (!existsSync(fromRoot) && !existsSync(fromDoc)) {
          fail(rel, lineOf(text, match.index), `反引号路径不存在: ${token}`);
        }
      } else if (!index.has(basename(token))) {
        fail(rel, lineOf(text, match.index), `反引号文件不存在: ${token}`);
      }
    }
  }

  // 4. Stale identifiers must not appear in CURRENT authority docs.
  for (const rel of currentDocs) {
    const text = read(rel);
    const lower = text.toLowerCase();
    for (const term of bannedTerms) {
      const needle = term.toLowerCase();
      let from = 0;
      while ((from = lower.indexOf(needle, from)) !== -1) {
        fail(rel, lineOf(text, from), `出现旧标识: ${term}`);
        from += needle.length;
      }
    }
  }

  // 5. Retired interview files must be absent and unreferenced by CURRENT docs.
  for (const rel of retiredPaths) {
    if (existsSync(resolve(root, rel))) fail(rel, 1, '退役文件仍存在');
  }
  const experimentsDir = resolve(root, 'docs/experiments');
  if (existsSync(experimentsDir) && readdirSync(experimentsDir).length > 0) {
    fail('docs/experiments', 1, 'v2 实验证据已清退，不要恢复');
  }
  for (const rel of currentDocs) {
    const text = read(rel);
    if (text.includes('docs/mynote/')) fail(rel, 1, '引用了退役目录 docs/mynote/');
    for (const retiredPath of retiredPaths) {
      if (text.includes(retiredPath)) fail(rel, 1, `引用了退役文件: ${retiredPath}`);
    }
    for (const name of retiredBasenames) {
      if (text.includes(name)) fail(rel, 1, `引用了退役文件: ${name}`);
    }
  }

  // 6. Backend dependency/import boundaries and virtual threads.
  const pom = read('backend/server/pom.xml').toLowerCase();
  for (const dep of ['mybatis', 'spring-boot-starter-amqp', 'spring-rabbit', 'rabbitmq', 'pdfbox', 'archunit']) {
    if (pom.includes(dep)) fail('backend/server/pom.xml', 1, `禁用依赖: ${dep}`);
  }
  for (const rel of listFiles('backend/server/src/main/java', '.java')) {
    const text = read(rel);
    for (const imp of ['org.apache.ibatis', 'org.springframework.amqp', 'com.rabbitmq', 'org.pdfbox', 'com.tngtech.archunit']) {
      if (text.includes(imp)) fail(rel, 1, `禁用导入: ${imp}`);
    }
  }
  const appYml = read('backend/server/src/main/resources/application.yml');
  if (!/threads:\s*\r?\n\s*virtual:\s*\r?\n\s*enabled:\s*true/.test(appYml)) {
    fail('backend/server/src/main/resources/application.yml', 1, '缺少 spring.threads.virtual.enabled: true');
  }

  // 7. Frontend network primitives are restricted to the reviewed entry points.
  const networkAllow = new Set([
    'frontend/src/lib/api.ts',
    'frontend/src/lib/sse.ts',
    'frontend/src/components/TerminalPane.vue',
  ]);
  for (const rel of listFiles('frontend/src', '.ts', '.vue')) {
    if (rel.endsWith('.test.ts') || rel.endsWith('.spec.ts')) continue;
    const text = read(rel);
    for (const pattern of ['fetch(', 'new EventSource(', 'new WebSocket(']) {
      if (text.includes(pattern) && !networkAllow.has(rel)) {
        fail(rel, 1, `网络原语只允许在 ${[...networkAllow].join(', ')}: ${pattern}`);
      }
    }
  }

  // 8. Script references in CURRENT docs must exist.
  for (const rel of currentDocs) {
    const text = read(rel);
    const scriptRe = /scripts\/[A-Za-z0-9_./-]+\.(?:mjs|ps1|sh)/g;
    let match;
    while ((match = scriptRe.exec(text)) !== null) {
      if (!existsSync(resolve(root, match[0]))) fail(rel, lineOf(text, match.index), `脚本不存在: ${match[0]}`);
    }
  }

  const sorted = errors.sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line);
  for (const error of sorted) {
    console.log(`[check-docs] FAIL ${error.file}:${error.line} ${error.message}`);
  }
  console.log(`\n[check-docs] ${sorted.length} error(s), ${scanned.size} docs scanned`);
  return sorted.length === 0 ? 0 : 1;
}

// Windows .cmd wrappers (npm, mvnw) need cmd.exe; native .exe tools run without a shell.
function windowsCmd(cmd, args) {
  if (!isWin) return { cmd, args };
  if (cmd === 'npm') return { cmd: 'cmd.exe', args: ['/d', '/s', '/c', 'npm', ...args] };
  if (cmd === './mvnw') return { cmd: 'cmd.exe', args: ['/d', '/s', '/c', '.\\mvnw.cmd', ...args] };
  return { cmd, args };
}

function runStep(title, cmd, args, cwd) {
  console.log(`\n=== ${title} ===`);
  const invocation = windowsCmd(cmd, args);
  const res = spawnSync(invocation.cmd, invocation.args, { cwd, stdio: 'inherit' });
  if (res.error) {
    console.error(`FAILED: ${title}: ${res.error.message}`);
    return 1;
  }
  if (res.status !== 0) {
    console.error(`FAILED: ${title}`);
    return res.status ?? 1;
  }
  return 0;
}

function execStep(title, cmd, args, cwd) {
  const status = runStep(title, cmd, args, cwd);
  if (status !== 0) process.exit(status);
}

function versionDirs(repo, artifact) {
  const dir = join(repo, artifact);
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => entry.name)
    .sort((a, b) => b.localeCompare(a, undefined, { numeric: true }));
}

function jarIn(repo, artifact, version) {
  const dir = join(repo, artifact, version);
  if (!existsSync(dir)) return null;
  const jar = readdirSync(dir).find((name) =>
    name.endsWith('.jar') && !name.endsWith('-sources.jar') && !name.endsWith('-javadoc.jar'));
  return jar ? join(dir, jar) : null;
}

// runner/JunitForkRunner.java compiles against the JUnit Platform API. The Docker
// image pins JUNIT_VERSION; use the same version from the local Maven repo (the
// Java step above already resolved it) and fall back to the newest 1.x set.
function runnerClasspath() {
  const repo = process.env.MAVEN_REPO_LOCAL || join(homedir(), '.m2', 'repository');
  const pinned = readFileSync(join(root, 'runner/Dockerfile'), 'utf8').match(/ARG\s+JUNIT_VERSION=([\d.]+)/)?.[1];
  const artifacts = ['junit-platform-launcher', 'junit-platform-engine', 'junit-platform-commons'];
  const candidates = versionDirs(repo, 'org/junit/platform/junit-platform-launcher')
    .filter((version) => version.startsWith('1.'));
  if (pinned && !candidates.includes(pinned)) candidates.unshift(pinned);
  let platform = null;
  for (const version of candidates) {
    const jars = artifacts.map((artifact) => jarIn(repo, `org/junit/platform/${artifact}`, version));
    if (jars.every(Boolean)) {
      platform = jars;
      break;
    }
  }
  if (!platform) return null;
  const extras = ['org/opentest4j/opentest4j', 'org/apiguardian/apiguardian-api']
    .map((artifact) => versionDirs(repo, artifact).map((version) => jarIn(repo, artifact, version)).find(Boolean))
    .filter(Boolean);
  return [...platform, ...extras].join(isWin ? ';' : ':');
}

function compileRunnerSources() {
  const sources = listFiles('runner', '.java');
  if (sources.length === 0) {
    console.error('No runner/*.java sources found to compile.');
    process.exit(1);
  }
  const classpath = runnerClasspath();
  if (!classpath) {
    console.error('Could not locate JUnit Platform jars in the local Maven repository (run the Java step first).');
    process.exit(1);
  }
  const outDir = mkdtempSync(join(tmpdir(), 'codecraft-runner-'));
  let status;
  try {
    status = runStep(
      'L2 Hot Runner (javac compile)',
      'javac',
      ['--release', '21', '-proc:none', '-encoding', 'UTF-8', '-cp', classpath, '-d', outDir, ...sources],
      root,
    );
  } finally {
    rmSync(outDir, { recursive: true, force: true });
  }
  if (status !== 0) process.exit(status);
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

if (docsMode) {
  process.exit(runDocsChecks());
}

// 1. Java checkstyle + compile + unit tests
execStep('Java Server (checkstyle + unit tests)', './mvnw', ['-q', 'test'], resolve(root, 'backend/server'));

// 2. L2 runner sources compile against the pinned JUnit Platform API
compileRunnerSources();

// 3. Go unit tests + vet
execStep('Go Sandbox (unit tests)', 'go', ['test', './...'], resolve(root, 'backend/sandbox'));
execStep('Go Sandbox (vet)', 'go', ['vet', './...'], resolve(root, 'backend/sandbox'));

// 4. Frontend typecheck + lint + unit tests + production build
execStep('Frontend (typecheck)', 'npm', ['run', 'typecheck'], resolve(root, 'frontend'));
execStep('Frontend (lint)', 'npm', ['run', 'lint'], resolve(root, 'frontend'));
execStep('Frontend (unit tests)', 'npm', ['run', 'test:unit'], resolve(root, 'frontend'));
if (!quick || process.argv.includes('--build')) {
  execStep('Frontend (production build)', 'npm', ['run', 'build'], resolve(root, 'frontend'));
  const indexHtml = readFileSync(resolve(root, 'frontend/dist/index.html'), 'utf8');
  const match = indexHtml.match(/src="\/assets\/([^"]+\.js)"/);
  if (!match) {
    console.error('Could not find the frontend entry chunk in frontend/dist/index.html; the 300 KB budget cannot be verified.');
    process.exit(1);
  }
  const entryPath = resolve(root, 'frontend/dist/assets', match[1]);
  if (!existsSync(entryPath)) {
    console.error(`Frontend entry chunk ${match[1]} is missing from frontend/dist/assets; the 300 KB budget cannot be verified.`);
    process.exit(1);
  }
  const kb = statSync(entryPath).size / 1024;
  console.log(`Frontend entry chunk ${match[1]}: ${kb.toFixed(1)} KB (budget <= 300 KB)`);
  if (kb > 300) {
    console.error(`Entry bundle ${kb.toFixed(1)} KB exceeds 300 KB budget!`);
    process.exit(1);
  }
}

// 5. Production LOC audit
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
