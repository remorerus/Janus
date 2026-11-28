<script def>
{
  "navigationBarTitleText": "Ревижн — команды",
  "description": "Проверка голосовых команд через локальную Android-службу. Команды: статус Ревижн; открой Wi-Fi; подключись к Студио; подключись к Локал Нетворк; открой Janus.",
  "schema": {
    "data": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": ["status", "open_wifi_settings", "connect_wifi", "open_janus"],
          "description": "status — проверить мост и Wi-Fi; open_wifi_settings — открыть системные настройки Wi-Fi; connect_wifi — открыть список Wi-Fi для выбора целевой сети. Для Студио передай networkName=Studio; для Локал Нетворк передай networkName=Local_Network_5G; open_janus — открыть установленное приложение RE:Vision."
        },
        "networkName": {
          "type": "string",
          "enum": ["Studio", "Local_Network_5G"],
          "description": "Целевая сеть. Студио = Studio; Локал Нетворк = Local_Network_5G. Это две разные сети."
        }
      },
      "required": ["action"]
    }
  }
}
</script>

<script setup>
const SOCKET_URL = 'ws://127.0.0.1:38763/bridge?token=revision-lab-only';

function speak(text) {
  try {
    if (typeof wx !== 'undefined' && wx.speech && typeof wx.speech.playTTS === 'function') {
      wx.speech.playTTS(text);
    }
  } catch (e) {
    console.warn('[BridgeLab] TTS failed', e);
  }
}

function sendCommand(command, network) {
  return new Promise((resolve, reject) => {
    let settled = false;
    let socket;
    const finish = (error, result) => {
      if (settled) return;
      settled = true;
      try { if (socket) socket.close(); } catch (e) {}
      if (error) reject(error); else resolve(result);
    };
    try {
      socket = new WebSocket(SOCKET_URL);
      socket.onopen = () => {
        const payload = { type: 'command', command };
        if (network) payload.network = network;
        socket.send(JSON.stringify(payload));
      };
      socket.onmessage = event => {
        try {
          const result = JSON.parse(String(event.data));
          finish(null, result);
        } catch (e) {
          finish(new Error('Android вернул некорректный ответ.'));
        }
      };
      socket.onerror = () => finish(new Error('Локальный канал Android недоступен.'));
      socket.onclose = event => {
        if (!settled) finish(new Error('Канал закрыт. Код ' + event.code));
      };
      setTimeout(() => finish(new Error('Истекло время ожидания ответа Android.')), 8000);
    } catch (e) {
      finish(e);
    }
  });
}

function actionFromQuery(query) {
  const action = String(query && query.action || 'status').trim().toLowerCase();
  const networkName = String(query && (query.networkName || query.network || '') || '').trim();
  return { action, networkName };
}

export default {
  data: {
    status: 'Ревижн — тест команд',
    detail: 'Ожидаю голосовую команду.'
  },

  async onLoad(query) {
    const request = actionFromQuery(query || {});
    this.setData({ status: 'Выполняю: ' + request.action, detail: 'Связываюсь с Android-службой…' });
    try {
      let result;
      if (request.action === 'connect_wifi') {
        const raw = request.networkName.toLowerCase().replace(/ё/g, 'е').replace(/[^a-zа-я0-9]/g, '');
        let network = '';
        if (raw === 'studio' || raw === 'студио') network = 'Studio';
        if (raw === 'localnetwork5g' || raw === 'локалнетворк') network = 'Local_Network_5G';
        if (!network) throw new Error('Не распознана целевая сеть. Назови Студио или Локал Нетворк.');
        result = await sendCommand('connect_wifi', network);
      } else if (['status', 'open_wifi_settings', 'open_janus'].indexOf(request.action) >= 0) {
        result = await sendCommand(request.action);
      } else {
        throw new Error('Эта команда пока не поддерживается в лаборатории.');
      }

      if (!result || result.ok !== true) {
        throw new Error(result && (result.detail || result.error) || 'Android не подтвердил выполнение команды.');
      }

      let message = 'Команда принята Android.';
      if (request.action === 'status') {
        const wifi = result.wifi || {};
        if (wifi.connected && wifi.ssid) message = 'Служба Ревижн отвечает. Wi-Fi подключён к сети ' + wifi.ssid + '.';
        else if (wifi.connected) message = 'Служба Ревижн отвечает. Wi-Fi подключён, имя сети недоступно.';
        else if (wifi.enabled) message = 'Служба Ревижн отвечает. Wi-Fi включён, подключение к сети не подтверждено.';
        else message = 'Служба Ревижн отвечает. Wi-Fi выключен.';
      } else if (request.action === 'connect_wifi') {
        message = 'Открыл список Wi-Fi. Выбери сеть ' + result.targetSsid + ' и подтверди подключение. Само подключение пока не подтверждено.';
      } else if (request.action === 'open_wifi_settings') {
        message = 'Открываю системные настройки Wi-Fi.';
      } else if (request.action === 'open_janus') {
        message = 'Запрос на открытие Janus передан Android.';
      }
      this.setData({ status: message, detail: JSON.stringify(result) });
      speak(message);
    } catch (error) {
      const message = error && error.message ? error.message : String(error);
      this.setData({ status: 'Не удалось выполнить команду.', detail: message });
      speak(message);
    }
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">Ревижн — тест команд</text>
    <text class="status">{{status}}</text>
    <text class="detail">{{detail}}</text>
  </view>
</page>

<style>
.panel { display: flex; flex-direction: column; gap: 14px; padding: 18px; }
.heading { font-size: 20px; font-weight: 700; }
.status { font-size: 18px; line-height: 1.4; }
.detail { font-size: 12px; line-height: 1.35; }
</style>
