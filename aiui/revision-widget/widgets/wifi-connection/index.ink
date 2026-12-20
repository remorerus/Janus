<script def>
{
  "widget": {
    "family": "1x1"
  }
}
</script>

<script setup>
const WS_URL = 'ws://127.0.0.1:38765/?token=revision-lab-only&client=widget-wifi-connection';

function pingLabel(wifi) {
  const state = String(wifi && wifi.gatewayPingState || 'unavailable');
  if (state === 'ok' && wifi.gatewayPingMs !== undefined && wifi.gatewayPingMs !== null) return 'PING ' + String(wifi.gatewayPingMs) + ' ms';
  if (state === 'checking') return 'PING …';
  if (state === 'timeout') return 'PING нет ответа';
  if (state === 'error') return 'PING ошибка';
  return 'PING недоступен';
}

export default {
  data: {
    ssid: '',
    network: '',
    ping: '',
    state: 'paused'
  },

  applyPayload(body) {
    if (!body || body.ok !== true) {
      this.setData({ ssid: '', network: '', ping: '', state: 'paused' });
      return;
    }
    if (body.enabled !== true) {
      this.setData({ ssid: 'Wi-Fi выключен', network: '', ping: '', state: 'offline' });
      return;
    }
    if (body.connected !== true) {
      this.setData({ ssid: 'Нет подключения', network: '', ping: '', state: 'offline' });
      return;
    }
    const ipAddress = String(body.ipAddress || '').trim();
    const ssid = String(body.ssid || '').trim();
    this.setData({
      ssid: ssid && ssid !== '<unknown ssid>' ? ssid : 'Имя сети недоступно',
      network: ipAddress ? 'IP ' + ipAddress : 'IP недоступен',
      ping: pingLabel(body),
      state: ipAddress ? 'online' : 'offline'
    });
  },

  connectWidgetSocket() {
    if (this.socket || this.socketConnecting || !this.widgetAttached) return;
    if (typeof wx === 'undefined' || typeof wx.connectSocket !== 'function') {
      this.setData({ ssid: '', network: '', ping: '', state: 'offline' });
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
          socket.send(JSON.stringify({ type: 'widget_subscribe', topic: 'wifi' }));
        }
        if (!enabled) {
          this.socketSubscribed = false;
          this.setData({ ssid: '', network: '', ping: '', state: 'paused' });
        }
        if (!enabled && this.reconnectTimer) clearTimeout(this.reconnectTimer);
        if (!enabled) this.reconnectTimer = null;
        return;
      }
      if (message && message.type === 'widget_data' && message.topic === 'wifi') this.applyPayload(message.payload);
      else if (message && message.type === 'widget_error') this.setData({ ssid: '', network: '', ping: '', state: 'offline' });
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
    this.setData({ ssid: '', network: '', ping: '', state: 'paused' });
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
    this.setData({ ssid: '', network: '', ping: '', state: 'paused' });
  },

  onDestroy() {
    this.onDetach();
  }
};
</script>

<widget>
  <view class="wifi-widget">
    <text class="ssid">{{ssid}}</text>
    <text class="network">{{network}}</text>
    <text class="ping">{{ping}}</text>
  </view>
</widget>

<style>
.wifi-widget {
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: flex-start;
  width: 100%;
  height: 100%;
  padding: 2px 3px;
  gap: 3px;
  margin: 0;
  box-sizing: border-box;
  color: #40ff5e;
  background: transparent;
  border: 0;
  border-radius: 0;
}
.network {
  font-size: 22px;
  line-height: 1.0;
  font-weight: 700;
}
.ping {
  font-size: 18px;
  line-height: 1.0;
  font-weight: 700;
}
</style>
