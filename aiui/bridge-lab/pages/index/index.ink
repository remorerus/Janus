<script def>
{
  "navigationBarTitleText": "Ревижн — команды",
  "description": "Команды: статус Ревижн; открой Wi-Fi; включи Wi-Fi; выключи Wi-Fi; подключись к Студио; подключись к Локал Нетворк; открой специальные возможности; открой Janus.",
  "schema": {
    "data": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": ["status", "open_wifi_settings", "open_accessibility_settings", "wifi_enable", "wifi_disable", "connect_wifi", "open_janus"],
          "description": "status — состояние моста и Wi-Fi; open_wifi_settings — настройки Wi-Fi; open_accessibility_settings — экран ручного включения службы управления Wi-Fi; wifi_enable — на RV101 сначала best-effort запрос AssistServer settings_wifi_enable=true, затем WifiManager и при необходимости Accessibility; сам broadcast НЕ доказывает включение. wifi_disable — WifiManager и при необходимости Accessibility; settings_wifi_enable=false не отправлять, пока этот вариант не подтверждён на очках. КРИТИЧЕСКИ ВАЖНО: никогда не говори, что Wi-Fi включён или выключен, пока ответ Android не содержит одновременно ok=true и verified=true. Если ok=false или verified не true, сообщи пользователю ошибку из detail/error и прямо скажи, что Wi-Fi не переключён; connect_wifi — выбрать сохранённую сеть. Для Студио networkName=Studio; для Локал Нетворк networkName=Local_Network_5G; open_janus — открыть RE:Vision."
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
const SOCKET_URL = 'ws://127.0.0.1:38763/bridge?token=revision-lab-only&client=aiui-lab';

function speak(text) {
  try {
    if (typeof wx !== 'undefined' && wx.speech && typeof wx.speech.playTTS === 'function') wx.speech.playTTS(text);
  } catch (e) { console.warn('[BridgeLab] TTS failed', e); }
}

const AIUI_DIAG_STORAGE_KEY = 'revision_bridge_lab_ws_diag';
const AIUI_DIAG_MAX_EVENTS = 40;

function readAiuiDiagQueue() {
  try {
    if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
      const value = wx.getStorageSync(AIUI_DIAG_STORAGE_KEY);
      return Array.isArray(value) ? value : [];
    }
  } catch (e) {
    console.warn('[BridgeLab] Cannot read persisted diagnostic queue', e);
  }
  return [];
}

function writeAiuiDiagQueue(queue) {
  try {
    if (typeof wx !== 'undefined' && typeof wx.setStorageSync === 'function') {
      wx.setStorageSync(AIUI_DIAG_STORAGE_KEY, queue);
      return true;
    }
  } catch (e) {
    console.warn('[BridgeLab] Cannot persist diagnostic queue', e);
  }
  return false;
}

function recordAiuiDiag(command, attempt, eventName, detail) {
  try {
    const queue = readAiuiDiagQueue();
    queue.push({
      timeMs: Date.now(),
      command: String(command || '').slice(0, 32),
      attempt: Number(attempt || 0),
      event: String(eventName || 'UNKNOWN').slice(0, 32),
      detail: String(detail || '').replace(/[\\r\\n]/g, ' ').slice(0, 100)
    });
    if (queue.length > AIUI_DIAG_MAX_EVENTS) {
      queue.splice(0, queue.length - AIUI_DIAG_MAX_EVENTS);
    }
    writeAiuiDiagQueue(queue);
  } catch (e) {
    console.warn('[BridgeLab] Diagnostic event could not be stored', e);
  }
}

function removeReportedAiuiDiagEvents(count) {
  const queue = readAiuiDiagQueue();
  writeAiuiDiagQueue(queue.slice(Math.max(0, count)));
}

function sendCommandOnce(command, network, attempt) {
  return new Promise((resolve, reject) => {
    let settled = false;
    let socket;
    let timeoutId;
    let originalResult = null;
    let awaitingDiagAck = false;
    let reportCount = 0;
    const startedAt = Date.now();
    recordAiuiDiag(command, attempt, 'CONNECT_START', '');

    const finish = (error, result) => {
      if (settled) return;
      settled = true;
      if (timeoutId) clearTimeout(timeoutId);
      try { if (socket) socket.close(); } catch (e) {}
      if (error) reject(error); else resolve(result);
    };

    try {
      socket = new WebSocket(SOCKET_URL);
      socket.onopen = () => {
        recordAiuiDiag(command, attempt, 'WEBSOCKET_OPEN',
          'elapsedMs=' + (Date.now() - startedAt));
        const payload = { type: 'command', command };
        if (network) payload.network = network;
        try {
          socket.send(JSON.stringify(payload));
        } catch (e) {
          recordAiuiDiag(command, attempt, 'COMMAND_SEND_ERROR', 'send_failed');
          finish(new Error('Не удалось отправить команду Android.'));
        }
      };
      socket.onmessage = event => {
        let parsed;
        try {
          parsed = JSON.parse(String(event.data));
        } catch (e) {
          recordAiuiDiag(command, attempt, 'RESPONSE_PARSE_ERROR', 'invalid_json');
          finish(new Error('Android вернул некорректный ответ.'));
          return;
        }

        if (awaitingDiagAck) {
          if (parsed && parsed.ok === true && Number(parsed.received) === reportCount) {
            removeReportedAiuiDiagEvents(reportCount);
          } else {
            recordAiuiDiag(command, attempt, 'DIAG_REPORT_NOT_ACCEPTED',
              'acknowledgement_not_confirmed');
          }
          finish(null, originalResult);
          return;
        }

        originalResult = parsed;
        recordAiuiDiag(command, attempt, 'COMMAND_RESPONSE',
          'ok=' + (parsed.ok === true)
          + ' verified=' + (parsed.verified === true)
          + ' error=' + String(parsed.error || 'none').slice(0, 32)
          + ' elapsedMs=' + (Date.now() - startedAt));

        const pendingEvents = readAiuiDiagQueue();
        if (pendingEvents.length > 0 && command !== 'aiui_diag_report') {
          awaitingDiagAck = true;
          reportCount = pendingEvents.length;
          try {
            socket.send(JSON.stringify({
              type: 'command',
              command: 'aiui_diag_report',
              reportId: String(Date.now()),
              events: pendingEvents
            }));
            return;
          } catch (e) {
            recordAiuiDiag(command, attempt, 'DIAG_REPORT_SEND_ERROR', 'send_failed');
          }
        }
        finish(null, parsed);
      };
      socket.onerror = () => {
        recordAiuiDiag(command, attempt, 'WEBSOCKET_ERROR',
          'elapsedMs=' + (Date.now() - startedAt));
        finish(new Error('Локальный канал Android недоступен.'));
      };
      socket.onclose = event => {
        if (!settled) {
          recordAiuiDiag(command, attempt, 'WEBSOCKET_CLOSE',
            'code=' + Number(event && event.code || 0)
            + ' elapsedMs=' + (Date.now() - startedAt));
          finish(new Error('Канал закрыт. Код ' + Number(event && event.code || 0)));
        }
      };
      timeoutId = setTimeout(() => {
        recordAiuiDiag(command, attempt, 'TIMEOUT',
          'elapsedMs=' + (Date.now() - startedAt));
        finish(new Error('Истекло время ожидания ответа Android.'));
      }, 8000);
    } catch (e) {
      recordAiuiDiag(command, attempt, 'WEBSOCKET_CREATE_ERROR', 'constructor_failed');
      finish(e);
    }
  });
}

async function sendCommand(command, network) {
  const delays = [400, 1200];
  let lastError;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      return await sendCommandOnce(command, network, attempt + 1);
    } catch (error) {
      lastError = error;
      if (attempt < delays.length) {
        recordAiuiDiag(command, attempt + 1, 'RETRY_SCHEDULED',
          'delayMs=' + delays[attempt]);
        await new Promise(resolve => setTimeout(resolve, delays[attempt]));
      }
    }
  }
  throw lastError || new Error('Локальный канал Android недоступен.');
}

function actionFromQuery(query) {
  const action = String(query && query.action || 'status').trim().toLowerCase();
  const networkName = String(query && (query.networkName || query.network || '') || '').trim();
  return { action, networkName };
}

export default {
  data: { status: 'Ревижн — тест команд', detail: 'Ожидаю голосовую команду.' },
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
      } else if (['status', 'open_wifi_settings', 'open_accessibility_settings', 'wifi_enable', 'wifi_disable', 'open_janus'].indexOf(request.action) >= 0) {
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
        const a11y = result.accessibilityEnabled ? (result.accessibilityConnected ? 'Служба управления Wi-Fi подключена.' : 'Служба управления Wi-Fi включена, но не подключена.') : 'Управление Wi-Fi специальными возможностями пока выключено.';
        if (wifi.connected && wifi.ssid) message = 'Ревижн на связи. Wi-Fi подключён к ' + wifi.ssid + '. ' + a11y;
        else if (wifi.connected) message = 'Ревижн на связи. Wi-Fi подключён, имя сети недоступно. ' + a11y;
        else if (wifi.enabled) message = 'Ревижн на связи. Wi-Fi включён, сеть не подключена. ' + a11y;
        else message = 'Ревижн на связи. Wi-Fi выключен. ' + a11y;
      } else if (request.action === 'connect_wifi') {
        if (result.alreadyConnected) message = 'Уже подключено к ' + result.targetSsid + '.';
        else message = 'Открыт список Wi-Fi. Пытаюсь выбрать сохранённую сеть ' + result.targetSsid + '. Если появится запрос пароля или подтверждения, потребуется действие пользователя.';
      } else if (request.action === 'wifi_enable' || request.action === 'wifi_disable') {
        message = result.verified ? (result.wifi && result.wifi.enabled ? 'Wi-Fi включён. Проверка подтвердила результат.' : 'Wi-Fi выключен. Проверка подтвердила результат.') : 'Не удалось подтвердить переключение Wi-Fi.';
      } else if (request.action === 'open_accessibility_settings') {
        message = 'Открыты специальные возможности. Включи службу Ревижн — управление Wi-Fi вручную, затем повтори команду.';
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