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

  const open = () => {
    if (closed) return;
    onStatus(hasConnectedOnce ? 'reconnecting' : 'connecting');
    es = new EventSource(`/api/exercises/${exerciseId}/events`, { withCredentials: true });

    const bind = (eventName: string) => {
      es?.addEventListener(eventName, (ev: MessageEvent) => {
        if (eventName === 'connected') {
          const isReconnect = hasConnectedOnce;
          hasConnectedOnce = true;
          attempt = 0;
          onStatus('connected');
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

    es.onerror = () => {
      if (closed) return;
      es?.close();
      es = null;
      onStatus('reconnecting');
      const delayMs = Math.min(10_000, 500 * Math.pow(2, attempt++));
      reconnectTimer = setTimeout(open, delayMs);
    };
  };

  open();

  return {
    close() {
      closed = true;
      if (reconnectTimer) clearTimeout(reconnectTimer);
      reconcileController?.abort();
      es?.close();
      es = null;
      onStatus('closed');
    },
  };
}
