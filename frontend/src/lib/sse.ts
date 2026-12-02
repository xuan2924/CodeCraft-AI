export type SseStatus = 'connecting' | 'connected' | 'reconnecting' | 'closed';

export interface SseSubscription {
  close(): void;
}

const KNOWN_EVENTS = [
  'connected',
  'server_restarting',
  'exercise_state',
  'control_changed',
  'workspace_updated',
  'test_started',
  'test_output',
  'test_finished',
  'command_started',
  'command_output',
  'command_finished',
  'copilot_message',
  'copilot_task',
  'copilot_delta',
  'copilot_thinking',
  'copilot_tool_start',
  'copilot_tool_delta',
  'copilot_approval_required',
  'copilot_followup_queued',
  'copilot_followup_dispatched',
  'copilot_followup_cancelled',
  'copilot_compacted',
  'copilot_btw_message',
  'copilot_btw_delta',
  'copilot_btw_thinking',
  'copilot_btw_done',
  'copilot_btw_error',
  'interviewer_message',
  'interviewer_delta',
  'interviewer_done',
  'interviewer_error',
  'report_state',
  'report_delta',
  'report_ready',
] as const;

/**
 * Single EventSource per exercise with exponential backoff reconnect & snapshot reconciliation hook.
 * Zero idle polling timers.
 */
export function connectExerciseSse(
  exerciseId: string,
  onStatus: (status: SseStatus) => void,
  onEvent: (type: string, data: unknown) => void,
  onReconnect: (signal: AbortSignal) => void,
): SseSubscription {
  let closed = false;
  let es: EventSource | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let reconcileController: AbortController | null = null;
  let hasConnectedOnce = false;
  let attempt = 0;

  const reportStatus = (status: SseStatus) => {
    if (!closed) onStatus(status);
  };

  const open = () => {
    if (closed) return;
    reconnectTimer = null;
    reportStatus(hasConnectedOnce ? 'reconnecting' : 'connecting');
    const source = new EventSource(`/api/exercises/${exerciseId}/events`, { withCredentials: true });
    es = source;

    const isCurrent = () => !closed && es === source;

    const bind = (eventName: string) => {
      source.addEventListener(eventName, (ev: MessageEvent) => {
        if (!isCurrent()) return;
        if (eventName === 'connected') {
          const isReconnect = hasConnectedOnce;
          hasConnectedOnce = true;
          attempt = 0;
          reportStatus('connected');
          if (isReconnect) {
            reconcileController?.abort();
            reconcileController = new AbortController();
            onReconnect(reconcileController.signal);
          }
          return;
        }
        try {
          onEvent(eventName, ev.data ? JSON.parse(ev.data) : {});
        } catch {
          onEvent(eventName, ev.data);
        }
      });
    };

    for (const name of KNOWN_EVENTS) {
      bind(name);
    }

    source.onerror = () => {
      if (closed) return;
      source.close();
      if (es === source) es = null;
      reportStatus('reconnecting');
      const delayMs = Math.min(10_000, 500 * Math.pow(2, attempt++));
      if (reconnectTimer) clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(open, delayMs);
    };
  };

  open();

  return {
    close() {
      if (closed) return;
      closed = true;
      if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      reconcileController?.abort();
      es?.close();
      es = null;
      onStatus('closed');
    },
  };
}
