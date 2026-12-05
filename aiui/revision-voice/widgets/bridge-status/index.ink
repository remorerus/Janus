<script def>
{
  "widget": {
    "family": "1x2"
  }
}
</script>

<script setup>
const BRIDGE_URL = 'http://127.0.0.1:38764/dashboard/status';
const REFRESH_MS = 30000;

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
  if (!Array.isArray(devices) || devices.length === 0) {
    return { rows: [], emptyText: 'Устройства не добавлены', moreText: '' };
  }
  const visible = devices.slice(0, 3).map((device, index) => {
    const name = String(device && device.name || 'Устройство').trim();
    const online = device && device.online === true;
    const ip = String(device && device.ip || '').trim();
    const ipLabel = ip
      ? 'IP ' + ip + (device.ipCurrent === true ? '' : ' · последний')
      : 'IP —';
    return {
      id: String(device && device.id != null ? device.id : (name + '-' + index)),
      name: name,
      state: online ? 'В СЕТИ' : 'НЕ В СЕТИ',
      ip: ipLabel,
      ssh: formatSsh(device && device.ssh),
      agent: formatAgent(device && device.agent)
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
    title: 'RE:Vision',
    wifi: 'Wi-Fi: проверка…',
    devices: [],
    emptyText: 'Читаю устройства…',
    moreText: '',
    updated: 'Автообновление · 30 сек.',
    state: 'loading',
    error: ''
  },

  refreshStatus() {
    if (this.refreshing === true) return;
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      this.setData({
        devices: [],
        emptyText: 'Нет доступа к локальному мосту',
        moreText: '',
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
      timeout: 30000,
            success: (res) => {
        this.refreshing = false;
        const body = res && res.data;
        if (!(res && Number(res.statusCode) >= 200 && Number(res.statusCode) < 300
              && body && body.ok === true && Array.isArray(body.devices))) {
          const unauthorized = res && Number(res.statusCode) === 401;
          const errorCode = body && body.error ? String(body.error) : '';
          const detail = body && body.detail ? String(body.detail) : '';
          const statusMessage = unauthorized
            ? 'Проверь ключ Voice Bridge в настройках агента'
            : errorCode === 'voice_bridge_unavailable'
              ? 'Voice Bridge не ответил' + (detail ? ' · ' + detail : '')
              : errorCode
                ? 'Ошибка моста: ' + errorCode + (detail ? ' · ' + detail : '')
                : 'Не удалось прочитать статусы устройств';
          this.setData({
            wifi: 'RE:Vision · ' + (unauthorized ? 'ключ не принят' : 'нет ответа'),
            devices: [],
            emptyText: statusMessage,
            moreText: '',
            updated: 'Проверка: ' + new Date().toLocaleTimeString(),
            state: 'offline',
            error: ''
          });
          return;
        }

        const wifiLine = formatWifi(body.wifi);
        const deviceView = formatDevices(body.devices);
        const anyOnline = body.devices.some(item => item && item.online === true);
        this.setData({
          wifi: wifiLine,
          devices: deviceView.rows,
          emptyText: deviceView.emptyText,
          moreText: deviceView.moreText,
          updated: 'Обновлено ' + new Date().toLocaleTimeString(),
          state: anyOnline ? 'online' : 'offline',
          error: ''
        });
      },
      fail: (error) => {
        this.refreshing = false;
        this.setData({
          wifi: 'RE:Vision · нет связи',
          devices: [],
          emptyText: 'Локальный Bridge Lab недоступен',
          moreText: '',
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
    <text class="wifi-line">{{wifi}}</text>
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
  font-size: 25px;
  font-weight: 700;
}
.wifi-line {
  font-size: 15px;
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
  font-size: 20px;
  font-weight: 700;
}
.device-state {
  font-size: 16px;
  opacity: 0.8;
}
.device-details, .empty, .more {
  font-size: 16px;
  line-height: 1.2;
}
.more, .empty {
  opacity: 0.75;
}
.updated {
  font-size: 16px;
  opacity: 0.65;
  margin-top: 2px;
}
</style>
