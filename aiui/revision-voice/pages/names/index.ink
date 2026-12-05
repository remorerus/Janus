<script def>
{
  "navigationBarTitleText": "Имена команд",
  "description": "Имена команд Wi-Fi. Выбирай только сети из RE:Vision → Доверенные сети, затем задавай основную голосовую фразу и варианты произношения. Не создавай и не редактируй сами Wi-Fi сети."
}
</script>

<script setup>
const BRIDGE = 'http://127.0.0.1:38768';
const LEGACY_BRIDGES = [
  'http://127.0.0.1:38766', // RE:Vision Diagnostic currently installed on Rokid
  'http://127.0.0.1:38761', // RE:Vision Release
  'http://127.0.0.1:38763'  // older bridge compatibility
];
const TOKEN_KEY = 'revision_bridge_token';
const COMMANDS_KEY = 'revision_wifi_command_names';

function validToken(value) {
  const token = String(value == null ? '' : value).trim();
  return /^\d{4}$/.test(token) ? token : '';
}

function readToken() {
  let token = '';
  try {
    if (typeof localStorage !== 'undefined') token = validToken(localStorage.getItem(TOKEN_KEY));
  } catch (e) {}
  if (!token) {
    try {
      if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
        token = validToken(wx.getStorageSync(TOKEN_KEY));
      }
    } catch (e) {}
  }
  return token;
}

function readMappings() {
  let raw = '';
  try { if (typeof localStorage !== 'undefined') raw = localStorage.getItem(COMMANDS_KEY) || ''; } catch (e) {}
  if (!raw) {
    try { if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') raw = wx.getStorageSync(COMMANDS_KEY) || ''; } catch (e) {}
  }
  try {
    const parsed = typeof raw === 'string' ? JSON.parse(raw || '[]') : raw;
    if (!Array.isArray(parsed)) return [];
    return parsed.filter(row => row && typeof row.ssid === 'string' && typeof row.commandName === 'string')
      .map(row => ({ id: String(row.id || (row.ssid + ':' + row.commandName)), ssid: row.ssid,
        commandName: row.commandName, phrases: Array.isArray(row.phrases) ? row.phrases : [],
        phrasesLabel: Array.isArray(row.phrases) && row.phrases.length ? row.phrases.join(', ') : 'нет' }));
  } catch (e) { console.warn('[RE:Vision] cannot parse legacy Wi-Fi mappings', e); return []; }
}

function requestLegacyJson(url, method, token, data) {
  return new Promise((resolve, reject) => {
    wx.request({
      url, method,
      header: { 'content-type': 'application/json', 'X-Revision-Token': token },
      data,
      dataType: 'json',
      timeout: method === 'GET' ? 7000 : 12000,
      success: result => {
        let body = result && result.data;
        if (typeof body === 'string') { try { body = JSON.parse(body); } catch (e) {} }
        const status = Number(result && result.statusCode || 0);
        if (status >= 200 && status < 300 && body && body.ok === true) resolve(body);
        else {
          const error = new Error(body && body.error || 'HTTP ' + status);
          error.statusCode = status;
          reject(error);
        }
      },
      fail: error => reject(new Error(error && error.errMsg || 'Локальный мост недоступен'))
    });
  });
}

async function syncLegacyConfig(token) {
  if (!token) return false;
  for (const legacyBridge of LEGACY_BRIDGES) {
    try {
      const snapshot = await requestLegacyJson(legacyBridge + '/bridge/export', 'GET', token);
      if (!snapshot || Number(snapshot.schemaVersion) !== 1) continue;
      const imported = await requestLegacyJson(BRIDGE + '/bridge/import', 'POST', token, snapshot);
      if (imported && imported.ok === true && imported.imported === true) return true;
    } catch (error) {
      // A 401 from a live source means the PIN is wrong; do not probe other
      // packages with the same PIN and consume their authentication attempts.
      if (error && error.statusCode === 401) return false;
    }
  }
  return false;
}
function requestMappings(token, method, rows) {
  return new Promise((resolve, reject) => {
    wx.request({ url: BRIDGE + '/wifi/command-names', method,
      header: { 'content-type': 'application/json', 'X-Revision-Token': token },
      data: method === 'PUT' ? { mappings: rows } : undefined, dataType: 'json', timeout: 12000,
      success(result) {
        let body = result && result.data;
        if (typeof body === 'string') { try { body = JSON.parse(body); } catch (e) {} }
        const status = Number(result && result.statusCode || 0);
        if (status >= 200 && status < 300 && body && body.ok === true) resolve(body);
        else reject(new Error(body && (body.message || body.error) || 'HTTP ' + status));
      },
      fail(error) { reject(new Error(error && error.errMsg ? error.errMsg : 'Не удалось обратиться к RE:Vision')); }
    });
  });
}

async function saveMappings(rows) {
  const token = readToken();
  if (!token) throw new Error('Не найден PIN Voice Bridge.');
  const result = await requestMappings(token, 'PUT', rows);
  const serialized = JSON.stringify(result.mappings || rows);
  try { if (typeof wx !== 'undefined' && typeof wx.setStorageSync === 'function') wx.setStorageSync(COMMANDS_KEY, serialized); } catch (e) {}
  try { if (typeof localStorage !== 'undefined') localStorage.setItem(COMMANDS_KEY, serialized); } catch (e) {}
  return result.mappings || rows;
}

function normalize(value) {
  return String(value || '').toLowerCase().replace(/ё/g, 'е').replace(/[^a-zа-я0-9]/g, '');
}

function requestTrustedNetworks(token) {
  return new Promise((resolve, reject) => {
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      reject(new Error('wx.request недоступен в AIUI runtime'));
      return;
    }
    wx.request({
      url: BRIDGE + '/wifi/trusted',
      method: 'GET',
      header: { 'content-type': 'application/json', 'X-Revision-Token': token },
      dataType: 'json',
      timeout: 12000,
      success(result) {
        let body = result && result.data;
        if (typeof body === 'string') {
          try { body = JSON.parse(body); } catch (e) {}
        }
        const status = Number(result && result.statusCode || 0);
        if (status >= 200 && status < 300 && body && body.ok === true) resolve(body);
        else reject(new Error(body && (body.message || body.error) || 'HTTP ' + status));
      },
      fail(error) {
        reject(new Error(error && error.errMsg ? error.errMsg : 'Не удалось обратиться к RE:Vision'));
      }
    });
  });
}

export default {
  data: {
    trustedNetworks: [],
    records: [],
    selectedSsid: '',
    commandName: '',
    phrasesText: '',
    editingId: '',
    loading: false,
    statusText: 'Загружаю список доверенных сетей RE:Vision…'
  },

  onLoad() {
    this.setData({ records: readMappings() });
    this.loadTrustedNetworks();
  },

  async loadTrustedNetworks() {
    const token = readToken();
    if (!token) {
      this.setData({
        loading: false,
        statusText: 'Сначала настрой PIN Voice Bridge в настройках агента. Доверенные сети не загружены.'
      });
      return;
    }
    this.setData({ loading: true, statusText: 'Синхронизирую Voice Bridge и читаю доверенные сети…' });
    try {
      await syncLegacyConfig(token);
      const result = await requestTrustedNetworks(token);
      let storedMappings = await requestMappings(token, 'GET');
      let rows = Array.isArray(storedMappings.mappings) ? storedMappings.mappings : [];
      // One-time migration of mappings created by older AIUI builds into RE:Vision's shared store.
      if (rows.length === 0) {
        const legacy = readMappings();
        if (legacy.length) {
          storedMappings = await requestMappings(token, 'PUT', legacy);
          rows = Array.isArray(storedMappings.mappings) ? storedMappings.mappings : legacy;
        }
      }
      this.setData({ records: rows.map(row => ({ ...row, phrasesLabel: row.phrases && row.phrases.length ? row.phrases.join(', ') : 'нет' })) });
      const networks = (Array.isArray(result.networks) ? result.networks : [])
        .map(item => ({ ssid: String(item && item.ssid || '').trim() }))
        .filter(item => item.ssid);
      const current = this.data.selectedSsid;
      const selectedSsid = networks.some(item => item.ssid === current) ? current : '';
      this.setData({
        trustedNetworks: networks,
        selectedSsid,
        loading: false,
        statusText: networks.length
          ? 'Загружено доверенных сетей: ' + networks.length + '. Выбери сеть ниже.'
          : 'В RE:Vision пока нет доверенных сетей. Добавь их в настройках RE:Vision → Доверенные сети.'
      });
    } catch (error) {
      console.warn('[RE:Vision] trusted Wi-Fi list request failed', error);
      this.setData({
        loading: false,
        statusText: 'Не удалось получить доверенные сети RE:Vision: ' + String(error.message || error)
      });
    }
  },

  selectNetwork(event) {
    const ssid = String(event && event.currentTarget && event.currentTarget.dataset
      ? event.currentTarget.dataset.ssid || '' : '').trim();
    if (!ssid) return;
    this.setData({ selectedSsid: ssid, statusText: 'Выбрана существующая сеть: ' + ssid });
  },

  onCommandInput(event) {
    this.setData({ commandName: event && event.detail ? event.detail.value || '' : '' });
  },

  onPhrasesInput(event) {
    this.setData({ phrasesText: event && event.detail ? event.detail.value || '' : '' });
  },

  editRecord(event) {
    const id = String(event && event.currentTarget && event.currentTarget.dataset
      ? event.currentTarget.dataset.recordId || '' : '');
    const row = this.data.records.find(item => item.id === id);
    if (!row) return;
    this.setData({
      editingId: row.id,
      selectedSsid: row.ssid,
      commandName: row.commandName,
      phrasesText: (row.phrases || []).join('\n'),
      statusText: 'Редактирование команды для сети: ' + row.ssid
    });
  },

  async removeRecord(event) {
    const id = String(event && event.currentTarget && event.currentTarget.dataset
      ? event.currentTarget.dataset.recordId || '' : '');
    const rows = this.data.records.filter(item => item.id !== id);
    try {
      const saved = await saveMappings(rows);
      this.setData({ records: saved.map(row => ({ ...row, phrasesLabel: row.phrases && row.phrases.length ? row.phrases.join(', ') : 'нет' })), statusText: 'Привязка удалена. Сама Wi-Fi сеть не затронута.' });
      if (this.data.editingId === id) this.clearForm();
    } catch (error) {
      this.setData({ statusText: 'Не удалось удалить привязку: ' + String(error.message || error) });
    }
  },

  clearForm() {
    this.setData({
      editingId: '',
      selectedSsid: '',
      commandName: '',
      phrasesText: '',
      statusText: 'Форма очищена. Выбери сеть из доверенного списка.'
    });
  },

  async saveRecord() {
    const ssid = String(this.data.selectedSsid || '').trim();
    const commandName = String(this.data.commandName || '').trim();
    const trusted = this.data.trustedNetworks.some(item => item.ssid === ssid);
    if (!trusted) {
      this.setData({ statusText: 'Сначала выбери сеть из списка RE:Vision → Доверенные сети.' });
      return;
    }
    if (!commandName) {
      this.setData({ statusText: 'Введи основную фразу команды.' });
      return;
    }
    const phrases = [];
    const seen = new Set([normalize(commandName)]);
    String(this.data.phrasesText || '').split(/[\r\n,;]+/).forEach(value => {
      const phrase = value.trim();
      const key = normalize(phrase);
      if (phrase && key && !seen.has(key)) {
        seen.add(key);
        phrases.push(phrase);
      }
    });

    const editingId = String(this.data.editingId || '');
    const rows = this.data.records.filter(item => item.id !== editingId);
    const ownAliases = [commandName].concat(phrases).map(normalize);
    let conflict = null;
    for (const item of rows) {
      const existingAliases = [item.commandName].concat(item.phrases || []);
      const matchedAlias = existingAliases.find(alias => ownAliases.includes(normalize(alias)));
      if (matchedAlias) {
        const currentAlias = [commandName].concat(phrases).find(alias => normalize(alias) === normalize(matchedAlias));
        conflict = { item, existingAlias: matchedAlias, currentAlias: currentAlias || matchedAlias };
        break;
      }
    }
    if (conflict) {
      this.setData({
        statusText: 'Конфликт: фраза «' + conflict.currentAlias + '» уже используется для сети «' +
          conflict.item.ssid + '» (вариант: «' + conflict.existingAlias + '»). Измени эту фразу.'
      });
      return;
    }

    const id = editingId || String(Date.now()) + '-' + normalize(ssid);
    rows.push({ id, ssid, commandName, phrases, phrasesLabel: phrases.length ? phrases.join(', ') : 'нет' });
    try {
      const saved = await saveMappings(rows);
      this.setData({
        records: saved.map(row => ({ ...row, phrasesLabel: row.phrases && row.phrases.length ? row.phrases.join(', ') : 'нет' })),
        editingId: '',
        selectedSsid: '',
        commandName: '',
        phrasesText: '',
        statusText: 'Команда сохранена для сети «' + ssid + '». Wi-Fi настройки и сама сеть не изменялись.'
      });
      try { wx.speech.playTTS('Имя команды сохранено.'); } catch (e) {}
    } catch (error) {
      this.setData({ statusText: 'Не удалось сохранить команду: ' + String(error.message || error) });
    }
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">Имена команд</text>
    <text class="detail">Список берётся из RE:Vision → Доверенные сети. Новые Wi-Fi сети здесь не создаются.</text>
    <button bindtap="loadTrustedNetworks" disabled="{{loading}}">Обновить доверенные сети</button>

    <text class="section">1. Выбери существующую сеть</text>
    <view ink:if="{{trustedNetworks.length === 0}}">
      <text class="detail">Доверенные сети не найдены. Добавь сеть в настройках RE:Vision.</text>
    </view>
    <button ink:for="{{trustedNetworks}}" ink:key="ssid" data-ssid="{{item.ssid}}" bindtap="selectNetwork">
      {{item.ssid}}
    </button>
    <text class="selected" ink:if="{{selectedSsid}}">Выбрана: {{selectedSsid}}</text>

    <text class="section">2. Назови голосовую команду</text>
    <input value="{{commandName}}" bindinput="onCommandInput" placeholder="Например: подключись к домашней сети" />
    <text class="hint">Варианты произношения — по одному на строку или через запятую</text>
    <textarea value="{{phrasesText}}" bindinput="onPhrasesInput" placeholder="домашний Wi-Fi&#10;подключи домашнюю" />

    <button bindtap="saveRecord" disabled="{{loading}}">Сохранить имя команды</button>
    <button bindtap="clearForm">Очистить форму</button>

    <text class="section">Сохранённые имена команд</text>
    <view ink:if="{{records.length === 0}}">
      <text class="detail">Пока нет привязок.</text>
    </view>
    <view class="record" ink:for="{{records}}" ink:key="id">
      <text class="recordTitle">{{item.commandName}}</text>
      <text class="detail">Сеть: {{item.ssid}}</text>
      <text class="detail">Варианты: {{item.phrasesLabel}}</text>
      <view class="actions">
        <button data-record-id="{{item.id}}" bindtap="editRecord">Изменить</button>
        <button data-record-id="{{item.id}}" bindtap="removeRecord">Удалить</button>
      </view>
    </view>
    <text class="status">{{statusText}}</text>
  </view>
</page>

<style>
.panel {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px;
  color: #40ff5e;
}
.heading { font-size: 19px; font-weight: 700; }
.section { font-size: 15px; font-weight: 700; margin-top: 4px; }
.detail, .hint { font-size: 12px; line-height: 1.25; opacity: 0.9; }
.selected { font-size: 13px; font-weight: 700; }
input, textarea {
  border: 1px solid #40ff5e;
  border-radius: 6px;
  padding: 5px 7px;
  color: #40ff5e;
  min-height: 34px;
  font-size: 13px;
}
textarea { min-height: 52px; }
button {
  border: 1px solid #40ff5e;
  color: #40ff5e;
  min-height: 32px;
  padding: 4px 8px;
  font-size: 13px;
}
.record {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 7px;
  border: 1px solid #40ff5e;
  border-radius: 6px;
}
.recordTitle { font-size: 14px; font-weight: 700; }
.actions { display: flex; flex-direction: row; gap: 6px; }
.status { font-size: 12px; margin-top: 5px; line-height: 1.25; }
</style>
