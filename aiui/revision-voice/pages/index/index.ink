<script def>
{
  "navigationBarTitleText": "RE:Vision",
  "description": "Стартовая страница RE:Vision. Распознавание речи и выбор намерения выполняются штатным голосовым каналом Rokid AIUI. Не запускать SpeechRecognition из JavaScript."
}
</script>

<script setup>
const BRIDGE = 'http://127.0.0.1:38761';
const TOKEN_KEY = 'revision_bridge_token';

function readBridgeToken() {
  const valid = value => {
    const token = String(value == null ? '' : value).trim();
    return /^\\d{4}$/.test(token) ? token : '';
  };
  let token = '';
  try {
    if (typeof localStorage !== 'undefined') token = valid(localStorage.getItem(TOKEN_KEY));
  } catch (e) {}
  if (!token) {
    try {
      if (typeof wx !== 'undefined' && typeof wx.getStorageSync === 'function') {
        token = valid(wx.getStorageSync(TOKEN_KEY));
      }
    } catch (e) {}
  }
  return token;
}

function closeAiuiFromRoot(page) {
  if (!page || page._rootClosePending === true) return;
  page._rootClosePending = true;
  const token = readBridgeToken();
  if (!token) {
    page._rootClosePending = false;
    page.setData({
      statusText: 'Не удалось закрыть диалог RE:Vision.',
      detailText: 'Не найден ключ Voice Bridge. Проверь подключение Bridge.'
    });
    console.warn('[RE:Vision] root close: bridge token unavailable');
    return;
  }
  wx.request({
    url: BRIDGE + '/ui/close-dialog',
    method: 'POST',
    header: { 'content-type': 'application/json', 'X-Revision-Token': token },
    data: { reason: 'double_tap' },
    dataType: 'json',
    timeout: 30000,
    success(res) {
      const body = res && res.data;
      if (res && res.statusCode >= 200 && res.statusCode < 300
          && body && body.ok === true && body.closed === true) {
        console.log('[RE:Vision] root GlobalHook closed Rokid AIUI dialog', body);
        return;
      }
      page._rootClosePending = false;
      page.setData({
        statusText: 'Не удалось подтвердить выход.',
        detailText: 'Voice Bridge не подтвердил возврат на главный экран Rokid.'
      });
      console.warn('[RE:Vision] root close rejected', res);
    },
    fail(error) {
      page._rootClosePending = false;
      page.setData({
        statusText: 'Связь с Voice Bridge потеряна.',
        detailText: 'Диалог не закрыт. Проверь службу RE:Vision.'
      });
      console.warn('[RE:Vision] root close request failed', error);
    }
  });
}

export default {
  data: {
    title: 'RE:Vision',
    statusText: 'RE:Vision готов.',
    detailText: 'Произнеси действие, затем имя устройства из списка RE:Vision.'
  },

  onLoad() {
    console.log('[RE:Vision] стартовая страница загружена; используется штатное распознавание Rokid AIUI');
    this.setData({
      statusText: 'RE:Vision готов.',
      detailText: 'Например: «Пауза AIMP, студио локал».'
    });
  },

  onShow() {
    this.setData({
      statusText: 'RE:Vision готов.',
      detailText: 'Ожидаю команду через голосовой канал Rokid AIUI.'
    });
  },

  // Double GlobalHook also closes the conversation when the root voice page
  // is foreground; device-action uses the same guarded Android close endpoint.
  onKeyDown(event) {
    if (!event || event.code !== 'GlobalHook' || event.repeat === true) return;
    const now = Date.now();
    const doubleTapWindow = 450;
    if (!this._lastGlobalHookTap) {
      this._lastGlobalHookTap = now;
      return;
    }
    const elapsed = now - this._lastGlobalHookTap;
    if (elapsed <= doubleTapWindow) {
      this._lastGlobalHookTap = 0;
      try {
        if (typeof event.preventDefault === 'function') event.preventDefault();
      } catch (ignored) {}
      closeAiuiFromRoot(this);
      return;
    }
    this._lastGlobalHookTap = now;
  },

  // Three consecutive Back presses: intercept the first two; let Rokid's
  // native default close the root agent window on the third.
  backPressCount: 0,

  onKeyUp(event) {
    const code = String(event && event.code || '');
    if (code !== 'Backspace') {
      this.backPressCount = 0;
      return;
    }

    this.backPressCount = (this.backPressCount || 0) + 1;
    console.log('[RE:Vision] Back press', {
      count: this.backPressCount,
      exitOnThird: this.backPressCount >= 3
    });

    if (this.backPressCount < 3) {
      if (event && typeof event.preventDefault === 'function') {
        event.preventDefault();
      }
      this.setData({
        statusText: 'Выход: ' + this.backPressCount + '/3',
        detailText: 'Нажми «Назад» ещё ' + (3 - this.backPressCount) + ' раз(а), чтобы закрыть RE:Vision.'
      });
      return;
    }

    this.backPressCount = 0;
  },

  onVoiceWakeup(event) {
    console.log('[RE:Vision] штатное голосовое пробуждение AIUI', {
      keyword: String(event && event.keyword || '')
    });
  },

  onUnload() {
    console.log('[RE:Vision] стартовая страница выгружена');
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">{{title}}</text>
    <text class="status">{{statusText}}</text>
    <text class="detail">{{detailText}}</text>
  </view>
</page>

<style>
.panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 18px;
  border: 2px solid #40ff5e;
  border-radius: 12px;
  color: #40ff5e;
}
.heading {
  font-size: 22px;
  font-weight: 700;
}
.status {
  font-size: 18px;
  line-height: 1.35;
}
.detail {
  font-size: 14px;
  line-height: 1.35;
  opacity: 0.9;
}
</style>
