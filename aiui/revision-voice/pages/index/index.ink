<script def>
{
  "navigationBarTitleText": "RE:Vision",
  "description": "Стартовая страница RE:Vision. Распознавание речи и выбор намерения выполняются штатным голосовым каналом Rokid AIUI. Не запускать SpeechRecognition из JavaScript."
}
</script>

<script setup>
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

    // Do not preventDefault on the third press. At the root page Rokid's
    // documented Backspace default requests closing the current agent.
    this.backPressCount = 0;
  },

  // Не перехватываем событие пробуждения. AIUI должен сам завершить
  // штатное распознавание и вызвать страницу device-action с intent-параметрами.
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
