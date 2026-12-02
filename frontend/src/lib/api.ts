import type {
  ApiEnvelope,
  BtwMessage,
  CommandRunItem,
  ControlLease,
  CopilotConversation,
  CopilotConversationDetail,
  CopilotFollowup,
  CopilotTask,
  EvaluationReport,
  ExerciseItem,
  ExerciseSnapshot,
  FileContent,
  FileTree,
  HistoryResponse,
  InterviewerMessage,
  ModelConfig,
  ModelConfigPayload,
  ModelSaveResult,
  ProblemSummary,
  SkillItem,
  TestConnectionResult,
  TestRunItem,
  UsageSummary,
  UserInfo,
} from './types';

export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

interface RequestOpts {
  method?: string;
  body?: unknown;
  controlToken?: string | null;
  signal?: AbortSignal;
}

const INVALID_RESPONSE = 'INVALID_RESPONSE';

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** Validates the response envelope at the network boundary; returns null for malformed JSON/shape. */
function parseEnvelope(text: string): ApiEnvelope<unknown> | null {
  if (!text) {
    return null;
  }
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    return null;
  }
  if (!isObject(raw)) {
    return null;
  }
  const { code, message, data, traceId } = raw;
  if (typeof code !== 'string' || typeof message !== 'string' || !('data' in raw)) {
    return null;
  }
  if (traceId !== undefined && typeof traceId !== 'string') {
    return null;
  }
  return { code, message, data, traceId };
}

async function request<T>(url: string, opts: RequestOpts = {}): Promise<T> {
  const headers: Record<string, string> = {};
  if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  if (opts.controlToken) {
    headers['X-Control-Token'] = opts.controlToken;
  }
  const res = await fetch(url, {
    method: opts.method ?? 'GET',
    headers,
    body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
    credentials: 'include',
    signal: opts.signal,
  });
  const text = await res.text();
  const envelope = parseEnvelope(text);
  if (!res.ok) {
    throw new ApiError(
      res.status,
      envelope?.code ?? 'HTTP_ERROR',
      envelope?.message ?? (text || res.statusText),
    );
  }
  if (!envelope) {
    throw new ApiError(res.status, INVALID_RESPONSE, 'Malformed API response envelope');
  }
  if (envelope.code !== 'OK') {
    throw new ApiError(res.status, envelope.code, envelope.message);
  }
  // The envelope is validated above; the payload shape is owned by the backend HTTP contract.
  return envelope.data as T;
}

export const authApi = {
  me: () => request<UserInfo>('/api/auth/me'),
  login: (username: string, password: string) =>
    request<UserInfo>('/api/auth/login', { method: 'POST', body: { username, password } }),
  logout: () => request<void>('/api/auth/logout', { method: 'POST' }),
  changePassword: (currentPassword: string, newPassword: string) =>
    request<void>('/api/auth/password', { method: 'POST', body: { currentPassword, newPassword } }),
  listUsers: () => request<UserInfo[]>('/api/admin/users'),
  createUser: (username: string, password: string, role: 'ADMIN' | 'USER') =>
    request<UserInfo>('/api/admin/users', { method: 'POST', body: { username, password, role } }),
  resetPassword: (id: string, newPassword: string) =>
    request<void>(`/api/admin/users/${id}/reset-password`, { method: 'POST', body: { newPassword } }),
  setDisabled: (id: string, disabled: boolean) =>
    request<void>(`/api/admin/users/${id}/disabled`, { method: 'PUT', body: { disabled } }),
};

export const modelApi = {
  listPersonal: () => request<ModelConfig[]>('/api/models'),
  createPersonal: (body: ModelConfigPayload) => request<ModelSaveResult>('/api/models', { method: 'POST', body }),
  updatePersonal: (id: string, body: ModelConfigPayload) =>
    request<ModelSaveResult>(`/api/models/${id}`, { method: 'PUT', body }),
  deletePersonal: (id: string) => request<void>(`/api/models/${id}`, { method: 'DELETE' }),
  testPersonal: (id: string) => request<TestConnectionResult>(`/api/models/${id}/test`, { method: 'POST' }),
  usage: (exerciseId?: string) =>
    request<UsageSummary>(exerciseId ? `/api/models/usage?exerciseId=${encodeURIComponent(exerciseId)}` : '/api/models/usage'),
  listPlatform: () => request<ModelConfig[]>('/api/admin/models'),
  upsertPlatform: (roleBinding: 'INTERVIEWER' | 'EVALUATOR', body: ModelConfigPayload) =>
    request<ModelSaveResult>(`/api/admin/models/${roleBinding}`, { method: 'PUT', body }),
  testPlatform: (roleBinding: 'INTERVIEWER' | 'EVALUATOR') =>
    request<TestConnectionResult>(`/api/admin/models/${roleBinding}/test`, { method: 'POST' }),
};

export const skillApi = {
  list: () => request<SkillItem[]>('/api/skills'),
  create: (body: { name: string; description: string; content: string; enabled: boolean }) =>
    request<SkillItem>('/api/skills', { method: 'POST', body }),
  update: (id: string, body: { name: string; description: string; content: string; enabled: boolean }) =>
    request<SkillItem>(`/api/skills/${id}`, { method: 'PUT', body }),
  remove: (id: string) => request<void>(`/api/skills/${id}`, { method: 'DELETE' }),
};

export const exerciseApi = {
  listProblems: () => request<ProblemSummary[]>('/api/problems'),
  list: () => request<ExerciseItem[]>('/api/exercises'),
  create: (problemId: string, selectedModelId?: string | null, approvalMode: 'AUTO' | 'ASK' = 'AUTO') =>
    request<ExerciseItem>('/api/exercises', { method: 'POST', body: { problemId, selectedModelId, approvalMode } }),
  snapshot: (id: string, signal?: AbortSignal) =>
    request<ExerciseSnapshot>(`/api/exercises/${id}/snapshot`, { signal }),
  remove: (id: string, controlToken: string) =>
    request<void>(`/api/exercises/${id}`, { method: 'DELETE', controlToken }),
  updateSettings: (
    id: string,
    controlToken: string,
    body: { selectedModelId?: string | null; approvalMode?: 'AUTO' | 'ASK' },
  ) => request<ExerciseItem>(`/api/exercises/${id}/settings`, { method: 'PUT', controlToken, body }),
  acquireControl: (id: string, token?: string | null) =>
    request<ControlLease>(`/api/exercises/${id}/control/acquire`, { method: 'POST', body: { token: token ?? '' } }),
  takeoverControl: (id: string, expectedGeneration?: number) =>
    request<ControlLease>(`/api/exercises/${id}/control/takeover`, {
      method: 'POST',
      body: expectedGeneration !== undefined ? { expectedGeneration } : undefined,
    }),
  start: (id: string, controlToken: string) =>
    request<ExerciseItem>(`/api/exercises/${id}/start`, { method: 'POST', controlToken }),
  advanceChallenge: (id: string, controlToken: string) =>
    request<ExerciseItem>(`/api/exercises/${id}/advance-challenge`, { method: 'POST', controlToken }),
  end: (id: string, controlToken: string) =>
    request<ExerciseItem>(`/api/exercises/${id}/end`, { method: 'POST', controlToken }),
  readFile: (id: string, path: string, signal?: AbortSignal) =>
    request<FileContent>(`/api/exercises/${id}/files/read?path=${encodeURIComponent(path)}`, { signal }),
  saveFile: (id: string, controlToken: string, path: string, content: string, expectedRevision: number) =>
    request<FileTree>(`/api/exercises/${id}/files/save`, {
      method: 'PUT',
      controlToken,
      body: { path, content, expectedRevision },
    }),
  grep: (id: string, pattern: string) =>
    request<{ revision: number; lines: string[]; truncated: boolean }>(
      `/api/exercises/${id}/files/grep?pattern=${encodeURIComponent(pattern)}`,
    ),
  history: (id: string, commitHash?: string) =>
    request<HistoryResponse>(
      commitHash
        ? `/api/exercises/${id}/history?commitHash=${encodeURIComponent(commitHash)}`
        : `/api/exercises/${id}/history`,
    ),
  restore: (id: string, controlToken: string, expectedRevision: number, commitHash: string) =>
    request<FileTree>(`/api/exercises/${id}/restore`, {
      method: 'POST',
      controlToken,
      body: { expectedRevision, commitHash, mode: 'ROLLBACK' },
    }),
  runTest: (id: string, controlToken: string, expectedRevision: number) =>
    request<TestRunItem>(`/api/exercises/${id}/tests/run`, {
      method: 'POST',
      controlToken,
      body: { expectedRevision },
    }),
  runCommand: (id: string, controlToken: string, command: string, directory = '') =>
    request<CommandRunItem>(`/api/exercises/${id}/commands/run`, {
      method: 'POST',
      controlToken,
      body: { command, directory },
    }),
  stopExecution: (id: string, controlToken: string, execId: string) =>
    request<void>(`/api/exercises/${id}/executions/${execId}/stop`, { method: 'POST', controlToken }),
};

export const copilotApi = {
  listConversations: (exerciseId: string, signal?: AbortSignal) =>
    request<CopilotConversation[]>(`/api/exercises/${exerciseId}/copilot/conversations`, { signal }),
  createConversation: (exerciseId: string, controlToken: string, title?: string) =>
    request<CopilotConversation>(`/api/exercises/${exerciseId}/copilot/conversations`, {
      method: 'POST',
      controlToken,
      body: { title },
    }),
  detail: (exerciseId: string, convId: string, signal?: AbortSignal) =>
    request<CopilotConversationDetail>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}`, { signal }),
  send: (exerciseId: string, convId: string, controlToken: string, prompt: string) =>
    request<CopilotTask>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/send`, {
      method: 'POST',
      controlToken,
      body: { prompt },
    }),
  steer: (exerciseId: string, convId: string, controlToken: string, prompt: string) =>
    request<void>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/steer`, {
      method: 'POST',
      controlToken,
      body: { prompt },
    }),
  stop: (exerciseId: string, convId: string, controlToken: string) =>
    request<void>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/stop`, {
      method: 'POST',
      controlToken,
    }),
  addFollowup: (exerciseId: string, convId: string, controlToken: string, prompt: string) =>
    request<CopilotFollowup>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/followups`, {
      method: 'POST',
      controlToken,
      body: { prompt },
    }),
  cancelFollowup: (exerciseId: string, convId: string, followupId: string, controlToken: string) =>
    request<void>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/followups/${followupId}`, {
      method: 'DELETE',
      controlToken,
    }),
  decideApproval: (
    exerciseId: string,
    controlToken: string,
    approvalId: string,
    approved: boolean,
    reason = '',
  ) =>
    request<void>(`/api/exercises/${exerciseId}/copilot/approvals`, {
      method: 'POST',
      controlToken,
      body: { approvalId, approved, reason },
    }),
  askBtw: (exerciseId: string, convId: string, controlToken: string, prompt: string) =>
    request<BtwMessage>(`/api/exercises/${exerciseId}/copilot/conversations/${convId}/btw`, {
      method: 'POST',
      controlToken,
      body: { prompt },
    }),
};

export const aiApi = {
  listInterviewer: (exerciseId: string, signal?: AbortSignal) =>
    request<InterviewerMessage[]>(`/api/exercises/${exerciseId}/interviewer/messages`, { signal }),
  askInterviewer: (
    exerciseId: string,
    controlToken: string,
    mode: 'CLARIFY' | 'HINT' | 'DEFENSE',
    content: string,
    hintLevel?: number,
  ) =>
    request<InterviewerMessage>(`/api/exercises/${exerciseId}/interviewer/messages`, {
      method: 'POST',
      controlToken,
      body: { mode, content, hintLevel },
    }),
  getReport: (exerciseId: string, signal?: AbortSignal) =>
    request<EvaluationReport | null>(`/api/exercises/${exerciseId}/report`, { signal }),
  retryReport: (exerciseId: string, controlToken: string) =>
    request<EvaluationReport>(`/api/exercises/${exerciseId}/report/retry`, { method: 'POST', controlToken }),
};
