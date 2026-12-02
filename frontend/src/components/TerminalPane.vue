<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';

const props = defineProps<{
  exerciseId: string;
  controlToken: string;
  active: boolean;
}>();

const container = ref<HTMLDivElement | null>(null);
const status = ref<'idle' | 'connecting' | 'connected' | 'closed' | 'error'>('idle');
const errMsg = ref('');

let term: import('@xterm/xterm').Terminal | null = null;
let ws: WebSocket | null = null;
let resizeObs: ResizeObserver | null = null;

async function connect() {
  if (!container.value) return;
  if (!props.active || !props.controlToken) {
    disconnect();
    status.value = 'closed';
    errMsg.value = '当前标签页未持有活跃演练控制权，请先接管控制权后再重连终端';
    return;
  }
  disconnect();
  status.value = 'connecting';
  errMsg.value = '';

  const [{ Terminal }] = await Promise.all([
    import('@xterm/xterm'),
    import('@xterm/xterm/css/xterm.css'),
  ]);

  if (!term) {
    term = new Terminal({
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
  const url = `${proto}//${window.location.host}/api/exercises/${props.exerciseId}/terminal?controlToken=${encodeURIComponent(props.controlToken)}&cols=${term.cols}&rows=${term.rows}`;
  ws = new WebSocket(url);

  ws.onopen = () => {
    status.value = 'connected';
  };
  ws.onmessage = (ev) => {
    try {
      const msg = JSON.parse(String(ev.data)) as { type: string; data?: string; message?: string; code?: number; reason?: string };
      if (msg.type === 'output' && msg.data) {
        term?.write(msg.data);
      } else if (msg.type === 'kicked') {
        errMsg.value = msg.message ?? '终端连接已被服务端断开';
        status.value = 'closed';
        term?.writeln(`\r\n\x1b[33m[disconnected] ${errMsg.value}\x1b[0m`);
      } else if (msg.type === 'error') {
        errMsg.value = msg.message ?? 'Terminal error';
        term?.writeln(`\r\n\x1b[31m[error] ${errMsg.value}\x1b[0m`);
      } else if (msg.type === 'exit') {
        term?.writeln(`\r\n\x1b[33m[process exited: ${msg.code ?? 0}]\x1b[0m`);
      }
    } catch {
      // ignore malformed frame
    }
  };
  ws.onerror = () => {
    status.value = 'error';
    errMsg.value = '无法连接开发容器终端（请确认 Go 沙箱与 Docker 运行中）';
  };
  ws.onclose = (ev) => {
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

function disconnect() {
  if (ws) {
    ws.close();
    ws = null;
  }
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
  if (props.active && props.controlToken) {
    void connect();
  }
});

watch(
  () => [props.active, props.controlToken] as const,
  ([active, token], [prevActive, prevToken]) => {
    if (active && token && (!prevActive || token !== prevToken)) {
      if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
        void connect();
      }
    }
  },
);

onBeforeUnmount(() => {
  resizeObs?.disconnect();
  disconnect();
  term?.dispose();
  term = null;
});
</script>

<template>
  <div class="flex h-full flex-col bg-slate-950">
    <div class="flex items-center justify-between border-b border-slate-800 px-3 py-1 text-xs text-slate-400">
      <div class="flex items-center gap-2">
        <span
          class="inline-block h-2 w-2 rounded-full"
          :class="status === 'connected' ? 'bg-emerald-400' : status === 'error' ? 'bg-rose-400' : 'bg-slate-500'"
        />
        <span>常驻开发容器 PTY ({{ status }})</span>
        <span
          v-if="errMsg"
          class="text-rose-400"
        >{{ errMsg }}</span>
      </div>
      <div class="flex items-center gap-2">
        <button
          class="rounded border border-slate-700 px-2 py-0.5 text-slate-300 hover:bg-slate-800"
          @click="syncFiles"
        >
          同步文件变更
        </button>
        <button
          class="rounded border border-slate-700 px-2 py-0.5 text-slate-300 hover:bg-slate-800"
          @click="connect"
        >
          重连终端
        </button>
      </div>
    </div>
    <div
      ref="container"
      class="min-h-0 flex-1 overflow-hidden p-1"
    />
  </div>
</template>
