import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';

const source = readFileSync(new URL('../pages/device-action/index.ink', import.meta.url), 'utf8');
const match = source.match(/<script setup>([\s\S]*?)<\/script>/);
assert.ok(match, 'device-action page must contain a setup script');

function createRuntime(overrides = {}) {
  const calls = [];
  const speech = [];
  const storage = new Map([['revision_bridge_token', '0427']]);
  const wx = {
    request(options) {
      calls.push(options);
      if (overrides.request) return overrides.request(options);
      const path = new URL(options.url).pathname;
      let data;
      if (path === '/health') data = { ok: true, wifiRoute: true };
      else if (path === '/devices') data = { ok: true, devices: [{ id: 1, name: 'STUDIO', canWake: true, canShutdown: true }] };
      else data = { ok: true };
      queueMicrotask(() => options.success({ statusCode: 200, data }));
      return { abort() {} };
    },
    getStorageSync(key) { return storage.get(key) || ''; },
    setStorageSync(key, value) { storage.set(key, value); },
    speech: { playTTS(value) { speech.push(String(value)); } },
    navigateBack(options) { if (options && options.success) options.success(); }
  };
  const context = {
    wx,
    localStorage: {
      getItem(key) { return storage.get(key) || null; },
      setItem(key, value) { storage.set(key, value); }
    },
    console: { log() {}, warn() {}, error() {} },
    setTimeout,
    clearTimeout,
    Promise,
    URL,
    SpeechSynthesisUtterance: function SpeechSynthesisUtterance(text) { this.text = text; },
    SpeechAudioPlayer: function SpeechAudioPlayer() {},
    speechSynthesis: { synthesize() { return Promise.resolve({ abort() {} }); } }
  };
  const executable = match[1]
    .replace('export default {', 'globalThis.pageDefinition = {')
    + '\n globalThis.testHooks = { decodeQueryValue, parseCommandAlternatives, resolveDevice, normalize, request, speakAndReturn };';
  vm.runInNewContext(executable, context, { timeout: 1500 });
  return { context, calls, speech, page: context.pageDefinition, hooks: context.testHooks };
}

test('query decoding is bounded and malformed escapes do not throw', () => {
  const { hooks } = createRuntime();
  assert.equal(hooks.decodeQueryValue('%D0%A1%D1%82%D1%83%D0%B4%D0%B8%D0%BE'), 'Студио');
  assert.equal(hooks.decodeQueryValue('%E0%A4%A'), '%E0%A4%A');
  assert.deepEqual(Array.from(hooks.parseCommandAlternatives('["пауза AIMP","следующий трек"]')), ['пауза AIMP', 'следующий трек']);
  assert.deepEqual(Array.from(hooks.parseCommandAlternatives('not-json')), []);
});

test('agent instructions do not route ordinary shutdown to the legacy Windows action', () => {
  const instructions = readFileSync(new URL('../AGENTS.md', import.meta.url), 'utf8');
  assert.match(instructions, /Обычное выключение компьютера всегда направляй как `shutdown`/);
  assert.match(instructions, /`windows_shutdown` — только устаревший совместимый Intent/);
  assert.doesNotMatch(instructions, /`windows_shutdown` — выключить STUDIO PC/);
});

test('exact saved device name wins over partial aliases', () => {
  const { hooks } = createRuntime();
  const devices = [{ id: 1, name: 'STUDIO PC' }, { id: 2, name: 'Studio Local' }];
  assert.equal(hooks.resolveDevice(devices, '').error, 'device_name_required');
  assert.equal(hooks.resolveDevice(devices, 'studio').error, 'device_ambiguous');
  assert.equal(hooks.resolveDevice(devices, 'STUDIO PC').device.id, 1);
  assert.equal(hooks.resolveDevice(devices, 'Studio Local').device.id, 2);
});

test('HTTP wrapper times out even if AIUI never invokes success or fail, and aborts the request', async () => {
  let aborted = false;
  const { hooks } = createRuntime({
    request() { return { abort() { aborted = true; } }; }
  });
  await assert.rejects(hooks.request('/health', 'GET', '', null, 10), /время ожидания/i);
  assert.equal(aborted, true);
});

test('SSH command request timeout covers the Android SSH runner budget', () => {
  const sshIndex = source.indexOf("windowsAction === 'ssh_launch'");
  assert.notEqual(sshIndex, -1, 'SSH voice action must be present');
  assert.ok(source.slice(sshIndex, sshIndex + 350).includes('}, 22000)'),
    'AIUI must allow the SSH runner time to finish');
});

test('ten consecutive list intents complete without stale busy state', async () => {
  const runtime = createRuntime();
  for (let i = 0; i < 10; i += 1) {
    const page = {
      data: {},
      keepActionPageOpen: true,
      setData(values) { Object.assign(this.data, values); }
    };
    await runtime.page.onLoad.call(page, { action: 'list' });
    assert.equal(page.data.busy, false, 'each command must release its busy state');
    assert.match(page.data.statusText, /STUDIO/);
  }
  assert.equal(runtime.calls.filter(call => new URL(call.url).pathname === '/health').length, 10);
  assert.equal(runtime.calls.filter(call => new URL(call.url).pathname === '/devices').length, 10);
});

test('unloading an action page aborts its pending bridge request without speaking', async () => {
  let aborted = false;
  const runtime = createRuntime({
    request() { return { abort() { aborted = true; } }; }
  });
  const page = {
    data: {},
    setData(values) { Object.assign(this.data, values); }
  };
  const pending = runtime.page.onLoad.call(page, { action: 'list' });
  assert.equal(page.pendingRequests.length, 1);
  runtime.page.onUnload.call(page);
  await pending;
  assert.equal(aborted, true);
  assert.equal(page.commandCancelled, true);
  assert.equal(runtime.speech.length, 0);
});

test('voice return unwinds all transient pages to the root', () => {
  let requestedDelta = 0;
  const context = {
    wx: { navigateBack(options) { requestedDelta = options.delta; if (options.success) options.success(); } },
    getCurrentPages() { return [{}, {}, {}, {}]; },
    console: { log() {}, warn() {}, error() {} },
    clearTimeout,
    setTimeout,
    Promise
  };
  const executable = match[1]
    .replace('export default {', 'globalThis.pageDefinition = {')
    + '; globalThis.testHooks = { returnToMainVoicePage };';
  vm.runInNewContext(executable, context, { timeout: 1500 });
  context.testHooks.returnToMainVoicePage({});
  assert.equal(requestedDelta, 3);
});

test('TTS task creation watchdog falls back when synthesis never resolves', () => {
  const timers = new Map();
  let nextTimer = 1;
  const spoken = [];
  const wx = { speech: { playTTS(value) { spoken.push(String(value)); } } };
  const context = {
    wx,
    console: { log() {}, warn() {}, error() {} },
    setTimeout(fn, ms) { const id = nextTimer++; timers.set(id, { fn, ms }); return id; },
    clearTimeout(id) { timers.delete(id); },
    Promise,
    SpeechSynthesisUtterance: function SpeechSynthesisUtterance(text) { this.text = text; },
    SpeechAudioPlayer: function SpeechAudioPlayer() {},
    speechSynthesis: { synthesize() { return new Promise(() => {}); } }
  };
  const executable = match[1]
    .replace('export default {', 'globalThis.pageDefinition = {')
    + '\n globalThis.testHooks = { speakAndReturn };';
  vm.runInNewContext(executable, context, { timeout: 1500 });
  const page = {};
  context.testHooks.speakAndReturn(page, 'Проверка стабильности');
  const generation = Array.from(timers.entries()).find(([, timer]) => timer.ms >= 6000);
  assert.ok(generation, 'a watchdog must cover TTS task creation itself');
  generation[1].fn();
  assert.deepEqual(spoken, ['Проверка стабильности']);
  assert.ok(page.returnHomeTimer, 'fallback return timer must be scheduled');
});
