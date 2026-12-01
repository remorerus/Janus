<script def>
{
  "navigationBarTitleText": "Редактор команд",
  "description": "Универсальный каталог голосовых команд RE:Vision. Редактирует фразы и параметры существующих действий, позволяет добавлять пользовательские команды."
}
</script>

<script setup>
const KEY = 'revision_command_registry';
const BRIDGE = 'http://127.0.0.1:38761';
const TOKEN_KEY = 'revision_bridge_token';
const ACTIONS = ["list","status","wake","shutdown","wifi_enable","wifi_disable","wifi","wifi_connect","wifi_status","wifi_list","wifi_names","bridge_settings","show_widget","windows_status","windows_lock","windows_launch","windows_ssh_launch","windows_shutdown","windows_restart","windows_cancel_shutdown","open_app"];
const DEFAULTS = [
  {id:'builtin-list',name:'Список сохранённых устройств',action:'list',phrases:['покажи устройства','список устройств','какие устройства сохранены','перечисли сохранённые устройства','что у меня сохранено']},
  {id:'builtin-status',name:'Проверить устройство',action:'status',phrases:['проверь устройство','проверить устройство','статус устройства']},
  {id:'builtin-wake',name:'Включить устройство',action:'wake',phrases:['включи устройство','включить устройство','разбуди устройство','включи компьютер']},
  {id:'builtin-shutdown',name:'Выключить устройство',action:'shutdown',phrases:['выключи компьютер','выключи устройство','выключить компьютер','выключить устройство']},
  {id:'builtin-wifi-on',name:'Включить Wi-Fi',action:'wifi_enable',phrases:['включи wi fi','включи вай фай','подними wi fi','включить wi fi','включить вай фай','подключи wi fi']},
  {id:'builtin-wifi-off',name:'Выключить Wi-Fi',action:'wifi_disable',phrases:['выключи wi fi','выключи вай фай','отключи wi fi','отключи вай фай','выруби вай фай','отключи вайфай']},
  {id:'builtin-wifi-settings',name:'Открыть настройки Wi-Fi',action:'wifi',phrases:['открой настройки wi fi','открой настройки вай фай','перейди в настройки wi fi']},
  {id:'builtin-wifi-connect',name:'Подключиться к сохранённой Wi-Fi сети',action:'wifi_connect',phrases:['подключись к сети','подключись к wi fi','подключи к сети wi fi']},
  {id:'builtin-wifi-status',name:'Проверить состояние Wi-Fi',action:'wifi_status',phrases:['проверь wi fi','проверь вай фай','какая сеть подключена','назови подключенную сеть','статус wi fi']},
  {id:'builtin-wifi-list',name:'Показать доступные Wi-Fi сети',action:'wifi_list',phrases:['покажи доступные сети','список доступных сетей','найди сети wi fi']},
  {id:'builtin-wifi-names',name:'Имена команд Wi-Fi',action:'wifi_names',phrases:['имена команд wi fi','настрой имена wi fi','привяжи имя сети']},
  {id:'builtin-bridge',name:'Настройки и восстановление Voice Bridge',action:'bridge_settings',phrases:['открой voice bridge','открой настройки ревижн','открой меню voice bridge','зайди в voice bridge','перейди напрямую в voice bridge','открой страницу voice bridge','проверь службу ревижн','восстанови voice bridge','открой настройки голосового моста','включи службу ревижн']},
  {id:'builtin-widget',name:'Виджет состояния RE:Vision',action:'show_widget',phrases:['покажи виджет ревижн','открой виджет состояния','покажи статус ревижн']},
  {id:'builtin-win-status',name:'Проверить Windows Agent',action:'windows_status',phrases:['проверь windows agent','статус windows agent','проверь связь с компьютером']},
  {id:'builtin-win-lock',name:'Заблокировать Windows',action:'windows_lock',phrases:['заблокируй компьютер','заблокируй windows','заблокируй сеанс windows']},
  {id:'builtin-win-launch',name:'Выполнить команду Windows Agent',action:'windows_launch',phrases:['выполни команду на компьютере','выполни команду windows','пауза aimp','следующий трек aimp','предыдущий трек aimp','громкость aimp','открой aimp','запусти aimp']},
  {id:'builtin-win-ssh',name:'Выполнить сохранённую SSH-команду',action:'windows_ssh_launch',phrases:['выполни ssh команду','запусти ssh команду','выполни сохранённую ssh команду']},
  {id:'builtin-win-shutdown',name:'Совместимость: старое действие выключения Windows',action:'windows_shutdown',phrases:[]},
  {id:'builtin-win-restart',name:'Перезагрузить Windows',action:'windows_restart',phrases:['перезагрузи windows','перезагрузи компьютер','перезапусти windows']},
  {id:'builtin-win-cancel',name:'Отменить запланированное выключение Windows',action:'windows_cancel_shutdown',phrases:['отмени выключение','отмени запланированное выключение','отмени перезагрузку']},
  {id:'builtin-open-app',name:'Открыть приложение RE:Vision / Janus',action:'open_app',phrases:['открой janus','открой ревижн','открой приложение ревижн','открой приложение re vision']}
];

function readStoredValues(key) {
  const values = [];
  // Read both AIUI stores independently. The legacy page wrote to both,
  // and an empty value in one store must not hide populated data in the other.
  try {
    if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
      const raw = wx.getStorageSync(key);
      if (raw !== undefined && raw !== null && raw !== '') {
        const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
        if (parsed !== null && parsed !== undefined) values.push(parsed);
      }
    }
  } catch (e) { console.warn('[RE:Vision] wx storage read failed for '+key,e); }
  try {
    if (typeof localStorage !== 'undefined') {
      const raw = localStorage.getItem(key);
      if (raw !== null && raw !== '') {
        const parsed = JSON.parse(raw);
        if (parsed !== null && parsed !== undefined) values.push(parsed);
      }
    }
  } catch (e) { console.warn('[RE:Vision] localStorage read failed for '+key,e); }
  return values;
}

function decorateRows(rows) {
  return rows.map(row=>Object.assign({},row,{
    phrases:Array.isArray(row.phrases)?row.phrases:[],
    enabled:row.enabled!==false,
    phrasesLabel:(Array.isArray(row.phrases)?row.phrases:[]).join(', '),
    enabledLabel:row.enabled===false?'отключена':'включена',
    toggleLabel:row.enabled===false?'Включить':'Отключить'
  }));
}
function readRows() {
  const rows=[];
  // Merge both stores. Prefer the first (wx) copy when the same ID exists;
  // never let an empty localStorage snapshot mask the wx registry.
  readStoredValues(KEY).forEach(stored=>{
    if(!Array.isArray(stored)) return;
    stored.filter(row=>row&&typeof row==='object').forEach(row=>{
      const id=String(row.id||'');
      const existing=rows.find(item=>id && String(item.id||'')===id);
      if(!existing) rows.push(row);
    });
  });
  // Always backfill every built-in action. Existing user edits to a built-in row win.
  DEFAULTS.forEach(def=>{
    const existing=rows.find(row=>row.id===def.id);
    if(!existing) rows.push(Object.assign({enabled:true,deviceName:'',networkName:'',commandPhrase:''},def));
  });
  // Migrate legacy Wi-Fi aliases from BOTH stores, even when a universal registry exists.
  readStoredValues('revision_wifi_command_names').forEach(legacy=>{
    if(!Array.isArray(legacy)) return;
    legacy.forEach((old,index)=>{
      if(!old||!old.ssid||!old.commandName) return;
      const id='legacy-wifi-'+index+'-'+String(old.ssid);
      const already=rows.some(row=>row.id===id || (row.action==='wifi_connect'
        && String(row.networkName||'')===String(old.ssid)
        && String(row.name||'')===String(old.commandName)));
      if(!already) rows.push({
        id,name:String(old.commandName),action:'wifi_connect',
        phrases:Array.isArray(old.phrases)?old.phrases:[],
        deviceName:'',networkName:String(old.ssid),commandPhrase:'',
        enabled:true,custom:true
      });
    });
  });
  return decorateRows(rows);
}
function writeRows(rows) {
  const raw = JSON.stringify(rows);
  let saved = false;
  try { if (typeof wx !== 'undefined' && typeof wx.setStorageSync === 'function') { wx.setStorageSync(KEY,raw); saved = wx.getStorageSync(KEY) === raw; } } catch (e) {}
  try { if (typeof localStorage !== 'undefined') { localStorage.setItem(KEY,raw); saved = saved || localStorage.getItem(KEY) === raw; } } catch (e) {}
  if (!saved) throw new Error('AIUI не подтвердил сохранение каталога.');
}
function validToken(value) {
  const token=String(value==null?'':value).trim();
  return /^\d{4}$/.test(token)?token:'';
}
function readToken() {
  let token='';
  try { if(typeof localStorage!=='undefined') token=validToken(localStorage.getItem(TOKEN_KEY)); } catch(e) {}
  if(!token) { try { if(typeof wx!=='undefined' && typeof wx.getStorageSync==='function') token=validToken(wx.getStorageSync(TOKEN_KEY)); } catch(e) {} }
  return token;
}
function requestTrustedNetworks(token) {
  return new Promise((resolve,reject)=>{
    if(typeof wx==='undefined' || typeof wx.request!=='function') { reject(new Error('wx.request недоступен')); return; }
    wx.request({
      url:BRIDGE+'/wifi/trusted', method:'GET',
      header:{'content-type':'application/json','X-Revision-Token':token},
      dataType:'json', timeout:12000,
      success(result) {
        let body=result&&result.data;
        if(typeof body==='string') { try { body=JSON.parse(body); } catch(e) {} }
        const status=Number(result&&result.statusCode||0);
        if(status>=200 && status<300 && body && body.ok===true) resolve(body);
        else reject(new Error(body&&(body.message||body.error)||'HTTP '+status));
      },
      fail(error) { reject(new Error(error&&error.errMsg?error.errMsg:'Не удалось обратиться к RE:Vision')); }
    });
  });
}
function norm(value) { return String(value || '').toLowerCase().replace(/ё/g,'е').replace(/[^a-zа-я0-9]/g,''); }
function parsePhrases(value) {
  const seen = new Set(); const out = [];
  String(value || '').split(/[\r\n,;]+/).forEach(v => { const p=v.trim(); const n=norm(p); if(p && n && !seen.has(n)){seen.add(n);out.push(p);} });
  return out;
}
export default {
  data: { rows:[], trustedNetworks:[], networkStatusText:'Доверенные сети ещё не загружены.', hostFocusText:'Ожидаю активацию страницы редактора.', inputFocusText:'Коснись поля ввода. AIUI должен передать фокус самому полю.', editingId:'', name:'', action:'list', phrasesText:'', deviceName:'', networkName:'', commandPhrase:'', enabled:true, statusText:'Каталог команд загружается…' },
  onLoad() {
    console.log('[RE:Vision] command editor onLoad');
    const rows=readRows();
    this.loadTrustedNetworks();
    // Persist the merged catalogue so missing built-ins and legacy Wi-Fi aliases
    // are restored once and remain available on subsequent visits.
    try { writeRows(rows); }
    catch(e) { console.warn('[RE:Vision] cannot update command registry',e); }
    this.setData({rows,statusText:'Команд в каталоге: '+rows.length+'. Включая встроенные действия агента и сохранённые пользовательские команды.'});
  },
  onHostFocus() { this.setData({hostFocusText:'Страница редактора активна (Host Focus).'}); console.log('[RE:Vision] command editor host focus'); },
  onHostBlur() { this.setData({hostFocusText:'Страница редактора потеряла Host Focus.'}); console.log('[RE:Vision] command editor host blur'); },
  async loadTrustedNetworks() {
    const token=readToken();
    if(!token) { this.setData({networkStatusText:'Сначала сохрани PIN Voice Bridge в настройках агента.'}); return; }
    this.setData({networkStatusText:'Читаю RE:Vision → Доверенные сети…'});
    try {
      const result=await requestTrustedNetworks(token);
      const networks=(Array.isArray(result.networks)?result.networks:[])
        .map(item=>({ssid:String(item&&item.ssid||'').trim()})).filter(item=>item.ssid);
      this.setData({trustedNetworks:networks,networkStatusText:networks.length
        ?'Получено доверенных SSID: '+networks.length+'. Выбери сеть или введи имя вручную.'
        :'В RE:Vision нет сохранённых доверенных сетей.'});
    } catch(error) {
      this.setData({networkStatusText:'Не удалось получить SSID из RE:Vision: '+String(error.message||error)});
    }
  },
  selectNetwork(e) {
    const ssid=String(e&&e.currentTarget&&e.currentTarget.dataset?e.currentTarget.dataset.ssid||'':'').trim();
    if(ssid) this.setData({networkName:ssid,networkStatusText:'Выбран SSID из RE:Vision: '+ssid});
  },
  onInputFocus(){this.setData({inputFocusText:'Поле получило Element Focus. Проверяем, передаёт ли Rokid ввод клавиатуры.'}); console.log('[RE:Vision] editor input focus');},
  onInputBlur(){this.setData({inputFocusText:'Поле ввода потеряло Element Focus.'}); console.log('[RE:Vision] editor input blur');},
  onNameInput(e){this.setData({name:e.detail.value||''});},
  onActionInput(e){this.setData({action:String(e.detail.value||'').trim().toLowerCase()});},
  onPhrasesInput(e){this.setData({phrasesText:e.detail.value||''});},
  onDeviceInput(e){this.setData({deviceName:e.detail.value||''});},
  onNetworkInput(e){this.setData({networkName:e.detail.value||''});},
  onCommandInput(e){this.setData({commandPhrase:e.detail.value||''});},
  editRow(e) {
    const id=String(e.currentTarget.dataset.id||''); const row=this.data.rows.find(x=>x.id===id); if(!row)return;
    this.setData({editingId:id,name:row.name||'',action:row.action||'list',phrasesText:[row.name].concat(row.phrases||[]).filter(Boolean).join('\n'),deviceName:row.deviceName||'',networkName:row.networkName||'',commandPhrase:row.commandPhrase||'',enabled:row.enabled!==false,statusText:'Редактирование: '+row.name});
  },
  toggleRow(e) {
    const id=String(e.currentTarget.dataset.id||'');
    const rows=this.data.rows.map(row=>row.id===id?Object.assign({},row,{enabled:row.enabled===false}):row);
    try {writeRows(rows);this.setData({rows:rows.map(row=>Object.assign({},row,{phrasesLabel:(row.phrases||[]).join(', '),enabledLabel:row.enabled===false?'отключена':'включена',toggleLabel:row.enabled===false?'Включить':'Отключить'})),statusText:'Состояние команды изменено.'});} catch(err){this.setData({statusText:String(err.message||err)});}
  },
  deleteRow(e) {
    const id=String(e.currentTarget.dataset.id||''); const rows=this.data.rows.filter(row=>row.id!==id);
    try {writeRows(rows);this.setData({rows:rows.map(row=>Object.assign({},row,{phrasesLabel:(row.phrases||[]).join(', '),enabledLabel:row.enabled===false?'отключена':'включена',toggleLabel:row.enabled===false?'Включить':'Отключить'})),statusText:'Команда удалена из локального каталога.'});if(this.data.editingId===id)this.clearForm();}catch(err){this.setData({statusText:String(err.message||err)});}
  },
  clearForm(){this.setData({editingId:'',name:'',action:'list',phrasesText:'',deviceName:'',networkName:'',commandPhrase:'',enabled:true,statusText:'Форма очищена.'});},
  saveRow() {
    const name=String(this.data.name||'').trim(), action=String(this.data.action||'').trim().toLowerCase();
    if(!name){this.setData({statusText:'Укажи название команды.'});return;}
    if(!ACTIONS.includes(action) || action==='custom_command' || action==='command_editor'){this.setData({statusText:'Недопустимое действие. Укажи один из поддерживаемых action ID.'});return;}
    const phrases=parsePhrases(this.data.phrasesText).filter(p=>norm(p)!==norm(name));
    if(!phrases.length){this.setData({statusText:'Добавь хотя бы одну произносимую фразу.'});return;}
    const id=this.data.editingId||('custom-'+Date.now());
    const rows=this.data.rows.filter(row=>row.id!==id);
    const aliases=[name].concat(phrases).map(norm);
    const conflict=rows.find(row=>[row.name].concat(row.phrases||[]).some(p=>aliases.includes(norm(p))));
    if(conflict){this.setData({statusText:'Фраза уже используется командой «'+conflict.name+'». Устрани совпадение.'});return;}
    const row={id,name,action,phrases,deviceName:String(this.data.deviceName||'').trim(),networkName:String(this.data.networkName||'').trim(),commandPhrase:String(this.data.commandPhrase||'').trim(),enabled:this.data.enabled!==false,custom:!id.startsWith('builtin-')};
    rows.push(row);
    try {writeRows(rows);this.setData({rows:rows.map(row=>Object.assign({},row,{phrasesLabel:(row.phrases||[]).join(', '),enabledLabel:row.enabled===false?'отключена':'включена',toggleLabel:row.enabled===false?'Включить':'Отключить'})),editingId:'',name:'',action:'list',phrasesText:'',deviceName:'',networkName:'',commandPhrase:'',enabled:true,statusText:'Команда сохранена. Общий маршрутизатор применяет точные пользовательские фразы прежде базового действия.'});} catch(err){this.setData({statusText:String(err.message||err)});}
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">Универсальный редактор команд</text>
    <text class="detail">Редактируй фразы и параметры. Новые записи связываются с поддерживаемыми действиями RE:Vision; новый тип действия требует отдельной реализации в коде.</text>
    <text class="section">Каталог команд</text>
    <view class="record" ink:for="{{rows}}" ink:key="id">
      <text class="recordTitle">{{item.name}}</text>
      <text class="detail">{{item.action}} · {{item.enabledLabel}}</text>
      <text class="detail">Фразы: {{item.phrasesLabel}}</text>
      <view class="actions">
        <button data-id="{{item.id}}" bindtap="editRow">Изменить</button>
        <button data-id="{{item.id}}" bindtap="toggleRow">{{item.toggleLabel}}</button>
        <button data-id="{{item.id}}" bindtap="deleteRow">Удалить</button>
      </view>
    </view>

    <text class="hint">{{hostFocusText}}</text>
    <text class="section">Название команды</text>
    <input value="{{name}}" bindinput="onNameInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="Например: Музыка — пауза" />
    <text class="section">Action ID</text>
    <input value="{{action}}" bindinput="onActionInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="Например: windows_launch" />
    <text class="hint">Поддерживаемые действия: list, status, wake, shutdown, wifi_enable, wifi_disable, wifi, wifi_connect, wifi_status, wifi_list, wifi_names, bridge_settings, show_widget, windows_status, windows_lock, windows_launch, windows_ssh_launch, windows_shutdown, windows_restart, windows_cancel_shutdown, open_app</text>
    <text class="hint">{{inputFocusText}}</text>
    <text class="section">Голосовые фразы (каждая с новой строки)</text>
    <textarea value="{{phrasesText}}" bindinput="onPhrasesInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="Пауза музыки&#10;Останови AIMP" />
    <text class="section">Параметры (если нужны)</text>
    <input value="{{deviceName}}" bindinput="onDeviceInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="Точное имя устройства, например Студио локал" />
    <text class="hint">SSID из RE:Vision → Доверенные сети</text>
    <button bindtap="loadTrustedNetworks">Обновить список SSID</button>
    <text class="hint">{{networkStatusText}}</text>
    <button ink:for="{{trustedNetworks}}" ink:key="ssid" data-ssid="{{item.ssid}}" bindtap="selectNetwork">{{item.ssid}}</button>
    <input value="{{networkName}}" bindinput="onNetworkInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="SSID / имя Wi-Fi" />
    <input value="{{commandPhrase}}" bindinput="onCommandInput" bindfocus="onInputFocus" bindblur="onInputBlur" placeholder="Команда для Windows Agent" />
    <text class="hint">{{inputFocusText}}</text>
    <button bindtap="saveRow">Сохранить команду</button>
    <button bindtap="clearForm">Новая команда / очистить</button>
    <text class="status">{{statusText}}</text>
  </view>
</page>

<style>
.panel { display:flex; flex-direction:column; gap:10px; padding:16px; color:#40ff5e; }
.heading { font-size:22px; font-weight:700; }
.section { font-size:16px; font-weight:700; margin-top:8px; }
.detail,.hint { font-size:13px; line-height:1.35; opacity:.9; }
input,textarea { border:2px solid #40ff5e; border-radius:8px; padding:8px; color:#40ff5e; min-height:42px; }
textarea { min-height:90px; }
button { border:2px solid #40ff5e; color:#40ff5e; }
.record { display:flex; flex-direction:column; gap:6px; padding:10px; border:1px solid #40ff5e; border-radius:8px; }
.recordTitle { font-size:16px; font-weight:700; }
.actions { display:flex; flex-direction:row; gap:6px; flex-wrap:wrap; }
.status { font-size:14px; margin-top:10px; }
</style>
