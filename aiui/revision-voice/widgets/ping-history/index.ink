<script def>
{
  "widget": {
    "family": "1x1"
  }
}
</script>

<script setup>
const STATUS_URL = 'http://127.0.0.1:38763/ping/history';
const REFRESH_MS = 5000;
const SPARK = ['▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'];

function formatDevices(devices) {
  if (!Array.isArray(devices) || devices.length === 0) {
    return { rows: [], emptyText: 'Устройства не добавлены' };
  }

  const rows = devices.slice(0, 2).map((device, index) => {
    const rawName = String(device && device.name || 'Устройство').trim();
    const name = rawName.length > 15 ? rawName.slice(0, 14) + '…' : rawName;
    const samples = Array.isArray(device && device.samplesMs)
      ? device.samplesMs.map(value => Number(value))
          .filter(value => Number.isFinite(value) && value >= 0).slice(-24)
      : [];
    const maxValue = samples.length ? Math.max.apply(null, samples.concat([1])) : 1;
    const graph = samples.length
      ? samples.map(value => {
          const level = Math.max(1, Math.min(8, Math.round((value / maxValue) * 7) + 1));
          return SPARK[level - 1];
        }).join('')
      : '';
    const state = String(device && device.state || 'unknown').toLowerCase();
    const latest = samples.length ? samples[samples.length - 1] : null;

    return {
      id: String(device && device.id != null ? device.id : (rawName + '-' + index)),
      name: name,
      latest: latest !== null ? String(latest) + ' ms'
        : (state === 'offline' ? 'OFFLINE' : 'СБОР'),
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

  refreshStatus() {
    if (this.refreshing === true) return;
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      this.setData({
        devices: [],
        emptyText: 'AIUI: нет wx.request',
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
              && body && body.ok === true && Array.isArray(body.devices))) {
          this.setData({
            devices: [],
            emptyText: 'История пинга недоступна',
            updated: new Date().toLocaleTimeString(),
            state: 'offline'
          });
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
      fail: () => {
        this.refreshing = false;
        this.setData({
          devices: [],
          emptyText: 'Voice Bridge недоступен',
          updated: new Date().toLocaleTimeString(),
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
