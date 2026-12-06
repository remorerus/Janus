<script def>
{
  "widget": {
    "family": "1x2"
  }
}
</script>

<script setup>
const BRIDGE_LAB_URL = 'ws://127.0.0.1:38763/bridge?token=revision-lab-only&client=aiui-overlay';
const LEGACY_BRIDGE_PORTS = [38761, 38762];
const REFRESH_MS = 30000;

function setOffline(message, detail) {
  this.setData({
    status: message,
    detail,
    online: false,
    indicatorClass: 'offline',
    updated: 'Последняя проверка: ' + new Date().toLocaleTimeString()
  });
}

function checkBridgeLab() {
  return new Promise((resolve, reject) => {
    if (typeof WebSocket !== 'function') {
      reject(new Error('WebSocket недоступен в AIUI runtime'));
      return;
    }

    let socket;
    let settled = false;
    let timeoutId = null;

    const finish = (error, result) => {
      if (settled) return;
      settled = true;
      if (timeoutId) clearTimeout(timeoutId);
      try { if (socket) socket.close(); } catch (e) {}
      if (error) reject(error);
      else resolve(result);
    };

    try {
      socket = new WebSocket(BRIDGE_LAB_URL);
      socket.onopen = () => {
        try {
          socket.send(JSON.stringify({
            type: 'command',
            command: 'status'
          }));
        } catch (e) {
          finish(new Error('Не удалось запросить статус Bridge Lab'));
        }
      };
      socket.onmessage = event => {
        let body;
        try {
          body = JSON.parse(String(event.data));
        } catch (e) {
          finish(new Error('Bridge Lab вернул некорректный JSON'));
          return;
        }

        if (body && body.ok === true
            && body.service === 'RevisionBridgeLab'
            && body.command === 'status') {
          finish(null, body);
        } else {
          finish(new Error(body && (body.detail || body.error)
            ? String(body.detail || body.error)
            : 'Bridge Lab не подтвердил статус'));
        }
      };
      socket.onerror = () => finish(new Error('Bridge Lab WebSocket недоступен'));
      socket.onclose = event => {
        if (!settled) {
          finish(new Error('Bridge Lab закрыл канал, код ' + Number(event && event.code || 0)));
        }
      };
      timeoutId = setTimeout(() => {
        finish(new Error('Тайм-аут Bridge Lab'));
      }, 5000);
    } catch (e) {
      finish(e);
    }
  });
}

function checkLegacyVoiceBridge() {
  return new Promise((resolve, reject) => {
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      reject(new Error('AIUI runtime не предоставил HTTP-запрос'));
      return;
    }

    let index = 0;
    const tryNext = () => {
      if (index >= LEGACY_BRIDGE_PORTS.length) {
        reject(new Error('Не отвечает Voice Bridge 38761/38762'));
        return;
      }

      const port = LEGACY_BRIDGE_PORTS[index++];
      wx.request({
        url: 'http://127.0.0.1:' + port + '/health',
        method: 'GET',
        dataType: 'json',
        timeout: 5000,
        success: res => {
          const body = res && res.data;
          if (!(res && Number(res.statusCode) >= 200 && Number(res.statusCode) < 300
              && body && body.ok === true)) {
            tryNext();
            return;
          }
          resolve({ port, body });
        },
        fail: () => tryNext()
      });
    };
    tryNext();
  });
}

export default {
  data: {
    title: 'Ревижн',
    status: 'Проверяю Bridge Lab…',
    detail: 'Локальный WebSocket · 127.0.0.1:38763',
    online: false,
    indicatorClass: 'offline',
    updated: 'Автопроверка каждые 30 сек.'
  },

  async refreshStatus() {
    try {
      const body = await checkBridgeLab();
      const wifi = body.wifi || {};
      const a11y = body.accessibilityEnabled
        ? (body.accessibilityConnected
          ? 'управление Wi-Fi подключено'
          : 'управление Wi-Fi включено, но не подключено')
        : 'управление Wi-Fi через специальные возможности выключено';
      let wifiText = 'Wi-Fi выключен';
      if (wifi.connected && wifi.ssid) wifiText = 'Wi-Fi: ' + wifi.ssid;
      else if (wifi.connected) wifiText = 'Wi-Fi подключён, имя сети недоступно';
      else if (wifi.enabled) wifiText = 'Wi-Fi включён, сеть не подключена';

      this.setData({
        status: body.running === true ? 'Bridge Lab работает' : 'Bridge Lab не слушает порт',
        detail: '127.0.0.1:38763 · ' + wifiText + ' · ' + a11y,
        online: body.running === true,
        indicatorClass: body.running === true ? 'online' : 'offline',
        updated: 'Проверено: ' + new Date().toLocaleTimeString()
      });
      return;
    } catch (bridgeLabError) {
      // Keep the older Voice Bridge health endpoints as a diagnostic fallback.
      // A fallback response is labelled explicitly; it is never mistaken for Bridge Lab.
      try {
        const legacy = await checkLegacyVoiceBridge();
        const body = legacy.body;
        const mainRunning = body.mainServerRunning === true;
        const isRecovery = legacy.port === 38762 && !mainRunning;
        this.setData({
          status: mainRunning
            ? 'Voice Bridge работает · Bridge Lab недоступен'
            : (isRecovery
              ? 'Доступен только канал восстановления'
              : 'Voice Bridge не подтверждён'),
          detail: mainRunning
            ? 'Резервная проверка · HTTP 127.0.0.1:38761'
            : 'Резервная проверка · HTTP 127.0.0.1:' + legacy.port
              + ' · Bridge Lab: ' + String(bridgeLabError.message || 'нет ответа'),
          online: mainRunning,
          indicatorClass: mainRunning ? 'online' : 'offline',
          updated: 'Проверено: ' + new Date().toLocaleTimeString()
        });
        return;
      } catch (legacyError) {
        setOffline(
          'Связь с Bridge Lab и Voice Bridge потеряна',
          '38763 WebSocket; резервные HTTP-порты 38761/38762 не отвечают'
        );
      }
    }
  },

  onCreate() {
    this.refreshStatus();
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
      <view class="indicator {{indicatorClass}}"></view>
    </view>
    <text class="status">{{status}}</text>
    <text class="detail">{{detail}}</text>
    <view class="bottom">
      <text class="updated">{{updated}}</text>
      <text class="refresh" bindtap="refreshStatus">Обновить</text>
    </view>
  </view>
</widget>

<style>
.panel {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  width: 100%;
  height: 100%;
  padding: 12px;
  box-sizing: border-box;
  border: 2px solid #40ff5e;
  border-radius: 12px;
  color: #ffffff;
}
.top, .bottom {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
}
.title {
  font-size: 17px;
  font-weight: 700;
}
.indicator {
  width: 10px;
  height: 10px;
  border-radius: 50%;
}
.online { background-color: #40ff5e; }
.offline { background-color: #ff5a5a; }
.status {
  font-size: 18px;
  font-weight: 700;
}
.detail, .updated {
  font-size: 12px;
  opacity: 0.85;
}
.refresh {
  font-size: 13px;
  color: #40ff5e;
}
</style>
