<script def>
{
  "widget": {
    "family": "1x2"
  }
}
</script>

<script setup>
const BRIDGE_URL = 'http://127.0.0.1:38761/dashboard/status';
const TOKEN_KEY = 'revision_bridge_token';
const REFRESH_MS = 30000;

function readToken() {
  let token = '';
  try {
    if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
      token = String(wx.getStorageSync(TOKEN_KEY) || '').trim();
    }
  } catch (ignored) {}
  if (!/^\d{4}$/.test(token)) {
    try {
      if (typeof localStorage !== 'undefined') {
        token = String(localStorage.getItem(TOKEN_KEY) || '').trim();
      }
    } catch (ignored) {}
  }
  return /^\d{4}$/.test(token) ? token : '';
}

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
    case -1: return 'Agent не сопряжён';
    default: return 'Agent …';
  }
}

function formatDevices(devices) {
  if (!Array.isArray(devices) || devices.length === 0) return 'Устройства не добавлены';
  const visible = devices.slice(0, 3);
  const lines = [];
  visible.forEach(device => {
    const name = String(device && device.name || 'Устройство').trim();
    const online = device && device.online === true;
    const ip = String(device && device.ip || '').trim();
    const ipLabel = ip
      ? 'IP ' + ip + (device.ipCurrent === true ? '' : ' · последний')
      : 'IP —';
    lines.push((online ? '● ' : '○ ') + name + ' · ' + (online ? 'В СЕТИ' : 'НЕ В СЕТИ'));
    lines.push(ipLabel + '   ' + formatSsh(device && device.ssh) + '   ' + formatAgent(device && device.agent));
  });
  if (devices.length > visible.length) lines.push('+' + (devices.length - visible.length) + ' устройств');
  return lines.join('\n');
}

export default {
  data: {
    title: 'RE:Vision',
    wifi: 'Wi-Fi: проверка…',
    devices: 'Читаю устройства…',
    updated: 'Автообновление · 30 сек.',
    state: 'loading',
    error: ''
  },

  refreshStatus() {
    if (this.refreshing === true) return;
    const token = readToken();
    if (!token) {
      this.setData({
        wifi: 'RE:Vision · нет ключа связи',
        devices: 'Открой агент Ревижн и проверь ключ Voice Bridge',
        updated: '',
        state: 'offline',
        error: ''
      });
      return;
    }
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      this.setData({
        devices: 'Нет доступа к локальному мосту',
        state: 'offline',
        error: 'AIUI runtime не предоставил wx.request'
      });
      return;
    }

    this.refreshing = true;
    wx.request({
      url: BRIDGE_URL,
      method: 'GET',
      dataType: 'json',
      timeout: 15000,
      header: { 'x-revision-token': token },
      success: (res) => {
        this.refreshing = false;
        const body = res && res.data;
        if (!(res && Number(res.statusCode) >= 200 && Number(res.statusCode) < 300
              && body && body.ok === true && Array.isArray(body.devices))) {
          const unauthorized = res && Number(res.statusCode) === 401;
          this.setData({
            wifi: 'RE:Vision · ' + (unauthorized ? 'ключ не принят' : 'нет ответа'),
            devices: unauthorized
              ? 'Проверь ключ Voice Bridge в настройках агента'
              : 'Не удалось прочитать статусы устройств',
            updated: 'Проверка: ' + new Date().toLocaleTimeString(),
            state: 'offline',
            error: ''
          });
          return;
        }

        const wifiLine = formatWifi(body.wifi);
        const deviceLines = formatDevices(body.devices);
        const anyOnline = body.devices.some(item => item && item.online === true);
        this.setData({
          wifi: wifiLine,
          devices: deviceLines,
          updated: 'Обновлено ' + new Date().toLocaleTimeString(),
          state: anyOnline ? 'online' : 'offline',
          error: ''
        });
      },
      fail: (error) => {
        this.refreshing = false;
        this.setData({
          wifi: 'RE:Vision · нет связи',
          devices: 'Локальный Voice Bridge недоступен',
          updated: 'Последняя проверка: ' + new Date().toLocaleTimeString(),
          state: 'offline',
          error: error && error.errMsg ? String(error.errMsg) : ''
        });
      }
    });
  },

  onCreate() {},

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
  <view class="panel" bindtap="refreshStatus">
    <view class="top">
      <text class="title">{{title}}</text>
      <view class="indicator {{state}}"></view>
    </view>
    <text class="wifi">{{wifi}}</text>
    <text class="devices">{{devices}}</text>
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
  margin-bottom: 2px;
}
.title {
  font-size: 10px;
  font-weight: 700;
}
.indicator {
  width: 5px;
  height: 5px;
  border-radius: 50%;
}
.online { background-color: #40ff5e; }
.offline { background-color: #ff5a5a; }
.loading { background-color: #e4c45c; }
.wifi {
  font-size: 10px;
  font-weight: 700;
  margin-bottom: 2px;
}
.devices {
  font-size: 8px;
  line-height: 1.25;
  white-space: pre-wrap;
}
.updated {
  font-size: 7px;
  opacity: 0.65;
  margin-top: 2px;
}
</style>
