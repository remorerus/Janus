<script def>
{
  "navigationBarTitleText": "Имена команд",
  "description": "Редактор пользовательских имён Wi-Fi-команд. Здесь задаются точный SSID, разговорное имя и фразы, которыми пользователь вызывает подключение. Не открывает системные настройки Wi-Fi и не хранит пароли."
}
</script>

<script setup>
const STORAGE_KEY = 'revision_wifi_command_names';
const TOKEN_KEY = 'revision_bridge_token';
const BRIDGE = 'http://127.0.0.1:38761';

function normalize(value) {
  return String(value || '').toLowerCase().replace(/ё/g, 'е').replace(/[^a-zа-я0-9]/g, '');
}
function validToken(value) {
  const token = String(value == null ? '' : value).trim();
  return /^\d{4}$/.test(token) ? token : '';
}
function readToken() {
  try {
    if (typeof wx !== 'undefined' && wx.getStorageSync) {
      const value = validToken(wx.getStorageSync(TOKEN_KEY));
      if (value) return value;
    }
  } catch (e) {}
  try {
    if (typeof localStorage !== 'undefined') return validToken(localStorage.getItem(TOKEN_KEY));
  } catch (e) {}
  return '';
}
function readMappings() {
  let value = null;
  try {
    if (typeof wx !== 'undefined' && wx.getStorageSync) value = wx.getStorageSync(STORAGE_KEY);
  } catch (e) {}
  if (!Array.isArray(value) || value.length === 0) {
    try {
      if (typeof localStorage !== 'undefined') value = JSON.parse(localStorage.getItem(STORAGE_KEY) || 'null');
    } catch (e) {}
  }
  return Array.isArray(value) ? value.filter(item => item && item.ssid && item.name) : [];
}
function saveMappings(items) {
  const value = JSON.stringify(items);
  let wxSaved = false;
  let localSaved = false;
  try {
    if (typeof wx !== 'undefined' && wx.setStorageSync) {
      wx.setStorageSync(STORAGE_KEY, items);
      wxSaved = JSON.stringify(wx.getStorageSync(STORAGE_KEY)) === value;
    }
  } catch (e) {}
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(STORAGE_KEY, value);
      localSaved = JSON.stringify(JSON.parse(localStorage.getItem(STORAGE_KEY) || 'null')) === value;
    }
  } catch (e) {}
  if (!wxSaved && !localSaved) throw new Error('AIUI не подтвердил сохранение ни в одном локальном хранилище.');
}
function bridgeRequest(path, token) {
  return new Promise((resolve, reject) => {
    if (typeof wx === 'undefined' || typeof wx.request !== 'function') {
      reject(new Error('wx.request недоступен'));
      return;
    }
    wx.request({
      url: BRIDGE + path,
      method: 'GET',
      header: token ? { 'X-Revision-Token': token } : {},
      dataType: 'json',
      timeout: 8000,
      success(res) {
        const body = res && res.data;
        if (Number(res && res.statusCode) >= 200 && Number(res.statusCode) < 300 && body && body.ok === true) resolve(body);
        else reject(new Error(body && body.message ? body.message : body && body.error ? body.error : 'HTTP ' + String(res && res.statusCode || 0)));
      },
      fail(err) { reject(new Error(err && err.errMsg || 'Voice Bridge недоступен')); }
    });
  });
}

export default {
  data: {
    ssid: '',
    name: '',
    phrases: '',
    mappings: [],
    networks: [],
    statusText: 'Укажи SSID сети, разговорное имя и одну или несколько голосовых фраз.',
    scanText: 'Список сетей ещё не загружен.',
    busy: false,
    editingIndex: -1
  },

  onLoad() {
    this.setData({ mappings: readMappings() });
    this.loadNetworks();
  },

  onSsidInput(event) { this.setData({ ssid: event.detail.value || '' }); },
  onNameInput(event) { this.setData({ name: event.detail.value || '' }); },
  onPhrasesInput(event) { this.setData({ phrases: event.detail.value || '' }); },

  async loadNetworks() {
    const token = readToken();
    if (!token) {
      this.setData({ scanText: 'Для сканирования сетей сначала задай PIN Voice Bridge в настройках агента. SSID можно ввести вручную.' });
      return;
    }
    try {
      const result = await bridgeRequest('/wifi/networks', token);
      const networks = (result.networks || []).filter(item => item && item.ssid).map(item => item.ssid);
      this.setData({
        networks,
        scanText: networks.length ? 'Выбери найденную сеть или введи SSID вручную.' : 'Сканирование выполнено, список пока пуст. Можно ввести SSID вручную.'
      });
    } catch (error) {
      this.setData({ scanText: 'Не удалось получить список сетей: ' + String(error.message || error) + '. SSID можно ввести вручную.' });
    }
  },

  selectNetwork(event) {
    const ssid = String(event && event.currentTarget && event.currentTarget.dataset && event.currentTarget.dataset.ssid || '');
    if (ssid) this.setData({ ssid, statusText: 'Выбрана сеть ' + ssid + '. Теперь задай имя команды и фразы.' });
  },

  editMapping(event) {
    const index = Number(event && event.currentTarget && event.currentTarget.dataset && event.currentTarget.dataset.index);
    const item = this.data.mappings[index];
    if (!item) return;
    this.setData({
      editingIndex: index,
      ssid: item.ssid,
      name: item.name,
      phrases: (item.phrases || []).join('\n'),
      statusText: 'Редактирование команды «' + item.name + '».'
    });
  },

  saveMapping() {
    const ssid = String(this.data.ssid || '').trim();
    const name = String(this.data.name || '').trim();
    const phrases = String(this.data.phrases || '').split(/[\n,;]+/).map(value => value.trim()).filter(Boolean);
    if (!ssid || !name || !phrases.length) {
      this.setData({ statusText: 'Заполни все три поля: SSID, имя команды и хотя бы одну голосовую фразу.' });
      return;
    }
    const mappings = this.data.mappings.slice();
    const duplicate = mappings.findIndex((item, index) => index !== this.data.editingIndex &&
      (normalize(item.name) === normalize(name) || (item.phrases || []).some(phrase => phrases.some(next => normalize(phrase) === normalize(next)))));
    if (duplicate >= 0) {
      this.setData({ statusText: 'Такое имя или голосовая фраза уже используются. Измени их, чтобы команды не пересекались.' });
      return;
    }
    const entry = { ssid, name, phrases };
    if (this.data.editingIndex >= 0 && mappings[this.data.editingIndex]) mappings[this.data.editingIndex] = entry;
    else mappings.push(entry);
    try {
      saveMappings(mappings);
      this.setData({
        mappings,
        ssid: '',
        name: '',
        phrases: '',
        editingIndex: -1,
        statusText: 'Команда «' + name + '» сохранена. Пароль Wi-Fi в AIUI не записывается.'
      });
    } catch (error) {
      this.setData({ statusText: 'Ошибка сохранения: ' + String(error.message || error) });
    }
  },

  deleteMapping(event) {
    const index = Number(event && event.currentTarget && event.currentTarget.dataset && event.currentTarget.dataset.index);
    if (!this.data.mappings[index]) return;
    const mappings = this.data.mappings.slice();
    const removed = mappings.splice(index, 1)[0];
    try {
      saveMappings(mappings);
      this.setData({
        mappings,
        statusText: 'Команда «' + removed.name + '» удалена.',
        ssid: this.data.editingIndex === index ? '' : this.data.ssid,
        name: this.data.editingIndex === index ? '' : this.data.name,
        phrases: this.data.editingIndex === index ? '' : this.data.phrases,
        editingIndex: -1
      });
    } catch (error) {
      this.setData({ statusText: 'Ошибка удаления: ' + String(error.message || error) });
    }
  },

  clearForm() {
    this.setData({ ssid: '', name: '', phrases: '', editingIndex: -1, statusText: 'Готово к добавлению новой команды.' });
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">Имена команд</text>
    <text class="status">{{statusText}}</text>
    <text class="label">SSID — точное имя Wi-Fi сети</text>
    <input value="{{ssid}}" bindinput="onSsidInput" placeholder="Например, Home_5G" />
    <text class="hint">{{scanText}}</text>
    <button bindtap="loadNetworks" disabled="{{busy}}">Обновить список сетей</button>
    <view class="network-list" wx:if="{{networks.length}}">
      <view class="network" wx:for="{{networks}}" wx:key="*this" data-ssid="{{item}}" bindtap="selectNetwork">
        <text>{{item}}</text>
      </view>
    </view>
    <text class="label">Имя команды</text>
    <input value="{{name}}" bindinput="onNameInput" placeholder="Например, Дом" />
    <text class="label">Голосовые фразы — каждая с новой строки</text>
    <textarea value="{{phrases}}" bindinput="onPhrasesInput" placeholder="Подключись домой&#10;Переключись на домашний Wi-Fi" />
    <button bindtap="saveMapping">Сохранить имя команды</button>
    <button bindtap="clearForm">Очистить поля</button>
    <text class="section">Сохранённые команды</text>
    <view class="entry" wx:for="{{mappings}}" wx:key="index">
      <text class="entry-title">{{item.name}} → {{item.ssid}}</text>
      <text class="hint">{{item.phrases[0]}}</text>
      <view class="actions">
        <button size="mini" data-index="{{index}}" bindtap="editMapping">Изменить</button>
        <button size="mini" data-index="{{index}}" bindtap="deleteMapping">Удалить</button>
      </view>
    </view>
    <text class="hint">Сохраняются только SSID, имя и фразы. Пароли Wi-Fi не читаются и не хранятся.</text>
  </view>
</page>

<style>
.panel { display:flex; flex-direction:column; gap:10px; padding:16px; color:#40ff5e; }
.heading { font-size:22px; font-weight:700; }
.status { font-size:15px; line-height:1.35; }
.label { font-size:14px; margin-top:5px; }
.hint { font-size:12px; opacity:0.85; }
input, textarea { border:1px solid #40ff5e; border-radius:8px; padding:9px; color:#40ff5e; }
textarea { min-height:76px; }
button { border:1px solid #40ff5e; color:#40ff5e; }
.section { font-size:18px; font-weight:700; margin-top:12px; }
.network, .entry { border:1px solid #40ff5e; border-radius:8px; padding:9px; margin-top:6px; }
.entry-title { font-size:15px; font-weight:700; }
.actions { display:flex; flex-direction:row; gap:8px; }
</style>
