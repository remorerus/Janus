<script def>
{
  "navigationBarTitleText": "Ревижн",
  "description": "Стартовая страница Ревижн. Распознавание речи и выбор намерения выполняются штатным голосовым каналом Rokid AIUI. Не запускать SpeechRecognition из JavaScript."
}
</script>

<script setup>
export default {
  data: {
    title: 'Ревижн',
    statusText: 'Ревижн готов.',
    detailText: 'Произнеси действие, затем имя устройства из списка Ревижн.'
  },

  onLoad() {
    console.log('[RE:Vision] стартовая страница загружена; используется штатное распознавание Rokid AIUI');
    this.setData({
      statusText: 'Ревижн готов.',
      detailText: 'Например: «Пауза AIMP, студио локал».'
    });
  },

  onShow() {
    this.setData({
      statusText: 'Ревижн готов.',
      detailText: 'Ожидаю команду через голосовой канал Rokid AIUI.'
    });
  },

  // Three consecutive Back presses: intercept the first two; let Rokid's
  // native default close the root agent window on the third.
  backPressCount: 0,

  onKeyUp(event) {
    const code = String(event && event.code || '');
    if (event && event.code === 'GlobalHook') {
      console.log('[RE:Vision] temple touch received through GlobalHook');
      this.startAgentRecognition('GlobalHook');
      return;
    }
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
        detailText: 'Нажми «Назад» ещё ' + (3 - this.backPressCount) + ' раз(а), чтобы закрыть Ревижн.'
      });
      return;
    }

    // Do not preventDefault on the third press. At the root page Rokid's
    // documented Backspace default requests closing the current agent.
    this.backPressCount = 0;
  },

  // Не перехватываем событие пробуждения. AIUI должен сам завершить
  // штатное распознавание и вызвать страницу device-action с intent-параметрами.
  onVoiceWakeup(event) {
    const keyword = String(event && event.keyword || '');
    console.log('[RE:Vision] voice wakeup received', { keyword });
    this.setData({
      statusText: 'Запускаю распознавание команды…',
      detailText: keyword ? 'Событие Rokid: ' + keyword : 'Получено голосовое пробуждение Rokid.'
    });
    // Do not cancel the host event: preserve the native AI Assistant flow.
    // The guard merges voice wakeup and GlobalHook when firmware emits both.
    this.startAgentRecognition('onVoiceWakeup:' + keyword);
  },,

  startAgentRecognition(source) {
    const now = Date.now();
    const lastStart = Number(this._lastRecognitionStartAt || 0);
    if (now - lastStart < 1800) {
      console.log('[RE:Vision] duplicate recognition trigger ignored', { source });
      return;
    }

    if (typeof wx === 'undefined' || !wx.speech ||
        typeof wx.speech.startRecognition !== 'function') {
      const message = 'Голосовое распознавание Rokid недоступно в этой версии AIUI.';
      console.error('[RE:Vision] wx.speech.startRecognition unavailable');
      this.setData({ statusText: message, detailText: 'Проверь версию AIUI runtime и разрешение микрофона.' });
      return;
    }

    if (typeof wx.canIUse === 'function' && !wx.canIUse('speech.startRecognition')) {
      const message = 'AIUI не поддерживает запуск голосового распознавания.';
      console.error('[RE:Vision] speech.startRecognition is not registered');
      this.setData({ statusText: message, detailText: 'Распознавание не запущено; штатная обработка Rokid не блокировалась.' });
      return;
    }

    this._lastRecognitionStartAt = now;
    try {
      const sessionId = wx.speech.startRecognition();
      this._recognitionSessionId = sessionId || '';
      console.log('[RE:Vision] native speech recognition started', { source, sessionId: sessionId || null });
      this.setData({
        statusText: 'Слушаю команду…',
        detailText: 'Говори команду. После распознавания Ревижн передаст её на выполнение.'
      });
    } catch (error) {
      this._lastRecognitionStartAt = 0;
      console.error('[RE:Vision] native speech recognition failed to start', error);
      this.setData({
        statusText: 'Не удалось запустить голосовой ввод.',
        detailText: String(error && error.message || error)
      });
    }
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
