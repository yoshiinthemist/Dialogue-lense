'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const WEB_STREAM_PLAYER_PATH = process.env.DL_WEB_STREAM_PLAYER_SOURCE || path.resolve(
  __dirname,
  '../../app/src/main/java/com/example/ui/player/WebStreamPlayer.kt'
);
const MAIN_ACTIVITY_PATH = path.resolve(
  __dirname,
  '../../app/src/main/java/com/example/MainActivity.kt'
);

function loadHookScript({ isScoutInstance = false, seedDomain = 'example.com', initialIsolate = true, initialMuted = false, initialPlaying = false, documentGeneration = 1 } = {}) {
  const kotlinSrc = fs.readFileSync(WEB_STREAM_PLAYER_PATH, 'utf8');
  const fnIdx = kotlinSrc.indexOf('private fun buildWebStreamHookScript(');
  assert.ok(fnIdx >= 0, 'buildWebStreamHookScript not found in WebStreamPlayer.kt');
  const openTriple = kotlinSrc.indexOf('return """', fnIdx);
  const closeTriple = kotlinSrc.indexOf('""".trimIndent()', openTriple);
  assert.ok(openTriple >= 0 && closeTriple > openTriple, 'Triple-quoted JS template bounds not found');

  let raw = kotlinSrc.slice(openTriple + 'return """'.length, closeTriple);
  raw = raw
    .replace(/\$\{if \(isScoutInstance\) "true" else "false"\}/g, String(!!isScoutInstance))
    .replace(/\$safeSeedDomain/g, String(seedDomain).replace(/'/g, ''))
    .replace(/\$documentGeneration/g, String(documentGeneration))
    .replace(/\$\{if \(initialIsolate\) "true" else "false"\}/g, String(!!initialIsolate))
    .replace(/\$\{if \(initialMuted \|\| isScoutInstance\) "true" else "false"\}/g, String(Boolean(initialMuted || isScoutInstance)))
    .replace(/\$\{if \(initialPlaying\) "true" else "false"\}/g, String(!!initialPlaying));
  return raw;
}

class FakeClassList {
  constructor(owner) {
    this.owner = owner;
    this._set = new Set();
  }
  add(...names) { names.forEach((n) => this._set.add(n)); }
  remove(...names) { names.forEach((n) => this._set.delete(n)); }
  contains(name) { return this._set.has(name); }
  toArray() { return Array.from(this._set); }
}

class FakeElement {
  constructor(tagName, { id = '', className = '', rect = null, src = '', paused = true, duration = 120, volume = 1, muted = false, defaultMuted = false } = {}) {
    this.tagName = tagName.toUpperCase();
    this.id = id;
    this.className = className;
    this._rect = rect || { left: 0, top: 0, width: 640, height: 360 };
    this.attrs = {};
    if (src) this.attrs.src = src;
    this.src = src;
    this.currentSrc = src;
    this.paused = paused;
    this.ended = false;
    this.readyState = 4;
    this.videoWidth = 1280;
    this.videoHeight = 720;
    this.duration = duration;
    this.currentTime = 1.0;
    this.volume = volume;
    this.muted = muted;
    this.defaultMuted = defaultMuted;
    this.playbackRate = 1.0;
    this.dataset = {};
    this.style = { setProperty() {} };
    this.children = [];
    this.parentElement = null;
    this.isConnected = true;
    this.ownerDocument = null;
    this.classList = new FakeClassList(this);
    this._listeners = new Map();
    this.textTracks = [];
    this.seeking = false;
    this.playCalls = 0;
    this.pauseCalls = 0;
    this.playImpl = null;
  }

  play() {
    this.playCalls += 1;
    if (this.playImpl) {
      return this.playImpl();
    }
    this.paused = false;
    return Promise.resolve();
  }

  pause() {
    this.pauseCalls += 1;
    this.paused = true;
    this.dispatchEvent('pause');
  }

  appendChild(child) {
    child.parentElement = this;
    child.ownerDocument = this.ownerDocument;
    this.children.push(child);
    return child;
  }

  removeChild(child) {
    const idx = this.children.indexOf(child);
    if (idx >= 0) {
      this.children.splice(idx, 1);
      child.parentElement = null;
    }
    return child;
  }

  contains(other) {
    let cur = other;
    while (cur) {
      if (cur === this) return true;
      cur = cur.parentElement;
    }
    return false;
  }

  getBoundingClientRect() {
    return { ...this._rect };
  }

  setAttribute(k, v) { this.attrs[k] = String(v); }
  getAttribute(k) { return this.attrs[k] ?? null; }
  hasAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k); }

  addEventListener(type, fn) {
    if (!this._listeners.has(type)) this._listeners.set(type, new Set());
    this._listeners.get(type).add(fn);
  }

  removeEventListener(type, fn) {
    this._listeners.get(type)?.delete(fn);
  }

  dispatchEvent(type) {
    const set = this._listeners.get(type);
    if (!set) return;
    for (const fn of Array.from(set)) {
      fn({ type, target: this });
    }
  }

  querySelectorAll(selector) {
    const wantClasses = selector.startsWith('.') ? [selector.slice(1)] : null;
    const wantTags = !wantClasses
      ? selector.split(',').map((s) => s.trim().toUpperCase())
      : null;
    const out = [];
    const walk = (node) => {
      for (const ch of node.children) {
        if (wantClasses && wantClasses.some((c) => ch.classList.contains(c))) out.push(ch);
        if (wantTags && wantTags.includes(ch.tagName)) out.push(ch);
        walk(ch);
      }
    };
    walk(this);
    return out;
  }

  querySelector(selector) {
    return this.querySelectorAll(selector)[0] || null;
  }
}

function createDomEnv() {
  const docEl = new FakeElement('html');
  const head = new FakeElement('head');
  const body = new FakeElement('body');
  const doc = {
    documentElement: docEl,
    head,
    body,
    title: 'Test Page',
    _listeners: new Map(),
    createElement(tag) {
      const el = new FakeElement(tag);
      el.ownerDocument = doc;
      return el;
    },
    getElementById(id) {
      return [...head.querySelectorAll('style'), ...body.querySelectorAll('div'), ...docEl.querySelectorAll('video')]
        .find((el) => el.id === id) || null;
    },
    querySelectorAll(sel) {
      if (sel.startsWith('.')) return docEl.querySelectorAll(sel);
      return docEl.querySelectorAll(sel);
    },
    querySelector(sel) {
      if (sel.startsWith('meta[')) return null;
      return docEl.querySelector(sel);
    },
    addEventListener(type, fn) {
      if (!this._listeners.has(type)) this._listeners.set(type, new Set());
      this._listeners.get(type).add(fn);
    },
  };
  docEl.ownerDocument = doc;
  head.ownerDocument = doc;
  body.ownerDocument = doc;
  docEl.appendChild(head);
  docEl.appendChild(body);

  const progressCalls = [];
  const diagnosticCalls = [];
  const intervals = [];
  const windowObj = {
    innerWidth: 1080,
    innerHeight: 1920,
    location: { href: 'https://example.com/watch/1' },
    HTMLAnchorElement: function () {},
    DialogueLensWeb: {
      onProgress(cur, dur, playing, documentGeneration) { progressCalls.push({ cur, dur, playing, documentGeneration }); },
      onPlaybackDiagnostic(code, documentGeneration) { diagnosticCalls.push({ code, documentGeneration }); },
      onNavHeartbeat() {},
      onPageMetadata() {},
      onDirectMediaUrl() {},
      onCapturedTracks() {},
    },
    document: doc,
    setInterval(fn, ms) {
      intervals.push({ fn, ms });
      return intervals.length;
    },
    Date,
    Math,
    isFinite,
    String,
    Array,
    JSON,
  };
  windowObj.HTMLAnchorElement.prototype = { click() {} };
  windowObj.window = windowObj;
  doc.defaultView = windowObj;

  return { doc, body, head, docEl, windowObj, progressCalls, diagnosticCalls, intervals };
}

function runHook(env, options = {}) {
  const code = loadHookScript(options);
  const context = vm.createContext({
    ...env.windowObj,
    window: env.windowObj,
    document: env.doc,
    HTMLAnchorElement: env.windowObj.HTMLAnchorElement,
    location: env.windowObj.location,
    setInterval: env.windowObj.setInterval,
  });
  vm.runInContext(code, context, { filename: 'web_stream_hook.js' });
  return context;
}

test('1. dlWebUnmute restores volume=1 and clears muted & defaultMuted from zero-gain silenced video', () => {
  const env = createDomEnv();
  const video = new FakeElement('video', { volume: 0, muted: true, defaultMuted: true });
  env.body.appendChild(video);

  runHook(env, { isScoutInstance: false, initialMuted: true });
  assert.equal(video.muted, true);

  env.windowObj.dlWebUnmute();
  assert.equal(video.volume, 1);
  assert.equal(video.muted, false);
  assert.equal(video.defaultMuted, false);
});

test('2. App mute and unmute intents persist across late/replacement video elements via syncCycle', () => {
  const env = createDomEnv();
  runHook(env, { isScoutInstance: false, initialMuted: true });

  const lateVideo = new FakeElement('video', { volume: 0.4, muted: false, defaultMuted: false });
  env.body.appendChild(lateVideo);
  env.windowObj.__dlScanTracks();
  assert.equal(lateVideo.muted, true);
  assert.equal(lateVideo.defaultMuted, true);
  assert.equal(lateVideo.volume, 1);

  env.windowObj.dlWebUnmute();
  assert.equal(lateVideo.muted, false);
  assert.equal(lateVideo.volume, 1);

  // Replace with a brand-new muted/zero-gain element -> inherits unmuted + volume 1
  env.body.removeChild(lateVideo);
  lateVideo.isConnected = false;
  const replacementVideo = new FakeElement('video', { volume: 0, muted: true, defaultMuted: true });
  env.body.appendChild(replacementVideo);
  env.windowObj.__dlScanTracks();
  assert.equal(replacementVideo.muted, false);
  assert.equal(replacementVideo.defaultMuted, false);
  assert.equal(replacementVideo.volume, 1);
});

test('3. Site volumechange/loadedmetadata/play/emptied events trying to mute or zero volume are corrected', () => {
  const env = createDomEnv();
  const video = new FakeElement('video', { volume: 1, muted: false });
  env.body.appendChild(video);
  runHook(env, { isScoutInstance: false, initialMuted: false });

  video.volume = 0;
  video.muted = true;
  video.dispatchEvent('volumechange');
  assert.equal(video.volume, 1);
  assert.equal(video.muted, false);

  video.volume = 0.2;
  video.defaultMuted = true;
  video.dispatchEvent('loadedmetadata');
  assert.equal(video.volume, 1);
  assert.equal(video.defaultMuted, false);
  assert.equal(video.muted, false);
});

test('4. Re-injecting hook with updated initialMuted re-applies desired audio state immediately', () => {
  const env = createDomEnv();
  const video = new FakeElement('video', { volume: 0, muted: true });
  env.body.appendChild(video);

  runHook(env, { isScoutInstance: false, initialMuted: true });
  assert.equal(video.muted, true);

  runHook(env, { isScoutInstance: false, initialMuted: false });
  assert.equal(env.windowObj.__dlDesiredMuted, false);
  assert.equal(video.muted, false);
  assert.equal(video.volume, 1);
});

test('5. Scout instance always enforces muted=true, volume=0 and ignores dlWebUnmute', () => {
  const env = createDomEnv();
  const video = new FakeElement('video', { volume: 1, muted: false });
  env.body.appendChild(video);

  runHook(env, { isScoutInstance: true, initialMuted: false });
  assert.equal(video.muted, true);
  assert.equal(video.volume, 0);

  env.windowObj.dlWebUnmute();
  assert.equal(video.muted, true);
  assert.equal(video.volume, 0);

  video.muted = false;
  video.volume = 0.9;
  video.dispatchEvent('play');
  assert.equal(video.muted, true);
  assert.equal(video.volume, 0);
});

test('6. Compact page-control parent with different boundary is NOT chosen as stage wrapper', () => {
  const env = createDomEnv();
  const serverControls = new FakeElement('div', { id: 'server-controls' });
  const container = new FakeElement('div', {
    className: 'player-container',
    rect: { left: 0, top: 0, width: 640, height: 420 },
  });
  const video = new FakeElement('video', {
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  container.appendChild(video);
  container.appendChild(serverControls);
  env.body.appendChild(container);

  runHook(env, { isScoutInstance: false, initialIsolate: true });
  assert.equal(video.classList.contains('dl-isolated-stage'), true);
  assert.equal(container.classList.contains('dl-isolated-stage'), false);
  assert.equal(serverControls.classList.contains('dl-isolated-hidden'), true);
});

test('7. Matching same-boundary single-video player wrapper IS preserved for custom controls', () => {
  const env = createDomEnv();
  const playerRoot = new FakeElement('div', {
    className: 'vjs-player-root',
    rect: { left: 10, top: 20, width: 640, height: 360 },
  });
  const video = new FakeElement('video', {
    rect: { left: 10, top: 20, width: 640, height: 360 },
  });
  const overlayControls = new FakeElement('div', { className: 'vjs-control-bar' });
  playerRoot.appendChild(video);
  playerRoot.appendChild(overlayControls);
  env.body.appendChild(playerRoot);

  runHook(env, { isScoutInstance: false, initialIsolate: true });
  assert.equal(playerRoot.classList.contains('dl-isolated-stage'), true);
  assert.equal(video.classList.contains('dl-isolated-stage'), false);
  assert.equal(overlayControls.classList.contains('dl-isolated-hidden'), false);
});

test('8. Fallback embed iframe isolates the iframe element itself rather than page controls wrapper', () => {
  const env = createDomEnv();
  const outerWrap = new FakeElement('div', {
    className: 'video-wrap',
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  const iframe = new FakeElement('iframe', {
    src: 'https://embed.example.org/player/123',
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  iframe.setAttribute('allowfullscreen', 'true');
  outerWrap.appendChild(iframe);
  env.body.appendChild(outerWrap);

  runHook(env, { isScoutInstance: false, initialIsolate: true });
  assert.equal(iframe.classList.contains('dl-isolated-stage'), true);
  assert.equal(outerWrap.classList.contains('dl-isolated-stage'), false);
});

test('9. Isolation stage stability: repeated syncCycle calls do NOT clear or re-select active stage', () => {
  const env = createDomEnv();
  const playerRoot = new FakeElement('div', {
    className: 'plyr-player',
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  const video = new FakeElement('video', {
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  playerRoot.appendChild(video);
  env.body.appendChild(playerRoot);

  runHook(env, { isScoutInstance: false, initialIsolate: true });
  assert.equal(env.windowObj.__dlIsolatedTarget, playerRoot);

  // Even after CSS changes playerRoot's bounding rect to full viewport, it must remain the stable stage
  playerRoot._rect = { left: 0, top: 0, width: 1080, height: 1920 };
  env.windowObj.__dlScanTracks();
  assert.equal(env.windowObj.__dlIsolatedTarget, playerRoot);
  assert.equal(playerRoot.classList.contains('dl-isolated-stage'), true);
});

test('10. Base CSS avoids fixed-to-relative override and avoids forced flex reflow on stage', () => {
  const env = createDomEnv();
  runHook(env, { isScoutInstance: false });
  const styleEl = env.doc.getElementById('dl-hide-native-captions');
  assert.ok(styleEl, 'dl-hide-native-captions style tag must exist');
  const css = styleEl.textContent;
  assert.ok(css.includes('position: fixed !important'), 'stage must use fixed positioning');
  assert.ok(css.includes('display: block !important'), 'stage must use display: block instead of forced flex');
  assert.equal(css.includes('display: flex'), false);
  assert.equal(css.includes('video.dl-isolated-stage { position: relative'), false);
  assert.equal(css.includes('position: relative !important'), false);
});

test('11. Kotlin wiring routes hardware volume keys and resets bridge readiness across navigation', () => {
  const mainSrc = fs.readFileSync(MAIN_ACTIVITY_PATH, 'utf8');
  assert.ok(
    mainSrc.includes('volumeControlStream = AudioManager.STREAM_MUSIC'),
    'MainActivity must route hardware volume keys to AudioManager.STREAM_MUSIC'
  );

  const webPlayerSrc = fs.readFileSync(WEB_STREAM_PLAYER_PATH, 'utf8');
  assert.ok(
    webPlayerSrc.includes('holder.bridgeReady = false') &&
      webPlayerSrc.includes('holder.bridgeDocumentGeneration += 1'),
    'WebStreamPlayer onPageStarted must reset bridgeReady and increment bridgeDocumentGeneration'
  );
  assert.ok(
    webPlayerSrc.includes('initialMuted = holder.desiredMuted'),
    'WebStreamPlayer injectGuardScript must forward holder.desiredMuted'
  );
  assert.ok(
    webPlayerSrc.includes('initialPlaying = holder.desiredPlaying') &&
      webPlayerSrc.includes('holder.lastAppliedPlayGeneration == holder.bridgeDocumentGeneration'),
    'WebStreamPlayer must forward holder.desiredPlaying and re-apply playRequest across bridge generations'
  );
});

test('12. dlWebPlay persists across late-mounted video and initialPlaying=true, while dlWebPause stops retries', () => {
  const env = createDomEnv();
  // Inject before any <video> is in DOM with initialPlaying=true
  runHook(env, { isScoutInstance: false, initialMuted: false, initialPlaying: true });
  assert.equal(env.windowObj.__dlDesiredPlaying, true);

  // Late-mounted video appears paused -> next syncCycle must kick play()
  const lateVideo = new FakeElement('video', { paused: true, volume: 0, muted: true });
  let shouldStayPausedOnFirstKick = true;
  lateVideo.playImpl = () => {
    if (shouldStayPausedOnFirstKick) {
      return Promise.resolve();
    }
    lateVideo.paused = false;
    lateVideo.dispatchEvent('playing');
    return Promise.resolve();
  };
  env.body.appendChild(lateVideo);
  env.windowObj.__dlScanTracks();
  assert.equal(lateVideo.playCalls, 1);
  assert.equal(lateVideo.muted, false);
  assert.equal(lateVideo.volume, 1);

  // Subsequent dlWebPlay() kicks again and once playing event fires, video stays playing
  shouldStayPausedOnFirstKick = false;
  env.windowObj.dlWebPlay();
  assert.equal(lateVideo.playCalls, 2);
  assert.equal(lateVideo.paused, false);

  // Explicit pause stops auto-retry even after grace window
  env.windowObj.dlWebPause();
  assert.equal(env.windowObj.__dlDesiredPlaying, false);
  assert.equal(lateVideo.paused, true);
  env.windowObj.__dlScanTracks();
  assert.equal(lateVideo.playCalls, 2);
});

test('13. Rejected Play keeps actual playback false and reports a safe, bounded failure', async () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video', { paused: true });
  video.playImpl = () => Promise.reject(Object.assign(new Error('private page details'), { name: 'NotAllowedError' }));
  env.body.appendChild(video);
  runHook(env);
  env.windowObj.dlWebPlay();
  await Promise.resolve();
  env.windowObj.__dlScanTracks();
  assert.equal(env.progressCalls.at(-1).playing, false, 'a requested or rejected Play must not advance the app clock');
  assert.equal(env.progressCalls.at(-1).cur, 1000);
  assert.equal(env.windowObj.__dlDesiredPlaying, true, 'intent stays separate from observed playback');
  assert.deepEqual(env.diagnosticCalls.map((x) => x.code), ['play_blocked']);
  for (let i = 0; i < 30; i += 1) { now += 700; env.windowObj.__dlScanTracks(); }
  assert.equal(video.playCalls, 1, 'terminal rejection must stop automatic retries');
  assert.equal(env.diagnosticCalls.length, 1, 'identical diagnostics must be deduplicated');
  assert.equal(JSON.stringify(env.diagnosticCalls).includes('private page details'), false);
});

test('14. A seek issued before video mount waits for metadata and is applied once', () => {
  const env = createDomEnv();
  runHook(env);
  env.windowObj.dlWebSeek(75);
  const video = new FakeElement('video');
  video.readyState = 0;
  let position = 1;
  let writes = 0;
  Object.defineProperty(video, 'currentTime', {
    get: () => position,
    set: (value) => { assert.ok(video.readyState >= 1); writes += 1; position = value; },
  });
  env.body.appendChild(video);
  env.windowObj.__dlScanTracks();
  assert.equal(writes, 0, 'wait for metadata before assigning currentTime');
  video.readyState = 1;
  video.dispatchEvent('loadedmetadata');
  env.windowObj.__dlScanTracks();
  assert.equal(position, 75, 'late mounted media receives the requested seek');
  assert.equal(writes, 1);
  position = 80;
  for (let i = 0; i < 5; i += 1) env.windowObj.__dlScanTracks();
  assert.equal(position, 80, 'subsequent scans must not rewind playback');
  assert.equal(writes, 1);
});

test('15. Pause cancels pending retry and ignores an in-flight Play rejection', async () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video');
  let rejectPlay;
  video.playImpl = () => new Promise((resolve, reject) => { rejectPlay = reject; });
  env.body.appendChild(video);
  runHook(env);
  env.windowObj.dlWebPlay();
  env.windowObj.dlWebPause();
  rejectPlay(Object.assign(new Error('cancelled'), { name: 'NotAllowedError' }));
  await Promise.resolve();
  now += 2000;
  env.windowObj.__dlScanTracks();
  assert.equal(video.playCalls, 1);
  assert.equal(env.progressCalls.at(-1).playing, false);
  assert.equal(env.diagnosticCalls.length, 0, 'cancelled intent must not emit a late failure');
});

test('16. Missing accessible media times out once, without treating an embed as playing', () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const frame = new FakeElement('iframe', { src: 'https://example.net/embed/neutral' });
  Object.defineProperty(frame, 'contentDocument', { get() { throw new Error('cross-origin'); } });
  env.body.appendChild(frame);
  runHook(env, { initialPlaying: true });
  assert.equal(env.progressCalls.at(-1)?.playing, false);
  now += 8100;
  env.windowObj.__dlScanTracks();
  assert.equal(env.diagnosticCalls.at(-1)?.code, 'embedded_player');
  const calls = env.diagnosticCalls.length;
  for (let i = 0; i < 10; i += 1) { now += 1000; env.windowObj.__dlScanTracks(); }
  assert.equal(env.diagnosticCalls.length, calls);
  assert.ok(env.progressCalls.every((x) => x.playing === false));
});

test('17. Pending seek follows a replacement before metadata, then is consumed', () => {
  const env = createDomEnv();
  const first = new FakeElement('video');
  first.readyState = 0;
  env.body.appendChild(first);
  runHook(env);
  env.windowObj.dlWebSeek(40);
  env.body.removeChild(first);
  const second = new FakeElement('video');
  env.body.appendChild(second);
  env.windowObj.__dlScanTracks();
  assert.equal(second.currentTime, 40);
  env.body.removeChild(second);
  const third = new FakeElement('video');
  third.currentTime = 46;
  env.body.appendChild(third);
  env.windowObj.__dlScanTracks();
  assert.equal(third.currentTime, 46, 'replacing media after a completed seek must not replay an obsolete request');
});

test('18. Re-injection does not restart the bounded Play retry window or re-apply a seek', () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video');
  video.playImpl = () => Promise.resolve(); // remains paused: resolving a promise is not proof of playback
  env.body.appendChild(video);
  runHook(env, { initialPlaying: true });
  env.windowObj.dlWebSeek(20);
  video.currentTime = 25;
  const deadline = env.windowObj.__dlPlayKickDeadline;
  now += 4000;
  runHook(env, { initialPlaying: true });
  assert.equal(env.windowObj.__dlPlayKickDeadline, deadline);
  assert.equal(video.currentTime, 25);
  now += 4100;
  env.windowObj.__dlScanTracks();
  assert.equal(env.diagnosticCalls.at(-1)?.code, 'play_timeout');
  assert.equal(env.progressCalls.at(-1).playing, false);
});

test('19. Buffering and missing media stop reported playback while preserving the last observed clock', () => {
  const env = createDomEnv();
  const video = new FakeElement('video', { paused: false });
  video.currentTime = 31;
  env.body.appendChild(video);
  runHook(env, { documentGeneration: 7 });
  assert.equal(env.progressCalls.at(-1).playing, true);
  assert.equal(env.progressCalls.at(-1).documentGeneration, 7);
  video.readyState = 2;
  env.windowObj.__dlScanTracks();
  assert.equal(env.progressCalls.at(-1).playing, false);
  env.body.removeChild(video);
  env.windowObj.__dlScanTracks();
  assert.equal(env.progressCalls.at(-1).playing, false);
  assert.equal(env.progressCalls.at(-1).cur, 31000);
});

test('20. Old media rejection cannot overwrite a successfully playing replacement', async () => {
  const env = createDomEnv();
  const first = new FakeElement('video');
  let rejectPlay;
  first.playImpl = () => new Promise((resolve, reject) => { rejectPlay = reject; });
  env.body.appendChild(first);
  runHook(env);
  env.windowObj.dlWebPlay();
  env.body.removeChild(first);
  const second = new FakeElement('video', { paused: false });
  env.body.appendChild(second);
  env.windowObj.__dlScanTracks();
  rejectPlay(Object.assign(new Error('stale source'), { name: 'NotSupportedError' }));
  await Promise.resolve();
  assert.equal(env.progressCalls.at(-1).playing, true);
  assert.equal(env.diagnosticCalls.length, 0);
});

test('21. Transient interrupted Play retries only inside its deadline', async () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video');
  video.playImpl = () => Promise.reject(Object.assign(new Error('source switching'), { name: 'AbortError' }));
  env.body.appendChild(video);
  runHook(env);
  env.windowObj.dlWebPlay();
  for (let i = 0; i < 25; i += 1) {
    await Promise.resolve();
    now += 700;
    env.windowObj.__dlScanTracks();
  }
  assert.ok(video.playCalls > 1 && video.playCalls <= 13, 'transient retries must stay within the 8-second window');
  assert.deepEqual(env.diagnosticCalls.map((x) => x.code), ['play_timeout']);
  assert.ok(env.progressCalls.every((x) => !x.playing));
});

test('22. A seek that the media keeps rejecting stops retries and exposes a safe diagnostic', () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video');
  let writes = 0;
  Object.defineProperty(video, 'currentTime', {
    get: () => 1,
    set: () => { writes += 1; throw new Error('private seek failure'); },
  });
  env.body.appendChild(video);
  runHook(env);
  assert.doesNotThrow(() => env.windowObj.dlWebSeek(25));
  for (let i = 0; i < 25; i += 1) { now += 700; env.windowObj.__dlScanTracks(); }
  assert.ok(writes > 1 && writes <= 13);
  assert.deepEqual(env.diagnosticCalls.map((x) => x.code), ['seek_failed']);
  assert.equal(env.windowObj.__dlPendingSeek, null);
});

test('23. A newer pending seek replaces an older request, and Pause preserves the requested position', () => {
  const env = createDomEnv();
  runHook(env, { initialPlaying: true });
  env.windowObj.dlWebSeek(20);
  env.windowObj.dlWebSeek(55);
  env.windowObj.dlWebPause();
  const video = new FakeElement('video');
  env.body.appendChild(video);
  env.windowObj.__dlScanTracks();
  assert.equal(video.currentTime, 55);
  assert.equal(video.playCalls, 0, 'app Pause cancels late autoplay but must allow a paused seek');
  assert.equal(env.progressCalls.at(-1).playing, false);
});

test('24. Re-injecting hook updates active documentGeneration without resetting retry deadline', () => {
  const env = createDomEnv();
  let now = 10000;
  env.windowObj.Date = { now: () => now };
  const video = new FakeElement('video', { paused: false });
  env.body.appendChild(video);

  runHook(env, { documentGeneration: 3, initialPlaying: true });
  const deadline = env.windowObj.__dlPlayKickDeadline;
  assert.equal(env.progressCalls.at(-1).documentGeneration, 3);

  runHook(env, { documentGeneration: 4, initialPlaying: true });
  assert.equal(env.windowObj.__dlPlayKickDeadline, deadline);
  assert.equal(env.progressCalls.at(-1).documentGeneration, 4);
});

test('25. Empty unready <video> tag does not shadow a valid embed iframe', () => {
  const env = createDomEnv();
  const emptyDummyVideo = new FakeElement('video', {
    paused: true,
    src: '',
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  emptyDummyVideo.readyState = 0;
  emptyDummyVideo.videoWidth = 0;
  emptyDummyVideo.videoHeight = 0;
  emptyDummyVideo.duration = NaN;
  const embedFrame = new FakeElement('iframe', {
    src: 'https://embed.example.net/e/abc123',
    rect: { left: 0, top: 0, width: 640, height: 360 },
  });
  embedFrame.setAttribute('allowfullscreen', 'true');
  env.body.appendChild(emptyDummyVideo);
  env.body.appendChild(embedFrame);

  runHook(env, { isScoutInstance: false, initialIsolate: true });
  assert.equal(embedFrame.classList.contains('dl-isolated-stage'), true);
  assert.equal(emptyDummyVideo.classList.contains('dl-isolated-stage'), false);
});
