import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';

const actionSource = readFileSync(new URL('../pages/device-action/index.ink', import.meta.url), 'utf8');
const scriptStart = actionSource.indexOf('<script setup>');
const scriptEnd = actionSource.indexOf('</script>', scriptStart);
assert.ok(scriptStart >= 0 && scriptEnd > scriptStart, 'device-action page must contain a setup script');

function createRuntime(initialMappings = []) {
  const calls = [];
  const storage = new Map([['revision_bridge_token', '0427'], ['revision_wifi_command_names', JSON.stringify(initialMappings)]]);
  const wx = {
    request(options) {
      calls.push(options);
      const path = new URL(options.url).pathname;
      let data = { ok: true, accepted: true };
      if (path === '/health') data = { ok: true, wifiRoute: true };
      else if (path === '/devices') {
        data = { ok: true, devices: [{ id: 42, name: 'Студио локал', canWake: true, canShutdown: true }] };
      } else if (path === '/status') data = { ok: true, online: false };
      else if (path === '/windows/status') data = { ok: true, configured: true, agent: { paired: true } };
      queueMicrotask(() => options.success({ statusCode: 200, data }));
      return { abort() {} };
    },
    getStorageSync(key) { return storage.get(key) || ''; },
    setStorageSync(key, value) { storage.set(key, value); },
    speech: { playTTS() {} }
  };
  const context = {
    wx,
    localStorage: {
      getItem(key) { return storage.get(key) || null; },
      setItem(key, value) { storage.set(key, value); }
    },
    console: { log() {}, warn() {}, error() {} },
    setTimeout: (callback) => { queueMicrotask(callback); return 1; },
    clearTimeout() {},
    Promise,
    URL,
    decodeURIComponent
  };
  const setup = actionSource.slice(scriptStart + '<script setup>'.length, scriptEnd);
  const executable = setup
    .replace('export default {', 'globalThis.pageDefinition = {')
    + '\n globalThis.testHooks = { decodeQueryValue, parseCommandAlternatives, resolveWifiCommandNetwork };';
  vm.runInNewContext(executable, context, { timeout: 1500 });
  return { calls, page: context.pageDefinition, hooks: context.testHooks };
}

function createPage() {
  return {
    data: {},
    keepActionPageOpen: true,
    setData(values) { Object.assign(this.data, values); }
  };
}

function pathOf(call) {
  return new URL(call.url).pathname;
}

test('voice wakeup takes over the host only when the native AIUI ASR API is available', () => {
  const app = JSON.parse(readFileSync(new URL('../app.json', import.meta.url), 'utf8'));
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  assert.ok(app.permissions.includes('RECORD_AUDIO'));
  assert.match(indexPage, /event\.preventDefault\(\)/);
  assert.match(indexPage, /wx\.speech\.startRecognition\(\s*\{/);
  assert.match(indexPage, /success:\s*\(result\)\s*=>/);
  assert.match(indexPage, /result\.transcript/);
  assert.match(indexPage, /LanguageModel\.create/);
  assert.doesNotMatch(indexPage, /const sessionId\s*=\s*wx\.speech\.startRecognition/);
  assert.doesNotMatch(indexPage, /this\.startAgentRecognition\('GlobalHook'\)/);
});

test('query decoding and recognition alternatives are bounded and safe', () => {
  const { hooks } = createRuntime();
  assert.equal(hooks.decodeQueryValue('%D0%A1%D1%82%D1%83%D0%B4%D0%B8%D0%BE'), 'Студио');
  assert.equal(hooks.decodeQueryValue('%E0%A4%A'), '%E0%A4%A');
  assert.deepEqual(
    Array.from(hooks.parseCommandAlternatives('["пауза AIMP","следующий трек"]')),
    ['пауза AIMP', 'следующий трек']
  );
  assert.deepEqual(Array.from(hooks.parseCommandAlternatives('not-json')), []);
});

test('Windows Agent launch targets the named computer and sends the exact command phrase', async () => {
  const runtime = createRuntime();
  const page = createPage();
  await runtime.page.onLoad.call(page, {
    action: 'windows_launch',
    deviceName: encodeURIComponent('Студио локал'),
    commandPhrase: encodeURIComponent('пауза AIMP'),
    commandAlternatives: '["пауза AIMP","поставь AIMP на паузу"]'
  });
  const call = runtime.calls.find(item => pathOf(item) === '/windows/execute');
  assert.ok(call, 'Windows Agent execute endpoint must be called');
  assert.equal(call.data.deviceName, 'Студио локал');
  assert.equal(call.data.phrase, 'пауза AIMP');
  assert.deepEqual(Array.from(call.data.alternatives), ['пауза AIMP', 'поставь AIMP на паузу']);
  assert.equal(call.timeout, 24000);
});

test('Win SSH Agent targets the named computer and gets the full SSH timeout budget', async () => {
  const runtime = createRuntime();
  const page = createPage();
  await runtime.page.onLoad.call(page, {
    action: 'windows_ssh_launch',
    deviceName: 'Студио локал',
    commandPhrase: 'следующий трек AIMP'
  });
  const call = runtime.calls.find(item => pathOf(item) === '/windows/ssh/execute');
  assert.ok(call, 'Win SSH Agent endpoint must be called');
  assert.equal(call.data.deviceName, 'Студио локал');
  assert.equal(call.data.phrase, 'следующий трек AIMP');
  assert.equal(call.timeout, 22000);
});

test('lock and other Windows Agent commands include the selected computer', async () => {
  const runtime = createRuntime();
  const page = createPage();
  await runtime.page.onLoad.call(page, {
    action: 'windows_lock',
    deviceName: 'Студио локал'
  });
  const call = runtime.calls.find(item => pathOf(item) === '/windows/command/lock');
  assert.ok(call, 'Windows Agent lock endpoint must be called');
  assert.equal(call.data.deviceName, 'Студио локал');
});

test('legacy windows_shutdown is routed through the saved RE:Vision SSH device profile', async () => {
  const runtime = createRuntime();
  const page = createPage();
  await runtime.page.onLoad.call(page, {
    action: 'windows_shutdown',
    deviceName: 'Студио локал'
  });
  const command = runtime.calls.find(item => pathOf(item) === '/command');
  assert.ok(command, 'saved-device SSH command endpoint must be called');
  assert.equal(command.data.action, 'shutdown');
  assert.equal(command.data.deviceId, 42);
  assert.equal(runtime.calls.some(item => pathOf(item) === '/windows/command/shutdown'), false);
});

test('a Windows command without an explicit device name is rejected without using a default PC', async () => {
  const runtime = createRuntime();
  const page = createPage();
  await runtime.page.onLoad.call(page, {
    action: 'windows_ssh_launch',
    commandPhrase: 'пауза AIMP'
  });
  assert.equal(runtime.calls.length, 0);
  assert.ok(page.data.statusText.includes('имя компьютера'));
});

test('a Windows launch or SSH request without a saved command phrase is not sent', async () => {
  for (const action of ['windows_launch', 'windows_ssh_launch']) {
    const runtime = createRuntime();
    const page = createPage();
    await runtime.page.onLoad.call(page, { action, deviceName: 'Студио локал' });
    assert.equal(runtime.calls.length, 0);
    assert.ok(page.data.statusText.includes('Не расслышал'));
  }
});

test('built-in Wi-Fi voice aliases resolve to their exact SSIDs', () => {
  const { hooks } = createRuntime();
  const studio = JSON.parse(JSON.stringify(hooks.resolveWifiCommandNetwork('Студио')));
  const local = JSON.parse(JSON.stringify(hooks.resolveWifiCommandNetwork('Локал нетворк')));
  assert.deepEqual(studio, { ssid: 'STUDIO', error: '' });
  assert.deepEqual(local, { ssid: 'Local_Network_5G', error: '' });
});

test('legacy custom Wi-Fi mappings stored with the old name field remain recognized', () => {
  const { hooks } = createRuntime([
    { ssid: 'Guest_WiFi', name: 'Гостевая сеть', phrases: ['гости', 'guest network'] }
  ]);
  const resolved = JSON.parse(JSON.stringify(hooks.resolveWifiCommandNetwork('Гости')));
  assert.deepEqual(resolved, { ssid: 'Guest_WiFi', error: '' });
});


test('onVoiceWakeup cancels host assistant, reads the wx.speech transcript and routes the command', async () => {
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  const scriptStart = indexPage.indexOf('<script setup>');
  const scriptEnd = indexPage.indexOf('</script>', scriptStart);
  const setup = indexPage.slice(scriptStart + '<script setup>'.length, scriptEnd);
  let recognitionOptions = null;
  let navigation = null;
  const wx = {
    canIUse(name) { return name === 'speech.startRecognition'; },
    speech: {
      startRecognition(options) { recognitionOptions = options; }
    },
    navigateTo(options) { navigation = options; }
  };
  const context = {
    wx,
    console: { log() {}, warn() {}, error() {} },
    setTimeout() { return 1; },
    clearTimeout() {},
    Date,
    encodeURIComponent
  };
  const executable = setup.replace('export default {', 'globalThis.pageDefinition = {');
  vm.runInNewContext(executable, context, { timeout: 1500 });
  const page = Object.assign({}, context.pageDefinition, {
    data: {},
    setData(values) { Object.assign(this.data, values); }
  });
  let prevented = 0;
  page.onVoiceWakeup({ keyword: 'Hi Rokid', preventDefault() { prevented += 1; } });
  assert.equal(prevented, 1, 'host default must be cancelled before RE:Vision starts ASR');
  assert.ok(recognitionOptions && typeof recognitionOptions.success === 'function');
  assert.equal(page._voiceInteractionActive, true);
  page.onKeyUp({ code: 'GlobalHook' });
  assert.equal(page._voiceInteractionActive, true, 'GlobalHook must not start or replace the active ASR session');
  await recognitionOptions.success({ transcript: 'Пауза', confidence: 0.42, isFinal: false });
  assert.equal(navigation, null, 'interim text must not execute a partial command');
  assert.equal(page._voiceInteractionActive, true, 'interim recognition must keep the session active');
  await recognitionOptions.success({ transcript: 'Пауза AIMP, студио локал', confidence: 0.94, isFinal: true });
  assert.ok(navigation, 'recognized command must navigate to the existing action page');
  const parsed = new URL(navigation.url, 'https://revision.local');
  assert.equal(parsed.searchParams.get('action'), 'windows_launch');
  assert.equal(parsed.searchParams.get('deviceName'), 'Студио локал');
  assert.equal(parsed.searchParams.get('commandPhrase'), 'Пауза AIMP');
  assert.equal(page._voiceInteractionActive, false, 'voice ownership must reset after routing');
});

test('when native AIUI ASR is unavailable, the host default is not cancelled', () => {
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  const scriptStart = indexPage.indexOf('<script setup>');
  const scriptEnd = indexPage.indexOf('</script>', scriptStart);
  const setup = indexPage.slice(scriptStart + '<script setup>'.length, scriptEnd);
  let prevented = 0;
  const wx = {
    canIUse() { return false; },
    speech: { startRecognition() { throw new Error('must not start'); } }
  };
  const context = {
    wx,
    console: { log() {}, warn() {}, error() {} },
    setTimeout() { return 1; },
    clearTimeout() {},
    Date
  };
  const executable = setup.replace('export default {', 'globalThis.pageDefinition = {');
  vm.runInNewContext(executable, context, { timeout: 1500 });
  const page = Object.assign({}, context.pageDefinition, {
    data: {},
    setData(values) { Object.assign(this.data, values); }
  });
  page.onVoiceWakeup({ keyword: 'Hi Rokid', preventDefault() { prevented += 1; } });
  assert.equal(prevented, 0);
  assert.ok(page.data.statusText.includes('недоступен'));
});


test('LanguageModel tool calls use the existing RE:Vision action contract', async () => {
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  const scriptStart = indexPage.indexOf('<script setup>');
  const scriptEnd = indexPage.indexOf('</script>', scriptStart);
  const setup = indexPage.slice(scriptStart + '<script setup>'.length, scriptEnd);
  let toolListener = null;
  let createdOptions = null;
  let navigation = null;
  let destroyed = false;
  const session = {
    addEventListener(name, listener) {
      assert.equal(name, 'toolcall');
      toolListener = listener;
    },
    async prompt(transcript) {
      assert.equal(transcript, 'Включи Wi-Fi');
      toolListener({
        functionName: 'revision_action',
        arguments: { action: 'wifi_enable' }
      });
      return '';
    },
    destroy() { destroyed = true; }
  };
  const LanguageModel = {
    async availability() { return 'available'; },
    async create(options) { createdOptions = options; return session; }
  };
  const context = {
    wx: { navigateTo(options) { navigation = options; } },
    LanguageModel,
    console: { log() {}, warn() {}, error() {} },
    setTimeout() { return 1; },
    clearTimeout() {},
    encodeURIComponent
  };
  const executable = setup.replace('export default {', 'globalThis.pageDefinition = {');
  vm.runInNewContext(executable, context, { timeout: 1500 });
  const page = Object.assign({}, context.pageDefinition, {
    data: {},
    setData(values) { Object.assign(this.data, values); }
  });
  await page.routeRecognizedCommand('Включи Wi-Fi');
  assert.ok(createdOptions && Array.isArray(createdOptions.tools));
  assert.equal(createdOptions.tools[0].function.name, 'revision_action');
  assert.ok(navigation, 'model tool call must open the existing action page');
  assert.equal(new URL(navigation.url, 'https://revision.local').searchParams.get('action'), 'wifi_enable');
  assert.equal(destroyed, true, 'model session must be released after command routing');
  assert.equal(page._voiceInteractionActive, false);
});

test('LanguageModel cannot dispatch a Windows command without an explicit target device', async () => {
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  const scriptStart = indexPage.indexOf('<script setup>');
  const scriptEnd = indexPage.indexOf('</script>', scriptStart);
  const setup = indexPage.slice(scriptStart + '<script setup>'.length, scriptEnd);
  let navigation = null;
  const session = {
    addEventListener(name, listener) {
      this.listener = listener;
    },
    async prompt() {
      this.listener({
        functionName: 'revision_action',
        arguments: { action: 'windows_launch', commandPhrase: 'пауза AIMP' }
      });
      return '';
    },
    destroy() {}
  };
  const context = {
    wx: { navigateTo(options) { navigation = options; } },
    LanguageModel: {
      async availability() { return 'available'; },
      async create() { return session; }
    },
    console: { log() {}, warn() {}, error() {} },
    setTimeout() { return 1; },
    clearTimeout() {},
    encodeURIComponent
  };
  const executable = setup.replace('export default {', 'globalThis.pageDefinition = {');
  vm.runInNewContext(executable, context, { timeout: 1500 });
  const page = Object.assign({}, context.pageDefinition, {
    data: {},
    setData(values) { Object.assign(this.data, values); }
  });
  await page.routeRecognizedCommand('Пауза AIMP');
  assert.equal(navigation, null, 'a missing device name must never select a default computer');
  assert.ok(page.data.statusText.includes('имя устройства'));
});
