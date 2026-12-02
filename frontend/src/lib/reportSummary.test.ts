import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import ReportSummaryCard from '@/components/ReportSummaryCard.vue';
import { parseReportSummary } from './reportSummary';

describe('Report objective summaryJson parsing and display', () => {
  it('parses frozen test_runs facts including zero counts and missing challenge', () => {
    const raw = JSON.stringify({
      problemId: 'cart-total',
      stageReached: 'BASE',
      totalTestRuns: 3,
      basePassed: false,
      challengePassed: false,
      latestBase: {
        state: 'FAILED',
        passed: 0,
        failed: 8,
        errors: 0,
        skipped: 0,
        total: 8,
        passRate: 0,
        compileMs: 120,
        testMs: 450,
      },
    });

    const parsed = parseReportSummary(raw);
    expect(parsed).toEqual({
      problemId: 'cart-total',
      stageReached: 'BASE',
      totalTestRuns: 3,
      basePassed: false,
      challengePassed: false,
      latestBase: {
        state: 'FAILED',
        passed: 0,
        failed: 8,
        errors: 0,
        skipped: 0,
        total: 8,
        passRate: 0,
        compileMs: 120,
        testMs: 450,
      },
      latestChallenge: null,
    });
  });

  it('derives total and passRate for legacy summaryJson and ignores empty or malformed JSON', () => {
    expect(parseReportSummary(null)).toBeNull();
    expect(parseReportSummary('')).toBeNull();
    expect(parseReportSummary('{}')).toBeNull();
    expect(parseReportSummary('{invalid')).toBeNull();

    const legacy = JSON.stringify({
      problemId: 'cart-total',
      stageReached: 'CHALLENGE',
      totalTestRuns: 2,
      basePassed: true,
      challengePassed: false,
      latestBase: { state: 'PASSED', passed: 8, failed: 0, compileMs: 90, testMs: 200 },
      latestChallenge: { state: 'FAILED', passed: 3, failed: 9, compileMs: 100, testMs: 310 },
    });

    const parsed = parseReportSummary(legacy);
    expect(parsed?.latestBase?.passRate).toBe(100);
    expect(parsed?.latestChallenge?.total).toBe(12);
    expect(parsed?.latestChallenge?.passRate).toBe(25);
  });

  it('renders objective summary card preserving valid zero values and showing dash for unrun suite', () => {
    const raw = JSON.stringify({
      problemId: 'go-limiter',
      stageReached: 'BASE',
      totalTestRuns: 1,
      basePassed: false,
      challengePassed: false,
      latestBase: {
        state: 'FAILED',
        passed: 2,
        failed: 6,
        errors: 0,
        skipped: 0,
        total: 8,
        passRate: 25,
        compileMs: 120,
        testMs: 450,
      },
    });

    const wrapper = mount(ReportSummaryCard, { props: { summaryJson: raw } });
    const text = wrapper.text();
    expect(text).toContain('平台核验客观摘要');
    expect(text).toContain('go-limiter');
    expect(text).toContain('FAILED');
    expect(text).toContain('2 / 8');
    expect(text).toContain('25.0%');
    expect(text).toContain('未运行');
    expect(text).toContain('-');
  });
});
