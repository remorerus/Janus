<script def>
{
  "widget": {
    "family": "1x2"
  }
}
</script>

<script setup>
const STATUS_URL = 'http://127.0.0.1:38761/dashboard/status';
const TOKEN_KEY = 'revision_bridge_token';
const REFRESH_MS = 30000;

function readToken() {
  let token = '';
  try {
    if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
      token = String(wx.getStorageSync(TOKEN_KEY) || '').trim();
    }
  } catch (ignored) {}
  if (!/^\\d{4}$/.test(token)) {
    try {
      if (typeof localStorage !== 'undefined') {
        token = String(localStorage.getItem(TOKEN_KEY) || '').trim();
      }
    } catch (ignored) {}
  }
  return /^\\d{4}$/.test(token) ? token : '';
}

export default {
  data: {
    label: 'Wi-Fi',
    network: 'Проверка подключения…',
    state: 'loading',
    updated: ''
  },

  refreshStatus() {
    if (this.refreshing === true) return;
    const token = readToken();
    if (!token || typeof wx === 'undefined' || typeof wx.request !== 'function') {
      this.setData({
        network: 'Нет данных о подключении',
        state: 'offline'
      });
      return;
    }

    this.refreshing = true;
    wx.request({
      url: STATUS_URL,
      method: 'GET',
      dataType: 'json',
      timeout: 15000,
      header: { 'x-revision-token': token },
      success: (res) => {
        this.refreshing = false;
        const body = res && res.data;
        if (!(res && Number(res.statusCode) >= 200 && Number(res.statusCode) < 300
              && body && body.ok === true && body.wifi)) {
          this.setData({ network: 'Нет данных о подключении', state: 'offline' });
          return;
        }
        const wifi = body.wifi;
        if (wifi.enabled !== true) {
          this.setData({ network: 'Wi-Fi выключен', state: 'offline', updated: new Date().toLocaleTimeString() });
          return;
        }
        if (wifi.connected !== true) {
          this.setData({ network: 'Нет подключения', state: 'offline', updated: new Date().toLocaleTimeString() });
          return;
        }
        const ssid = String(wifi.ssid || '').trim();
        const validSsid = ssid && ssid !== '<unknown ssid>';
        this.setData({
          network: validSsid ? ssid : 'Подключено · SSID недоступен',
          state: 'online',
          updated: new Date().toLocaleTimeString()
        });
      },
      fail: () => {
        this.refreshing = false;
        this.setData({ network: 'Нет связи с RE:Vision', state: 'offline' });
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
    <text class="label">{{label}}</text>
    <text class="network">{{network}}</text>
  </view>
</widget>

<style>
.wifi-widget {
  display: flex;
  flex-direction: column;
  justify-content: center;
  width: 100%;
  height: 100%;
  padding: 3px 6px;
  box-sizing: border-box;
  color: #40ff5e;
  background-color: transparent;
}
.label {
  font-size: 8px;
  opacity: 0.75;
}
.network {
  font-size: 11px;
  font-weight: 700;
}
</style>
