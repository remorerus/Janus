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
    network: 'Подключаюсь…',
    gateway: 'ШЛЮЗ …',
    ping: 'PING …',
    state: 'loading'
  },

  applyPayload(body) {
    if (!body || body.ok !== true) {
      this.setData({ network: 'IP недоступен', gateway: 'ШЛЮЗ —', ping: 'Bridge Lab недоступен', state: 'offline' });
      return;
    }
    if (body.enabled !== true) {
      this.setData({ network: 'Wi-Fi выключен', gateway: 'ШЛЮЗ —', ping: 'PING —', state: 'offline' });
      return;
    }
    if (body.connected !== true) {
      this.setData({ network: 'Нет подключения', gateway: 'ШЛЮЗ —', ping: 'PING —', state: 'offline' });
      return;
    }
    const ipAddress = String(body.ipAddress || '').trim();
    const gatewayAddress = String(body.gatewayAddress || '').trim();
    this.setData({
      network: ipAddress ? 'IP ' + ipAddress : 'IP недоступен',
      gateway: gatewayAddress ? 'GW ' + gatewayAddress : 'ШЛЮЗ не найден',
      ping: pingLabel(body),
      state: ipAddress ? 'online' : 'offline'
    });
  },

  connectWidgetSocket() {
    if (this.socket || this.socketConnecting || !this.widgetAttached || this.widgetModeEnabled === false) return;
    if (typeof wx === 'undefined' || typeof wx.connectSocket !== 'function') {
      this.setData({ network: 'WebSocket API недоступен', gateway: 'ШЛЮЗ —', ping: 'PING —', state: 'offline' });
      return;
    }
    this.socketConnecting = true;
    const socket = wx.connectSocket({ url: WS_URL });
    this.socket = socket;
    socket.onOpen(() => {
      if (this.socket !== socket) return;
      this.socketConnecting = false;
      socket.send(JSON.stringify({ type: 'widget_subscribe', topic: 'wifi' }));
    });
    socket.onMessage((event) => {
      if (this.socket !== socket) return;
      let message;
      try { message = JSON.parse(event && event.data); } catch (e) { return; }
      if (message && message.type === 'widget_mode' && message.enabled === false) {
        this.widgetModeEnabled = false;
        if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
        this.reconnectTimer = null;
        this.setData({ network: 'Виджеты выключены', gateway: 'ШЛЮЗ —', ping: 'ОПРОС ОСТАНОВЛЕН', state: 'disabled' });
        return;
      }
      if (message && message.type === 'widget_data' && message.topic === 'wifi') this.applyPayload(message.payload);
      else if (message && message.type === 'widget_error') this.setData({ network: 'Bridge Lab: ошибка', gateway: 'ШЛЮЗ —', ping: 'PING —', state: 'offline' });
    });
    socket.onClose((event) => {
      if (this.socket === socket) this.socket = null;
      this.socketConnecting = false;
      if (event && (event.code === 4001 || event.reason === 'widgets_disabled')) {
        this.widgetModeEnabled = false;
        this.setData({ network: 'Виджеты выключены', gateway: 'ШЛЮЗ —', ping: 'ОПРОС ОСТАНОВЛЕН', state: 'disabled' });
      } else {
        this.setData({ network: 'Bridge Lab недоступен', gateway: 'ШЛЮЗ —', ping: 'ОПРОС НЕ ВЫПОЛНЯЕТСЯ', state: 'offline' });
      }
    });
    socket.onError(() => {
      if (this.socket === socket) this.socket = null;
      this.socketConnecting = false;
      this.setData({ network: 'Виджеты выключены', gateway: 'ШЛЮЗ —', ping: 'ОПРОС ОСТАНОВЛЕН', state: 'disabled' });
      this.setData({ network: 'Bridge Lab недоступен', gateway: 'ШЛЮЗ —', ping: 'ОПРОС НЕ ВЫПОЛНЯЕТСЯ', state: 'offline' });
    });
  },

  scheduleReconnect() {
    // No background retry loop: the next widget attachment makes one fresh connection attempt.
  },

  onAttach() {
    this.widgetAttached = true;
    this.widgetModeEnabled = true;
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
    if (socket) socket.close();
  },

  onDestroy() {
    this.onDetach();
  }
};
</script>

<widget>
  <view class="wifi-widget">
    <text class="network">{{network}}</text>
    <text class="gateway">{{gateway}}</text>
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
  font-size: 25px;
  line-height: 1.0;
  font-weight: 700;
}
.gateway {
  font-size: 13px;
  line-height: 1.0;
  opacity: 0.85;
}
.ping {
  font-size: 18px;
  line-height: 1.0;
  font-weight: 700;
}
</style>
