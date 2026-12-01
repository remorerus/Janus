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
  {id:'builtin-list',name:'Список устройств',action:'list',phrases:['покажи устройства','список устройств','какие устройства сохранены']},
  {id:'builtin-status',name:'Проверка устройства',action:'status',phrases:['проверь устройство']},
  {id:'builtin-wake',name:'Включить устройство',action:'wake',phrases:['включи устройство']},
  {id:'builtin-shutdown',name:'Выключить устройство',action:'shutdown',phrases:['выключи компьютер','выключи устройство']},
  {id:'builtin-wifi-on',name:'Включить Wi-Fi',action:'wifi_enable',phrases:['включи вай фай','включи wi fi','подними wi fi']},
  {id:'builtin-wifi-off',name:'Выключить Wi-Fi',action:'wifi_disable',phrases:['выключи вай фай','отключи wi fi','выруби вайфай']},
  {id:'builtin-wifi-settings',name:'Настройки Wi-Fi',action:'wifi',phrases:['открой настройки wi fi']},
  {id:'builtin-wifi-connect',name:'Подключиться к Wi-Fi',action:'wifi_connect',phrases:['подключись к сети']},
  {id:'builtin-wifi-status',name:'Статус Wi-Fi',action:'wifi_status',phrases:['проверь wi fi','какая сеть подключена']},
  {id:'builtin-wifi-list',name:'Список Wi-Fi сетей',action:'wifi_list',phrases:['покажи доступные сети']},
  {id:'builtin-wifi-names',name:'Имена команд Wi-Fi',action:'wifi_names',phrases:['имена команд wi fi']},
  {id:'builtin-bridge',name:'Настройки Voice Bridge',action:'bridge_settings',phrases:['открой voice bridge','настройки ревижн']},
  {id:'builtin-widget',name:'Виджет состояния',action:'show_widget',phrases:['покажи виджет ревижн']},
  {id:'builtin-win-status',name:'Статус Windows Agent',action:'windows_status',phrases:['проверь windows agent']},
  {id:'builtin-win-lock',name:'Заблокировать Windows',action:'windows_lock',phrases:['заблокируй компьютер']},
  {id:'builtin-win-launch',name:'Команда Windows Agent',action:'windows_launch',phrases:['выполни команду на компьютере']},
  {id:'builtin-win-ssh',name:'Команда Win SSH',action:'windows_ssh_launch',phrases:['выполни ssh команду']},
  {id:'builtin-win-shutdown',name:'Устаревшее выключение Windows',action:'windows_shutdown',phrases:[]},
  {id:'builtin-win-restart',name:'Перезагрузить Windows',action:'windows_restart',phrases:['перезагрузи windows']},
  {id:'builtin-win-cancel',name:'Отменить выключение Windows',action:'windows_cancel_shutdown',phrases:['отмени выключение']},
  {id:'builtin-open-app',name:'Открыть RE:Vision / Janus',action:'open_app',phrases:['открой janus','открой ревижн']}
];

function readRows() {
  let raw = '';
  try { if (typeof localStorage !== 'undefined') raw = localStorage.getItem(KEY) || ''; } catch (e) {}
  if (!raw) { try { if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') raw = wx.getStorageSync(KEY) || ''; } catch (e) {} }
  try {
    const parsed = typeof raw === 'string' ? JSON.parse(raw || 'null') : raw;
    if (Array.isArray(parsed)) return parsed.map(row => Object.assign({},row,{
      phrasesLabel:(row.phrases||[]).join(', '),
      enabledLabel:row.enabled===false?'отключена':'включена',
      toggleLabel:row.enabled===false?'Включить':'Отключить'
    }));
  } catch (e) {}
  const rows=DEFAULTS.map(row => Object.assign({enabled:true,deviceName:'',networkName:'',commandPhrase:''},row));
  let legacy='';
  try { if (typeof localStorage !== 'undefined') legacy=localStorage.getItem('revision_wifi_command_names')||''; } catch(e) {}
  if (!legacy) { try { if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') legacy=wx.getStorageSync('revision_wifi_command_names')||''; } catch(e) {} }
  try {
    const oldRows=typeof legacy==='string'?JSON.parse(legacy||'[]'):legacy;
    if(Array.isArray(oldRows)) oldRows.forEach((old,index)=>{
      if(!old||!old.ssid||!old.commandName)return;
      rows.push({id:'legacy-wifi-'+index+'-'+String(old.ssid),name:String(old.commandName),action:'wifi_connect',
        phrases:Array.isArray(old.phrases)?old.phrases:[],deviceName:'',networkName:String(old.ssid),commandPhrase:'',
        enabled:true,custom:true});
    });
  } catch(e) {}
  return rows.map(row=>Object.assign({},row,{phrasesLabel:(row.phrases||[]).join(', '),enabledLabel:'включена',toggleLabel:'Отключить'}));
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
  return /^\\d{4}$/.test(token)?token:'';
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
  data: { rows:[], trustedNetworks:[], networkStatusText:'Доверенные сети ещё не загружены.', inputFocusText:'Нажми на поле ввода, чтобы открыть клавиатуру Rokid.', editingId:'', name:'', action:'list', phrasesText:'', deviceName:'', networkName:'', commandPhrase:'', enabled:true, statusText:'Каталог команд загружается…' },
  onLoad() {
    const rows=readRows();
    this.loadTrustedNetworks();
    let hasRegistry=false;
    try { if (typeof localStorage !== 'undefined') hasRegistry=!!localStorage.getItem(KEY); } catch(e) {}
    if (!hasRegistry) { try { if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') hasRegistry=!!wx.getStorageSync(KEY); } catch(e) {} }
    if (!hasRegistry) { try { writeRows(rows); } catch(e) { console.warn('[RE:Vision] cannot initialize command registry',e); } }
    this.setData({rows:rows.map(row=>Object.assign({},row,{phrasesLabel:(row.phrases||[]).join(', '),enabledLabel:row.enabled===false?'отключена':'включена',toggleLabel:row.enabled===false?'Включить':'Отключить'})),statusText:'Команд в каталоге: '+rows.length+'.'});
  },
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
  onInputFocus(){this.setData({inputFocusText:'Поле получило фокус AIUI. Системная клавиатура должна открыться со стороны Rokid.'});},
  onInputBlur(){this.setData({inputFocusText:'Поле ввода потеряло фокус.'});},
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
