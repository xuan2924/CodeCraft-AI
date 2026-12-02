export interface ApiEnvelope<T> {
  code: string;
  message: string;
  data: T;
  traceId?: string;
}

export interface UserInfo {
  id: string;
  username: string;
  role: 'ADMIN' | 'USER';
  disabled?: boolean;
  createdAt?: string;
}

export type ModelProtocol = 'OPENAI_CHAT' | 'OPENAI_RESPONSES' | 'ANTHROPIC';

export interface ModelConfig {
  id: string;
  scope: 'PERSONAL' | 'PLATFORM';
  roleBinding: 'INTERVIEWER' | 'EVALUATOR' | null;
  name: string;
  preset: string;
  protocol: ModelProtocol;
  baseUrl: string;
  modelId: string;
  apiKeyMasked: string;
  contextWindow: number;
  maxOutputTokens: number;
  thinkingMode: 'OFF' | 'ON';
  reasoningEffort: string | null;
  thinkingBudgetTokens: number | null;
  temperature: number | null;
  updatedAt: string;
}

export interface ModelConfigPayload {
  name: string;
  preset: string;
  protocol: ModelProtocol;
  baseUrl: string;
  modelId: string;
  apiKey?: string;
  contextWindow?: number;
  maxOutputTokens?: number;
  thinkingMode?: 'OFF' | 'ON';
  reasoningEffort?: string | null;
  thinkingBudgetTokens?: number | null;
  temperature?: number | null;
}

export interface TestConnectionResult {
  ok: boolean;
  latencyMs: number;
  modelId: string;
  preview: string | null;
  error: string | null;
}

export interface ModelSaveResult {
  config: ModelConfig;
  probe: TestConnectionResult;
}

export interface UsageSummary {
  totalCalls: number;
  inputTokens: number;
  cachedTokens: number;
  outputTokens: number;
}

export interface SkillItem {
  id: string;
  name: string;
  description: string;
  content: string;
  enabled: boolean;
  updatedAt: string;
}

export interface ProblemSummary {
  id: string;
  title: string;
  challengeTitle: string;
  difficulty: string;
  language: string;
  durationSeconds: number;
  editableRoots: string[];
  baseTestCount: number;
  challengeTestCount: number;
}

export interface ExerciseItem {
  id: string;
  userId: string;
  problemId: string;
  problemTitle: string;
  sandboxNodeId: string;
  state: 'READY' | 'ACTIVE' | 'ENDED';
  stage: 'BASE' | 'CHALLENGE';
  revision: number;
  durationSeconds: number;
  startedAt: string | null;
  endedAt: string | null;
  selectedModelId: string | null;
  approvalMode: 'ASK' | 'AUTO';
  createdAt: string;
  updatedAt: string;
}

export interface ControlLease {
  status: 'ACQUIRED' | 'HELD';
  token: string;
  generation: number;
}

export interface FileTree {
  revision: number;
  paths: string[];
  hashes: Record<string, string>;
  editableRoots: string[];
}

export interface FileContent {
  path: string;
  content: string;
  sha256: string;
  revision: number;
}

export interface CompileErrorItem {
  file: string;
  line: number;
  column: number;
  message: string;
}

export interface TestCaseItem {
  name: string;
  status: 'PASSED' | 'FAILED' | 'ERROR' | 'SKIPPED';
  message: string;
  durationMs: number;
}

export interface TestRunItem {
  id: string;
  target: 'BASE' | 'CHALLENGE';
  revision: number;
  state: 'RUNNING' | 'PASSED' | 'FAILED' | 'COMPILE_ERROR' | 'TIMEOUT' | 'CANCELLED' | 'ERROR';
  passedCount: number;
  failedCount: number;
  errorCount: number;
  skippedCount: number;
  compileMs: number;
  testMs: number;
  compileErrors: CompileErrorItem[];
  cases: TestCaseItem[];
  output: string;
  startedAt: string;
  finishedAt: string | null;
}

export interface CommandRunItem {
  id: string;
  source: 'USER' | 'COPILOT';
  command: string;
  directory: string;
  state: string;
  exitCode: number | null;
  baseRevision: number;
  resultRevision: number | null;
  changedPaths: string[];
  output: string;
  startedAt: string;
  finishedAt: string | null;
}

export interface ExerciseSnapshot {
  exercise: ExerciseItem;
  baseReadme: string;
  challengeReadme: string;
  editableRoots: string[];
  files: FileTree;
  recentTests: TestRunItem[];
  recentCommands: CommandRunItem[];
  controlGeneration: number;
  basePassed: boolean;
  reportState: string | null;
}

export interface HistoryEntry {
  commitHash: string;
  revision: number;
  message: string;
  timestampUnixMillis: number;
}

export interface HistoryResponse {
  currentRevision: number;
  entries: HistoryEntry[];
  diff: string;
}

export interface ToolCallItem {
  id: string;
  name: string;
  arguments: string;
}

export interface CopilotConversation {
  id: string;
  exerciseId: string;
  title: string;
  summaryText: string | null;
  summaryThroughSeq: number;
  createdAt: string;
  updatedAt: string;
}

export interface CopilotMessage {
  id: string;
  conversationId: string;
  seq: number;
  role: 'USER' | 'ASSISTANT' | 'TOOL' | 'SYSTEM';
  content: string;
  thinking: string | null;
  toolCalls: ToolCallItem[];
  toolCallId: string | null;
  toolName: string | null;
  providerProtocol: string | null;
  subagentTaskId: string | null;
  createdAt: string;
}

export interface CopilotTask {
  id: string;
  exerciseId: string;
  conversationId: string;
  parentTaskId: string | null;
  kind: 'MAIN' | 'SUBAGENT';
  state: 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'CANCELLED' | 'FAILED' | 'INTERRUPTED';
  prompt: string;
  resultSummary: string | null;
  errorMessage: string | null;
  startedAt: string;
  finishedAt: string | null;
}

export interface CopilotFollowup {
  id: string;
  conversationId: string;
  prompt: string;
  state: 'QUEUED' | 'DISPATCHED' | 'CANCELLED';
  createdAt: string;
}

export interface BtwMessage {
  id: string;
  conversationId: string;
  role: 'USER' | 'ASSISTANT';
  content: string;
  thinking: string | null;
  createdAt: string;
}

export interface CopilotConversationDetail {
  conversation: CopilotConversation;
  messages: CopilotMessage[];
  tasks: CopilotTask[];
  followups: CopilotFollowup[];
  btwMessages: BtwMessage[];
  pendingApproval: PendingApproval | null;
}

export interface PendingApproval {
  approvalId: string;
  conversationId: string;
  taskId: string;
  toolName: string;
  args: Record<string, unknown>;
}

export interface InterviewerMessage {
  id: string;
  exerciseId: string;
  mode: 'CLARIFY' | 'HINT' | 'DEFENSE';
  hintLevel: number | null;
  role: 'USER' | 'ASSISTANT';
  content: string;
  createdAt: string;
}

export interface EvaluationReport {
  exerciseId: string;
  state: 'QUEUED' | 'RUNNING' | 'READY' | 'FAILED';
  modelName: string | null;
  contentMarkdown: string;
  summaryJson: string;
  errorMessage: string | null;
  updatedAt: string;
}
