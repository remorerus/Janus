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

test('native Rokid input permissions and start call stay in project 95', () => {
  const app = JSON.parse(readFileSync(new URL('../app.json', import.meta.url), 'utf8'));
  const indexPage = readFileSync(new URL('../pages/index/index.ink', import.meta.url), 'utf8');
  assert.ok(app.permissions.includes('RECORD_AUDIO'));
  assert.ok(indexPage.includes('wx.speech.startRecognition()'));
  assert.ok(indexPage.includes("event.code === 'GlobalHook'"));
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
