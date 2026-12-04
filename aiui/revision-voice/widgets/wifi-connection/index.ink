<script def>
{
  "widget": {
    "family": "1x1"
  }
}
</script>

<script setup>
const STATUS_URL = 'http://127.0.0.1:38763/wifi/status';
const REFRESH_MS = 5000;

function pingLabel(wifi) {
  const state = String(wifi && wifi.gatewayPingState || 'unavailable');
  if (state === 'ok' && wifi.gatewayPingMs !== undefined && wifi.gatewayPingMs !== null) {
    return 'PING ' + String(wifi.gatewayPingMs) + ' ms';
  }
  if (state === 'checking') return 'PING …';
  if (state === 'timeout') return 'PING нет ответа';
  if (state === 'error') return 'PING ошибка';
  return 'PING недоступен';
}

export default {
  data: {
    network: 'Получение IP…',
    gateway: 'ШЛЮЗ …',
    ping: 'PING …',
    state: 'loading'
  },

  refreshStatus() {
    if (this.refreshing === true) return;
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      this.setData({
        network: 'IP недоступен',
        gateway: 'ШЛЮЗ —',
        ping: 'PING —',
        state: 'offline'
      });
      return;
    }

    this.refreshing = true;
    wx.request({
      url: STATUS_URL,
      method: 'GET',
      dataType: 'json',
      timeout: 10000,
      success: (res) => {
        this.refreshing = false;
        const body = res && res.data;
        if (!(res && Number(res.statusCode) >= 200 && Number(res.statusCode) < 300
              && body && body.ok === true)) {
          this.setData({
            network: 'IP недоступен',
            gateway: 'ШЛЮЗ —',
            ping: 'Voice Bridge недоступен',
            state: 'offline'
          });
          return;
        }

        if (body.enabled !== true) {
          this.setData({
            network: 'Wi-Fi выключен',
            gateway: 'ШЛЮЗ —',
            ping: 'PING —',
            state: 'offline'
          });
          return;
        }
        if (body.connected !== true) {
          this.setData({
            network: 'Нет подключения',
            gateway: 'ШЛЮЗ —',
            ping: 'PING —',
            state: 'offline'
          });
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
      fail: () => {
        this.refreshing = false;
        this.setData({
          network: 'Нет связи с RE:Vision',
          gateway: 'ШЛЮЗ —',
          ping: 'PING —',
          state: 'offline'
        });
      }
    });
  },

  onAttach() {
    if (this.refreshTimer) clearInterval(this.refreshTimer);
    this.refreshStatus();
    this.refreshTimer = setInterval(() => this.refreshStatus(), REFRESH_MS);
  },

  onDetach() {
    if (this.refreshTimer) {
      clearInterval(this.refreshTimer);
      this.refreshTimer = null;
    }
  },

  onDestroy() {
    if (this.refreshTimer) {
      clearInterval(this.refreshTimer);
      this.refreshTimer = null;
    }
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
  font-size: 19px;
  line-height: 1.0;
  font-weight: 700;
}
.gateway {
  font-size: 13px;
  line-height: 1.0;
  opacity: 0.85;
}
.ping {
  font-size: 16px;
  line-height: 1.0;
  font-weight: 700;
}
</style>
