<script def>
{
  "widget": {
    "family": "1x2"
  }
}
</script>

<script setup>
const WS_URL = 'ws://127.0.0.1:38765/?token=revision-lab-only&client=widget-bridge-status';

function formatWifi(wifi) {
  if (!wifi || wifi.enabled !== true) return 'Wi-Fi: ВЫКЛ';
  if (wifi.connected !== true) return 'Wi-Fi: включён · нет сети';
  const ssid = String(wifi.ssid || '').trim();
  return ssid && ssid !== '<unknown ssid>' ? 'Wi-Fi: ' + ssid : 'Wi-Fi: подключён';
}

function formatSsh(value) {
  switch (Number(value)) {
    case 1: return 'SSH ✓';
    case 2: return 'SSH · порт открыт, вход не подтверждён';
    case 0: return 'SSH OFF';
    case -1: return 'SSH не настроен';
    default: return 'SSH …';
  }
}

function formatAgent(value) {
  switch (Number(value)) {
    case 1: return 'Agent ✓';
    case 2: return 'Agent · нет ключа';
    case 3: return 'Agent · ключ отклонён';
    case 0: return 'Agent OFF';
    case 4: return 'Agent · не сопряжён на ПК';
    case 5: return 'Agent · ID не совпал';
    case -1: return 'Agent не сопряжён';
    default: return 'Agent …';
  }
}

function formatDevices(devices) {
  if (!Array.isArray(devices) || devices.length === 0) {
    return { rows: [], emptyText: 'Устройства не добавлены', moreText: '' };
  }
  const visible = devices.slice(0, 3).map((device, index) => {
    const name = String(device && device.name || 'Устройство').trim();
    const fresh = device && device.statusFresh === true;
    const online = fresh && device.online === true;
    const ip = String(device && device.revisionDeviceIp || '').trim();
    const ipLabel = ip ? 'IP ' + ip + (device.revisionDeviceIpCurrent === true ? '' : ' · последний') : 'IP —';
    return {
      id: String(device && device.id != null ? device.id : (name + '-' + index)),
      name: name,
      state: !fresh ? 'СТАТУС УСТАРЕЛ' : (online ? 'В СЕТИ' : 'НЕ В СЕТИ'),
      ip: ipLabel,
      ssh: fresh ? formatSsh(device && device.ssh) : 'SSH …',
      agent: fresh ? formatAgent(device && device.agent) : 'Agent …'
    };
  });
  return {
    rows: visible,
    emptyText: '',
    moreText: devices.length > visible.length ? '+' + (devices.length - visible.length) + ' устройств' : ''
  };
}

export default {
  data: {
    wifi: 'Wi-Fi: подключение…',
    devices: [],
    emptyText: 'Подключаюсь к RE:Vision…',
    moreText: '',
    updated: 'WebSocket · 30 сек.',
    state: 'loading',
    error: ''
  },

  applyPayload(body) {
    if (!(body && body.ok === true && Array.isArray(body.devices))) {
      const unauthorized = body && body.error === 'unauthorized';
      const errorCode = body && body.error ? String(body.error) : '';
      const detail = body && body.detail ? String(body.detail) : '';
      const message = unauthorized
        ? 'RE:Vision: токен не принят'
        : errorCode === 'janus_unavailable_no_cached_snapshot'
          ? 'RE:Vision пока не передал список устройств'
          : errorCode ? 'RE:Vision: ' + errorCode + (detail ? ' · ' + detail : '')
          : 'RE:Vision не получил состояние устройств';
      this.setData({
        wifi: 'RE:Vision · нет ответа',
        devices: [],
        emptyText: message,
        moreText: '',
        updated: 'Проверка: ' + new Date().toLocaleTimeString(),
        state: 'offline',
        error: ''
      });
      return;
    }
    const deviceView = formatDevices(body.devices);
    const anyFresh = body.devices.some(item => item && item.statusFresh === true);
    const anyOnline = body.devices.some(item => item && item.statusFresh === true && item.online === true);
    this.setData({
      wifi: formatWifi(body.wifi),
      devices: deviceView.rows,
      emptyText: deviceView.emptyText,
      moreText: deviceView.moreText,
      updated: 'Обновлено ' + new Date().toLocaleTimeString(),
      state: !anyFresh ? 'loading' : (anyOnline ? 'online' : 'offline'),
      error: ''
    });
  },

  connectWidgetSocket() {
    if (this.socket || this.socketConnecting || !this.widgetAttached) return;
    if (typeof wx === 'undefined' || typeof wx.connectSocket !== 'function') {
      this.setData({ emptyText: 'AIUI: WebSocket API недоступен', state: 'offline' });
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
          socket.send(JSON.stringify({ type: 'widget_subscribe', topic: 'dashboard' }));
        }
        if (!enabled) {
          this.socketSubscribed = false;
          this.setData({ wifi: '', devices: [], emptyText: '', moreText: '', updated: '', state: 'loading', error: '' });
        }
        if (!enabled && this.reconnectTimer) clearTimeout(this.reconnectTimer);
        if (!enabled) this.reconnectTimer = null;
        return;
      }
      if (message && message.type === 'widget_data' && message.topic === 'dashboard') {
        this.applyPayload(message.payload);
      } else if (message && message.type === 'widget_error') {
        this.setData({ emptyText: 'RE:Vision: ' + String(message.error || 'ошибка'), state: 'offline' });
      }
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

  // Keep the control socket idle while paused; resubscribe after each reconnect.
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
    <view class="title">RE:Vision</view>
    <view class="top">
      <view class="indicator {{state}}"></view>
    </view>
    <view class="devices">
      <view class="device-row" ink:for="{{devices}}" ink:key="id">
        <view class="device-heading">
          <text class="device-name">{{item.name}}</text>
          <text class="device-state">{{item.state}}</text>
        </view>
        <text class="device-details">{{item.ip}} · {{item.ssh}} · {{item.agent}}</text>
      </view>
      <text class="empty" ink:if="{{emptyText}}">{{emptyText}}</text>
      <text class="more" ink:if="{{moreText}}">{{moreText}}</text>
    </view>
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
.title {
  width: 100%;
  text-align: center;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.0;
  margin-bottom: 2px;
}
.top {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 2px;
}
.wifi-line {
  font-size: 12px;
  line-height: 1.0;
  opacity: 0.9;
  margin-bottom: 2px;
}
.indicator {
  width: 7px;
  height: 7px;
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
  font-size: 18px;
  font-weight: 700;
}
.device-state {
  font-size: 17px;
  opacity: 0.8;
}
.device-details, .empty, .more {
  font-size: 18px;
  line-height: 1.0;
}
.more, .empty {
  opacity: 0.75;
}
.updated {
  font-size: 11px;
  opacity: 0.65;
  margin-top: 2px;
}
</style>
