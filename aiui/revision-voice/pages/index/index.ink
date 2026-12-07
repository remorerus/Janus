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
    if (code === 'GlobalHook') {
      // The temple key may be accompanied by onVoiceWakeup(clickAiAssist).
      // Do not start a second recognition session here; onVoiceWakeup owns it.
      console.log('[RE:Vision] temple GlobalHook observed; waiting for voice-wakeup event');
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
      if (event && typeof event.preventDefault === 'function') event.preventDefault();
      this.setData({
        statusText: 'Выход: ' + this.backPressCount + '/3',
        detailText: 'Нажми «Назад» ещё ' + (3 - this.backPressCount) + ' раз(а), чтобы закрыть Ревижн.'
      });
      return;
    }
    // Preserve Rokid's documented root-page Backspace behavior on the third press.
    this.backPressCount = 0;
  },

  onVoiceWakeup(event) {
    const keyword = String(event && event.keyword || '');
    const speechAvailable = typeof wx !== 'undefined' && wx.speech &&
      typeof wx.speech.startRecognition === 'function' &&
      (typeof wx.canIUse !== 'function' || wx.canIUse('speech.startRecognition'));

    if (!speechAvailable) {
      // Do not cancel the host if this runtime cannot provide RE:Vision's own
      // recognition path. The native Rokid behavior remains the safe fallback.
      console.warn('[RE:Vision] speech.startRecognition unavailable; leaving host default intact', { keyword });
      this.setData({
        statusText: 'Собственный голосовой ввод недоступен.',
        detailText: 'Оставляю стандартную обработку Rokid включённой, чтобы не потерять голосовое управление.'
      });
      return;
    }

    // Take ownership synchronously. Without this, the host launches its own
    // assistant while RE:Vision starts a second microphone recognition session.
    if (event && typeof event.preventDefault === 'function') event.preventDefault();
    console.log('[RE:Vision] host voice-wakeup default intercepted', { keyword });
    this.startAgentRecognition('onVoiceWakeup:' + keyword);
  },

  startAgentRecognition(source) {
    if (this._voiceInteractionActive) {
      console.log('[RE:Vision] duplicate voice trigger ignored', { source });
      return;
    }

    if (typeof wx === 'undefined' || !wx.speech ||
        typeof wx.speech.startRecognition !== 'function') {
      this.setData({
        statusText: 'Голосовое распознавание Rokid недоступно.',
        detailText: 'Не удалось получить доступ к штатному AIUI API распознавания.'
      });
      return;
    }

    if (typeof wx.canIUse === 'function' && !wx.canIUse('speech.startRecognition')) {
      this.setData({
        statusText: 'Эта версия AIUI не поддерживает распознавание.',
        detailText: 'Стандартное действие Rokid не отменялось.'
      });
      return;
    }

    this._voiceInteractionActive = true;
    this.setData({
      statusText: 'Слушаю команду…',
      detailText: 'Скажи одну команду. Распознанный текст будет обработан Ревижн.'
    });

    if (this._recognitionTimeout) clearTimeout(this._recognitionTimeout);
    this._recognitionTimeout = setTimeout(() => {
      this._recognitionTimeout = null;
      if (!this._voiceInteractionActive) return;
      this._voiceInteractionActive = false;
      this.setData({
        statusText: 'Не дождался результата распознавания.',
        detailText: 'Повтори вызов Ревижн. Стандартный ассистент не запускался параллельно.'
      });
    }, 18000);

    try {
      // wx.speech.startRecognition returns undefined. The transcript is delivered
      // through success; never treat the return value as a session identifier.
      wx.speech.startRecognition({
        success: (result) => {
          const transcript = String(result && result.transcript || '').trim();
          if (result && result.isFinal === false) {
            this.setData({
              statusText: 'Распознаю речь…',
              detailText: transcript || 'AIUI продолжает распознавание.'
            });
            return;
          }
          if (this._recognitionTimeout) clearTimeout(this._recognitionTimeout);
          this._recognitionTimeout = null;
          console.log('[RE:Vision] native AIUI transcript received', {
            transcript,
            confidence: result && result.confidence,
            isFinal: result && result.isFinal
          });
          if (!transcript) {
            this._voiceInteractionActive = false;
            this.setData({
              statusText: 'Речь не распознана.',
              detailText: 'Не получил текст от AIUI. Повтори команду.'
            });
            return;
          }
          this.setData({
            statusText: 'Команда услышана.',
            detailText: transcript
          });
          return this.routeRecognizedCommand(transcript);
        },
        fail: (error) => {
          if (this._recognitionTimeout) clearTimeout(this._recognitionTimeout);
          this._recognitionTimeout = null;
          this._voiceInteractionActive = false;
          const detail = String(error && (error.errMsg || error.message) || 'неизвестная ошибка');
          console.error('[RE:Vision] AIUI speech recognition failed', detail);
          this.setData({
            statusText: 'Не удалось распознать команду.',
            detailText: detail
          });
        }
      });
    } catch (error) {
      if (this._recognitionTimeout) clearTimeout(this._recognitionTimeout);
      this._recognitionTimeout = null;
      this._voiceInteractionActive = false;
      console.error('[RE:Vision] wx.speech.startRecognition threw', error);
      this.setData({
        statusText: 'Не удалось запустить голосовой ввод.',
        detailText: String(error && error.message || error)
      });
    }
  },

  async routeRecognizedCommand(transcript) {
    const text = String(transcript || '').trim();
    if (!text) {
      this._voiceInteractionActive = false;
      return;
    }

    this.setData({
      statusText: 'Обрабатываю команду…',
      detailText: text
    });

    let session = null;
    try {
      if (typeof LanguageModel !== 'undefined' &&
          typeof LanguageModel.availability === 'function' &&
          typeof LanguageModel.create === 'function') {
        const availability = await LanguageModel.availability();
        if (availability === 'available') {
          session = await LanguageModel.create({
            initialPrompts: [{
              role: 'system',
              content: [
                'Ты — диспетчер голосовых команд RE:Vision на очках Rokid. На вход получаешь уже распознанный русский текст.',
                'Для любой понятной команды вызови ровно один инструмент revision_action. Не отвечай только текстом.',
                'Используй только действия из enum инструмента. Не выдумывай устройства, сети, команды или параметры.',
                'Обычное включение сохранённого устройства = wake; обычное выключение = shutdown; проверка = status; список = list.',
                'Обычное выключение компьютера всегда использует shutdown, а не windows_shutdown.',
                'Для Windows Agent: windows_launch требует точное deviceName, произнесённое пользователем в конце фразы, и commandPhrase без имени компьютера. Пример: «пауза AIMP, студио локал» => deviceName «Студио локал», commandPhrase «пауза AIMP». Не подставляй компьютер по умолчанию.',
                'windows_ssh_launch используй только при явной просьбе выполнить сохранённую команду через SSH; также обязательны deviceName и commandPhrase.',
                'Команды открытия/запуска AIMP относятся к Windows-компьютеру, а не к медиаплееру телефона.',
                'windows_lock, windows_restart и windows_cancel_shutdown требуют названный deviceName. windows_status может быть без имени.',
                'wifi_enable и wifi_disable — отдельные действия. Никогда не используй wifi_toggle. Проверка сети = wifi_status; список видимых сетей = wifi_list; настройки = wifi только по прямой просьбе.',
                'Для подключения к Wi-Fi используй wifi_connect и networkName. «Студио» означает SSID STUDIO; «Локал нетворк» означает Local_Network_5G. Не выбирай неизвестную сеть.',
                'Открой полное приложение по фразе «Открой Ревижн» через open_app. Настройки Voice Bridge = bridge_settings. Страница имён команд = command_names.',
                'Если имя устройства не расслышано, не угадывай его: верни действие без deviceName, проверка на стороне RE:Vision остановит выполнение.'
              ].join('\n')
            }],
            tools: [{
              type: 'function',
              function: {
                name: 'revision_action',
                description: 'Передать одну распознанную команду в существующую страницу выполнения RE:Vision.',
                parameters: {
                  type: 'object',
                  additionalProperties: false,
                  properties: {
                    action: {
                      type: 'string',
                      enum: ['list', 'status', 'wake', 'shutdown', 'wifi_enable', 'wifi_disable', 'wifi', 'wifi_connect', 'wifi_status', 'wifi_list', 'wifi_names', 'command_names', 'bridge_settings', 'windows_status', 'windows_lock', 'windows_launch', 'windows_ssh_launch', 'windows_shutdown', 'windows_restart', 'windows_cancel_shutdown', 'open_app']
                    },
                    deviceName: { type: 'string' },
                    commandPhrase: { type: 'string' },
                    networkName: { type: 'string' },
                    enabled: { type: 'boolean' }
                  },
                  required: ['action']
                }
              }
            }]
          });

          let toolArguments = null;
          session.addEventListener('toolcall', (event) => {
            if (event && event.functionName === 'revision_action' && !toolArguments) {
              toolArguments = event.arguments || null;
            }
          });
          await session.prompt(text);
          if (toolArguments) {
            this.dispatchVoiceAction(toolArguments, text);
            return;
          }
        }
      }
    } catch (error) {
      console.warn('[RE:Vision] LanguageModel route unavailable; using safe local intent fallback', error);
    } finally {
      if (session && typeof session.destroy === 'function') {
        try { session.destroy(); } catch (error) {}
      }
      this._voiceInteractionActive = false;
    }

    // Safe deterministic fallback for core commands if the model is not
    // configured on this AIUI runtime or does not return a tool call.
    this.routeVoiceCommandFallback(text);
  },

  dispatchVoiceAction(args, transcript) {
    const allowedActions = [
      'list', 'status', 'wake', 'shutdown', 'wifi_enable', 'wifi_disable',
      'wifi', 'wifi_connect', 'wifi_status', 'wifi_list', 'wifi_names',
      'command_names', 'bridge_settings', 'windows_status', 'windows_lock',
      'windows_launch', 'windows_ssh_launch', 'windows_shutdown',
      'windows_restart', 'windows_cancel_shutdown', 'open_app'
    ];
    const action = String(args && args.action || '').trim();
    if (!allowedActions.includes(action) || action === 'wifi_toggle') {
      this.setData({
        statusText: 'Команду нельзя безопасно выполнить.',
        detailText: 'AIUI вернул неподдерживаемое действие. Распознано: ' + transcript
      });
      return;
    }

    const params = { action };
    ['deviceName', 'commandPhrase', 'networkName'].forEach((key) => {
      const value = String(args && args[key] || '').trim();
      if (value) params[key] = value;
    });

    const needsDevice = [
      'status', 'wake', 'shutdown', 'windows_lock', 'windows_launch',
      'windows_ssh_launch', 'windows_restart', 'windows_cancel_shutdown',
      'windows_shutdown'
    ].includes(action);
    if (needsDevice && !params.deviceName) {
      this.setData({
        statusText: 'Не расслышал имя устройства.',
        detailText: 'Повтори команду, назвав точное имя устройства в конце. Распознано: ' + transcript
      });
      return;
    }
    if (['windows_launch', 'windows_ssh_launch'].includes(action) && !params.commandPhrase) {
      this.setData({
        statusText: 'Не расслышал саму команду Windows.',
        detailText: 'Повтори действие и имя компьютера. Распознано: ' + transcript
      });
      return;
    }
    if (action === 'wifi_connect' && !params.networkName) {
      this.setData({
        statusText: 'Не расслышал имя Wi-Fi сети.',
        detailText: 'Назови точное имя сети или её сохранённую голосовую привязку.'
      });
      return;
    }

    const query = Object.keys(params)
      .map((key) => encodeURIComponent(key) + '=' + encodeURIComponent(String(params[key])))
      .join('&');
    if (typeof wx === 'undefined' || typeof wx.navigateTo !== 'function') {
      this.setData({
        statusText: 'Не удалось передать команду на выполнение.',
        detailText: 'wx.navigateTo недоступен в AIUI runtime.'
      });
      return;
    }

    wx.navigateTo({
      url: '/pages/device-action/index?' + query,
      fail: (error) => {
        this.setData({
          statusText: 'Не удалось открыть выполнение команды.',
          detailText: String(error && (error.errMsg || error.message) || error)
        });
      }
    });
  },

  routeVoiceCommandFallback(transcript) {
    const original = String(transcript || '').trim();
    const normalized = original.toLowerCase().replace(/ё/g, 'е');
    const compact = normalized.replace(/[^a-zа-я0-9]+/g, ' ').trim();
    const clean = original.replace(/^\s*(?:ревижн|ревижен|ревижин)\s*[,:;—-]?\s*/i, '').trim();
    const cleanCompact = clean.toLowerCase().replace(/ё/g, 'е').replace(/[^a-zа-я0-9]+/g, ' ').trim();
    let params = null;

    if (/(?:открой|открыть|запусти|запустить).*(?:ревижн|revision|janus)/i.test(cleanCompact)) {
      params = { action: 'open_app' };
    } else if (/(?:voice\s*bridge|войс\s*бридж|настройк.*ревижн|проверь службу ревижн|восстанови voice bridge)/i.test(cleanCompact)) {
      params = { action: 'bridge_settings' };
    } else if (/(?:имена команд|настрой имена команд)/i.test(cleanCompact)) {
      params = { action: 'command_names' };
    } else if (/(?:список|покажи|какие|мои).*(?:устройств)/i.test(cleanCompact)) {
      params = { action: 'list' };
    }

    const hasWifi = /(wi\s*fi|вай\s*фай|вайфай|вайфая)/i.test(cleanCompact);
    if (!params && hasWifi && /(выключи|выключить|отключи|отключить|выруби)/i.test(cleanCompact)) {
      params = { action: 'wifi_disable' };
    } else if (!params && hasWifi && /(включи|включить|активируй|подними)/i.test(cleanCompact)) {
      params = { action: 'wifi_enable' };
    } else if (!params && hasWifi && /(какая сеть|какую сеть|проверь|статус|состояни|назови)/i.test(cleanCompact)) {
      params = { action: 'wifi_status' };
    } else if (!params && hasWifi && /(список|покажи|доступн|видим)/i.test(cleanCompact)) {
      params = { action: 'wifi_list' };
    } else if (!params && hasWifi && /(открой|открыть|настройк)/i.test(cleanCompact)) {
      params = { action: 'wifi' };
    }

    if (!params && /(подключись|переключись|соединись|подключи)/i.test(cleanCompact)) {
      if (/(локал\s*нетворк|local\s*network)/i.test(cleanCompact)) {
        params = { action: 'wifi_connect', networkName: 'Local_Network_5G' };
      } else if (/(студио|studio)/i.test(cleanCompact)) {
        params = { action: 'wifi_connect', networkName: 'STUDIO' };
      }
    }

    const deviceSuffix = clean.match(/(?:[, ]+)(студио\s+локал|studio\s+local|odyssey\s+ark|одиссей\s+арк)\s*$/i);
    if (!params && deviceSuffix) {
      const spokenName = deviceSuffix[1];
      const deviceName = /odyssey|одиссей/i.test(spokenName) ? 'Odyssey Ark' : 'Студио локал';
      const commandPhrase = clean.slice(0, deviceSuffix.index).replace(/[,\s]+$/g, '').trim();
      const command = commandPhrase.toLowerCase().replace(/ё/g, 'е');

      if (deviceName === 'Студио локал' && /(?:через\s+ssh|по\s+ssh|ssh\s+агент)/i.test(command)) {
        params = {
          action: 'windows_ssh_launch',
          deviceName,
          commandPhrase: commandPhrase.replace(/(?:через\s+ssh|по\s+ssh|ssh\s+агент)/ig, '').trim()
        };
      } else if (deviceName === 'Студио локал' && /(?:пауза|следующий трек|предыдущий трек|громкость|открой|открыть|запусти|запустить|переключись|переключи|перейди|активируй|закрой|закрыть)/i.test(command)) {
        params = { action: 'windows_launch', deviceName, commandPhrase };
      } else if (/(?:выключи|выключить|отключи|заверши работу)/i.test(command)) {
        params = { action: 'shutdown', deviceName };
      } else if (/(?:включи|включить|разбуди|запусти компьютер)/i.test(command)) {
        params = { action: 'wake', deviceName };
      } else if (/(?:проверь|проверить|статус|состояние)/i.test(command)) {
        params = { action: 'status', deviceName };
      } else if (/(?:заблокируй|заблокировать)/i.test(command)) {
        params = { action: 'windows_lock', deviceName };
      } else if (/(?:перезагрузи|перезагрузить)/i.test(command)) {
        params = { action: 'windows_restart', deviceName };
      }
    }

    if (!params && /(проверь|статус).*(windows\s*agent|виндовс\s*агент)/i.test(cleanCompact)) {
      params = { action: 'windows_status' };
    }

    if (!params) {
      this.setData({
        statusText: 'Речь распознана, но команда не определена.',
        detailText: 'Распознано: «' + original + '». Назови действие и точное имя устройства.'
      });
      return;
    }

    this.dispatchVoiceAction(params, original);
  },

  onUnload() {
    if (this._recognitionTimeout) clearTimeout(this._recognitionTimeout);
    this._recognitionTimeout = null;
    this._voiceInteractionActive = false;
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
