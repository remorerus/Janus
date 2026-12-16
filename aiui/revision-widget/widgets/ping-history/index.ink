<script def>
{
  "widget": {
    "family": "1x1"
  }
}
</script>

<script setup>
const WS_URL = 'ws://127.0.0.1:38765/?token=revision-lab-only&client=widget-ping-history';
const SPARK = ['▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'];

function formatDevices(devices) {
  if (!Array.isArray(devices) || devices.length === 0) return { rows: [], emptyText: 'Устройства не добавлены' };
  const rows = devices.slice(0, 2).map((device, index) => {
    const rawName = String(device && device.name || 'Устройство').trim();
    const name = rawName.length > 15 ? rawName.slice(0, 14) + '…' : rawName;
    const samples = Array.isArray(device && device.samplesMs)
      ? device.samplesMs.map(value => Number(value)).filter(value => Number.isFinite(value) && value >= 0).slice(-24)
      : [];
    const maxValue = samples.length ? Math.max.apply(null, samples.concat([1])) : 1;
    const graph = samples.length
      ? samples.map(value => SPARK[Math.max(0, Math.min(7, Math.round((value / maxValue) * 7))) ]).join('')
      : '';
    const state = String(device && device.state || 'unknown').toLowerCase();
    const latest = state === 'offline' ? 'OFFLINE' : (samples.length ? String(samples[samples.length - 1]) + ' ms' : 'СБОР');
    return {
      id: String(device && device.id != null ? device.id : (rawName + '-' + index)),
      name: name,
      latest: latest,
      graph: graph || (state === 'offline' ? 'Нет измерений' : 'Ожидание пинга')
    };
  });
  return { rows: rows, emptyText: '' };
}

export default {
  data: {
    title: 'PING HISTORY',
    devices: [],
    emptyText: 'Подключаюсь к RE:Vision…',
    updated: '',
    state: 'loading'
  },

  applyPayload(body) {
    if (!(body && body.ok === true && Array.isArray(body.devices))) {
      this.setData({ devices: [], emptyText: 'История пинга недоступна', updated: new Date().toLocaleTimeString(), state: 'offline' });
      return;
    }
    const result = formatDevices(body.devices);
    this.setData({
      devices: result.rows,
      emptyText: result.emptyText,
      updated: new Date().toLocaleTimeString(),
      state: result.rows.length ? 'online' : 'offline'
    });
  },

  connectWidgetSocket() {
    if (this.socket || this.socketConnecting || !this.widgetAttached) return;
    if (typeof wx === 'undefined' || typeof wx.connectSocket !== 'function') {
      this.setData({ devices: [], emptyText: 'AIUI: WebSocket API недоступен', state: 'offline' });
      return;
    }
    this.socketConnecting = true;
    const socket = wx.connectSocket({ url: WS_URL });
    this.socket = socket;
    socket.onOpen(() => {
      if (this.socket !== socket) return;
      this.socketConnecting = false;
      this.reconnectDelay = 5000;
      this.socketSubscribed = false;
    });
    socket.onMessage((event) => {
      if (this.socket !== socket) return;
      let message;
      try { message = JSON.parse(event && event.data); } catch (e) { return; }
      if (message && message.type === 'widget_mode') {
        const enabled = message.enabled === true;
        this.widgetModeEnabled = enabled;
        if (enabled && !this.socketSubscribed && this.socket === socket) {
          this.socketSubscribed = true;
          socket.send(JSON.stringify({ type: 'widget_subscribe', topic: 'ping-history' }));
        }
        if (!enabled) {
          this.socketSubscribed = false;
          this.setData({ devices: [], history: [], emptyText: '', moreText: '', updated: '', state: 'loading' });
        }
        if (!enabled && this.reconnectTimer) clearTimeout(this.reconnectTimer);
        if (!enabled) this.reconnectTimer = null;
        return;
      }
      if (message && message.type === 'widget_data' && message.topic === 'ping-history') this.applyPayload(message.payload);
      else if (message && message.type === 'widget_error') this.setData({ devices: [], emptyText: 'RE:Vision: ошибка', state: 'offline' });
    });
    socket.onClose(() => {
      if (this.socket === socket) this.socket = null;
      this.socketConnecting = false;
      this.socketSubscribed = false;
      this.scheduleReconnect();
    });
    socket.onError(() => {
      if (this.socket === socket) this.socket = null;
      this.socketConnecting = false;
      this.socketSubscribed = false;
      this.scheduleReconnect();
    });
  },

  scheduleReconnect() {
    if (!this.widgetAttached || this.reconnectTimer) return;
    const delay = this.reconnectDelay || 5000;
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (this.widgetAttached) this.connectWidgetSocket();
    }, delay);
    this.reconnectDelay = Math.min(delay * 2, 15000);
  },

  onAttach() {
    this.widgetAttached = true;
    this.widgetModeEnabled = null;
    this.reconnectDelay = 5000;
    this.connectWidgetSocket();
  },

  onDetach() {
    this.widgetAttached = false;
    this.widgetModeEnabled = false;
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
    this.reconnectTimer = null;
    const socket = this.socket;
    this.socket = null;
    this.socketConnecting = false;
    this.socketSubscribed = false;
    if (socket) socket.close();
  },

  onDestroy() {
    this.onDetach();
  }
};
</script>

<widget>
  <view class="panel">
    <view class="top">
      <text class="title">{{title}}</text>
      <view class="indicator {{state}}"></view>
    </view>
    <view class="devices">
      <view class="device-row" ink:for="{{devices}}" ink:key="id">
        <view class="device-heading">
          <text class="device-name">{{item.name}}</text>
          <text class="device-latest">{{item.latest}}</text>
        </view>
        <text class="graph">{{item.graph}}</text>
      </view>
      <text class="empty" ink:if="{{emptyText}}">{{emptyText}}</text>
    </view>
    <text class="updated">{{updated}}</text>
  </view>
</widget>

<style>
.panel {
  display: flex;
  flex-direction: column;
  justify-content: flex-start;
  width: 100%;
  height: 100%;
  padding: 3px 4px;
  box-sizing: border-box;
  color: #40ff5e;
  background-color: transparent;
}
.top {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 3px;
}
.title {
  font-size: 15px;
  font-weight: 700;
}
.indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}
.online { background-color: #40ff5e; }
.offline { background-color: #ff5a5a; }
.loading { background-color: #e4c45c; }
.devices {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.device-row {
  display: flex;
  flex-direction: column;
}
.device-heading {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
}
.device-name {
  font-size: 13px;
  font-weight: 700;
}
.device-latest {
  font-size: 12px;
  opacity: 0.9;
}
.graph {
  font-size: 12px;
  line-height: 1.0;
  letter-spacing: 0px;
  font-family: monospace;
  white-space: nowrap;
}
.empty, .updated {
  font-size: 11px;
  opacity: 0.7;
}
.updated {
  margin-top: auto;
}
</style>
