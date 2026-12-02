export interface SuiteFactSummary {
  state: string;
  passed: number;
  failed: number;
  errors: number;
  skipped: number;
  total: number;
  passRate: number;
  compileMs: number;
  testMs: number;
}

export interface ReportObjectiveSummary {
  problemId: string;
  stageReached: string;
  totalTestRuns: number;
  basePassed: boolean;
  challengePassed: boolean;
  latestBase: SuiteFactSummary | null;
  latestChallenge: SuiteFactSummary | null;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function toNumber(value: unknown, fallback = 0): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function parseSuiteFact(raw: unknown): SuiteFactSummary | null {
  if (!isRecord(raw) || typeof raw.state !== 'string' || raw.state.length === 0) {
    return null;
  }
  const passed = Math.max(0, toNumber(raw.passed, 0));
  const failed = Math.max(0, toNumber(raw.failed, 0));
  const errors = Math.max(0, toNumber(raw.errors, 0));
  const skipped = Math.max(0, toNumber(raw.skipped, 0));
  const derivedTotal = passed + failed + errors + skipped;
  const total = typeof raw.total === 'number' && Number.isFinite(raw.total) ? Math.max(0, raw.total) : derivedTotal;
  const derivedRate = total === 0 ? 0 : Math.round((passed * 1000) / total) / 10;
  const passRate =
    typeof raw.passRate === 'number' && Number.isFinite(raw.passRate) ? raw.passRate : derivedRate;
  return {
    state: raw.state,
    passed,
    failed,
    errors,
    skipped,
    total,
    passRate,
    compileMs: Math.max(0, toNumber(raw.compileMs, 0)),
    testMs: Math.max(0, toNumber(raw.testMs, 0)),
  };
}

export function parseReportSummary(raw: string | null | undefined): ReportObjectiveSummary | null {
  if (!raw || raw.trim().length === 0) {
    return null;
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!isRecord(parsed)) {
    return null;
  }
  const hasCoreFields =
    typeof parsed.problemId === 'string'
    || typeof parsed.stageReached === 'string'
    || typeof parsed.totalTestRuns === 'number';
  if (!hasCoreFields) {
    return null;
  }
  return {
    problemId: typeof parsed.problemId === 'string' ? parsed.problemId : '-',
    stageReached: typeof parsed.stageReached === 'string' ? parsed.stageReached : '-',
    totalTestRuns: Math.max(0, toNumber(parsed.totalTestRuns, 0)),
    basePassed: Boolean(parsed.basePassed),
    challengePassed: Boolean(parsed.challengePassed),
    latestBase: parseSuiteFact(parsed.latestBase),
    latestChallenge: parseSuiteFact(parsed.latestChallenge),
  };
}
