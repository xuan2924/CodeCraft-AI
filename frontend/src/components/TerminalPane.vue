<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type { Terminal } from '@xterm/xterm';

type TerminalStatus = 'idle' | 'connecting' | 'connected' | 'closed' | 'error';

const props = defineProps<{
  exerciseId: string;
  controlToken: string;
  active: boolean;
}>();

const STATUS_LABEL: Record<TerminalStatus, string> = {
  idle: '空闲',
  connecting: '连接中',
  connected: '已连接',
  closed: '已断开',
  error: '连接错误',
};

const container = ref<HTMLDivElement | null>(null);
const status = ref<TerminalStatus>('idle');
const errMsg = ref('');

let term: Terminal | null = null;
let ws: WebSocket | null = null;
let resizeObs: ResizeObserver | null = null;
// Monotonic generation: stale async connect()/socket callbacks must not mutate state.
let generation = 0;
let disposed = false;

function detachSocket(socket: WebSocket) {
  socket.onopen = null;
  socket.onmessage = null;
  socket.onerror = null;
  socket.onclose = null;
}

function teardownSocket() {
  const socket = ws;
  ws = null;
  if (!socket) return;
  detachSocket(socket);
  if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) {
    try {
      socket.close();
    } catch {
      // already closing
    }
  }
}

function disconnect(nextStatus?: TerminalStatus) {
  generation += 1;
  teardownSocket();
  if (nextStatus) status.value = nextStatus;
}

async function connect() {
  const myGeneration = ++generation;
  teardownSocket();
  errMsg.value = '';
  if (!props.active || !props.controlToken) {
    status.value = 'closed';
    errMsg.value = '当前标签页未持有活跃演练控制权，请先接管控制权后再重连终端';
    return;
  }
  if (!container.value) return;

  status.value = 'connecting';

  let TerminalCtor: typeof Terminal;
  try {
    const [module] = await Promise.all([
      import('@xterm/xterm'),
      import('@xterm/xterm/css/xterm.css'),
    ]);
    TerminalCtor = module.Terminal;
  } catch {
    if (myGeneration === generation && !disposed) {
      status.value = 'error';
      errMsg.value = '终端组件加载失败，请刷新页面重试';
    }
    return;
  }
  // Unmount or a newer connect() superseded this attempt while the chunk was loading.
  if (disposed || myGeneration !== generation || !container.value) return;

  if (!term) {
    term = new TerminalCtor({
      cursorBlink: true,
      fontSize: 12,
      fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace',
      theme: { background: '#0f172a', foreground: '#e2e8f0' },
      cols: 100,
      rows: 16,
    });
    term.open(container.value);
    term.onData((data) => {
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'input', data }));
      }
    });
  } else {
    term.clear();
  }

  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  // The control token travels in the first auth frame, never in the URL.
  const socket = new WebSocket(
    `${proto}//${window.location.host}/api/exercises/${encodeURIComponent(props.exerciseId)}/terminal`,
  );
  ws = socket;
  const isCurrent = () => !disposed && generation === myGeneration && ws === socket;

  socket.onopen = () => {
    if (!isCurrent()) {
      detachSocket(socket);
      socket.close();
      return;
    }
    socket.send(JSON.stringify({
      type: 'auth',
      controlToken: props.controlToken,
      cols: term?.cols ?? 100,
      rows: term?.rows ?? 16,
    }));
  };
  socket.onmessage = (ev) => {
    if (!isCurrent()) return;
    try {
      const msg = JSON.parse(String(ev.data)) as {
        type: string;
        data?: string;
        message?: string;
        code?: number;
      };
      if (msg.type === 'opened') {
        status.value = 'connected';
      } else if (msg.type === 'output' && msg.data) {
        term?.write(msg.data);
      } else if (msg.type === 'kicked') {
        errMsg.value = msg.message ?? '终端连接已被服务端断开';
        status.value = 'closed';
        term?.writeln(`\r\n\x1b[33m[disconnected] ${errMsg.value}\x1b[0m`);
      } else if (msg.type === 'error') {
        errMsg.value = msg.message ?? '终端错误';
        term?.writeln(`\r\n\x1b[31m[error] ${errMsg.value}\x1b[0m`);
      } else if (msg.type === 'exit') {
        term?.writeln(`\r\n\x1b[33m[process exited: ${msg.code ?? 0}]\x1b[0m`);
      }
    } catch {
      // ignore malformed frame
    }
  };
  socket.onerror = () => {
    if (!isCurrent()) return;
    status.value = 'error';
    errMsg.value = '无法连接开发容器终端（请确认 Go 沙箱与 Docker 运行中）';
  };
  socket.onclose = (ev) => {
    if (!isCurrent()) return;
    ws = null;
    if (!errMsg.value) {
      if (ev.code === 4001) {
        errMsg.value = '控制权已被其他标签页接管，请先接管控制权后点击重连终端';
      } else if (ev.code === 4002) {
        errMsg.value = '演练已结束，终端连接已断开';
      } else if (ev.reason) {
        errMsg.value = ev.reason;
      }
    }
    if (status.value !== 'error') status.value = 'closed';
  };
}

function syncFiles() {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify({ type: 'sync' }));
  }
}

onMounted(() => {
  if (container.value) {
    resizeObs = new ResizeObserver(() => {
      if (!term || !container.value) return;
      const cols = Math.max(40, Math.floor(container.value.clientWidth / 7.6));
      const rows = Math.max(6, Math.floor(container.value.clientHeight / 17));
      if (cols !== term.cols || rows !== term.rows) {
        term.resize(cols, rows);
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'resize', cols, rows }));
        }
      }
    });
    resizeObs.observe(container.value);
  }
  void connect();
});

watch(
  () => [props.exerciseId, props.controlToken, props.active] as const,
  ([exerciseId, controlToken, active], previous) => {
    const previousExerciseId = previous?.[0];
    if (exerciseId !== previousExerciseId) {
      term?.clear();
      term?.writeln(`\r\n\x1b[36m[exercise ${exerciseId}]\x1b[0m`);
    }
    if (!active || !controlToken) {
      disconnect('closed');
      errMsg.value = '当前标签页未持有活跃演练控制权，请先接管控制权后再重连终端';
      return;
    }
    void connect();
  },
);

onBeforeUnmount(() => {
  disposed = true;
  generation += 1;
  resizeObs?.disconnect();
  resizeObs = null;
  teardownSocket();
  term?.dispose();
  term = null;
});
</script>

<template>
  <div class="flex h-full flex-col bg-slate-950">
    <div class="flex items-center justify-between border-b border-slate-800 px-3 py-1 text-xs text-slate-400">
      <div class="flex min-w-0 items-center gap-2">
        <span
          class="inline-block h-2 w-2 shrink-0 rounded-full"
          :class="status === 'connected' ? 'bg-emerald-400' : status === 'error' ? 'bg-rose-400' : 'bg-slate-500'"
          aria-hidden="true"
        />
        <span
          role="status"
          aria-live="polite"
        >常驻开发容器 PTY ({{ STATUS_LABEL[status] }})</span>
        <span
          v-if="errMsg"
          class="truncate text-rose-400"
          role="alert"
        >{{ errMsg }}</span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <button
          type="button"
          class="rounded border border-slate-700 px-2 py-0.5 text-slate-300 hover:bg-slate-800 focus-visible:outline focus-visible:outline-2 focus-visible:outline-emerald-400"
          aria-label="同步文件变更"
          @click="syncFiles"
        >
          同步文件变更
        </button>
        <button
          type="button"
          class="rounded border border-slate-700 px-2 py-0.5 text-slate-300 hover:bg-slate-800 focus-visible:outline focus-visible:outline-2 focus-visible:outline-emerald-400"
          aria-label="重连终端"
          @click="connect"
        >
          重连终端
        </button>
      </div>
    </div>
    <div
      ref="container"
      class="min-h-0 flex-1 overflow-hidden p-1"
      role="region"
      aria-label="开发容器终端"
    />
  </div>
</template>
