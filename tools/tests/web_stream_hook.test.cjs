/*
 * Dependency-free behavioral tests of the actual shipped JavaScript.
 * Run: node --test tools/tests/web_stream_hook.test.cjs
 * This small DOM double models media events and fixed input rectangles. It is
 * not a rendering engine and does not validate CSS geometry or Android sound.
 * The companion .browser.test.cjs exercises those DOM/layout cases in Chromium.
 */
const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const { hook } = require('./web_stream_hook_source.cjs');

function fixture(options = {}, mount = true) {
  const pendingEvents = [];
  let doc;
  class Element {
    constructor(tag) {
      this.tagName = tag.toUpperCase(); this.children = []; this.parentElement = null;
      this.ownerDocument = doc; this.id = ''; this.dataset = {}; this.innerText = '';
      this.attributes = new Map(); this.listeners = new Map();
      const classes = new Set();
      this.classList = { add: n => classes.add(n), remove: n => classes.delete(n), contains: n => classes.has(n) };
      Object.defineProperty(this, 'className', { get: () => [...classes].join(' ') });
      this.style = { setProperty() {} };
      this.rect = { x: 0, y: 0, left: 0, top: 0, width: 200, height: 112 };
    }
    appendChild(child) { child.remove(); child.parentElement = this; this.children.push(child); return child; }
    remove() {
      if (this.parentElement) this.parentElement.children = this.parentElement.children.filter(n => n !== this);
      this.parentElement = null;
    }
    get isConnected() { return this === doc.documentElement || !!this.parentElement?.isConnected; }
    contains(node) { return this === node || this.children.some(c => c.contains(node)); }
    getBoundingClientRect() { return this.rect; }
    setAttribute(name, value) { this.attributes.set(name, String(value)); }
    getAttribute(name) { return this.attributes.get(name) ?? null; }
    hasAttribute(name) { return this.attributes.has(name); }
    removeAttribute(name) { this.attributes.delete(name); }
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) this.listeners.set(type, new Set());
      this.listeners.get(type).add(fn);
    }
    removeEventListener(type, fn) { this.listeners.get(type)?.delete(fn); }
    dispatch(type) { for (const fn of [...(this.listeners.get(type) || [])]) fn({ type, target: this }); }
    querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
    querySelectorAll(selector) {
      const choices = selector.split(',').map(s => s.trim());
      const match = n => choices.some(s => s.startsWith('.') ? n.classList.contains(s.slice(1)) :
        s.startsWith('#') ? n.id === s.slice(1) : n.tagName === s.toUpperCase());
      const result = [];
      const walk = n => { for (const child of n.children) { if (match(child)) result.push(child); walk(child); } };
      walk(this); return result;
    }
  }
  class Media extends Element {
    constructor() {
      super('video'); this._muted = true; this._volume = 0; this.defaultMuted = true;
      this.paused = true; this.ended = false; this.readyState = 4; this.videoWidth = 640; this.videoHeight = 360;
      this.duration = 120; this.currentTime = 0; this.textTracks = []; this.controls = true; this.src = '';
    }
    get muted() { return this._muted; }
    set muted(value) { if (this._muted !== !!value) { this._muted = !!value; pendingEvents.push([this, 'volumechange']); } }
    get volume() { return this._volume; }
    set volume(value) { if (this._volume !== value) { this._volume = value; pendingEvents.push([this, 'volumechange']); } }
    play() { this.paused = false; this.dispatch('play'); return Promise.resolve(); }
    pause() { this.paused = true; }
  }
  doc = { title: '', addEventListener() {} };
  doc.documentElement = new Element('html'); doc.head = new Element('head'); doc.body = new Element('body');
  doc.documentElement.appendChild(doc.head); doc.documentElement.appendChild(doc.body);
  doc.querySelectorAll = s => doc.documentElement.querySelectorAll(s);
  doc.querySelector = s => doc.documentElement.querySelector(s);
  doc.getElementById = id => doc.querySelector('#' + id);
  doc.createElement = tag => new Element(tag);
  const media = new Media();
  if (mount) doc.body.appendChild(media);
  const reports = [];
  const context = vm.createContext({
    document: doc, location: { href: 'https://example.test/watch' }, URL, Date, console,
    setInterval() {}, innerWidth: 443,
    getComputedStyle: () => ({ display: 'block', visibility: 'visible', pointerEvents: 'auto', zIndex: '0', opacity: '1', backgroundColor: '#000' }),
    DialogueLensWeb: {
      onProgress: (...args) => reports.push(args), onCapturedTracks() {}, onDirectMediaUrl() {},
      onPageMetadata() {}, onPopupBlocked() {}, onNavHeartbeat() {},
    },
  });
  context.window = context;
  const flush = () => {
    let count = 0;
    while (pendingEvents.length) {
      assert.ok(count++ < 100, 'audio policy must converge instead of generating infinite volumechange events');
      const [element, type] = pendingEvents.shift(); element.dispatch(type);
    }
  };
  const install = overrides => { vm.runInContext(hook({ ...options, ...overrides }), context); flush(); };
  install();
  const cycle = () => { context.__dlScanTracks(); flush(); };
  return { context, doc, media, Media, Element, cycle, flush, install, reports };
}

function assertAudible(v) {
  assert.equal(v.muted, false); assert.equal(v.volume, 1); assert.equal(v.defaultMuted, false);
}

test('explicit Viewer unmute restores zero volume and stale muted default', () => {
  const f = fixture(); f.context.dlWebUnmute(); f.flush(); assertAudible(f.media);
});

test('new document applies initial Viewer audio policy without a second toggle', () => {
  const f = fixture(); f.cycle(); assertAudible(f.media);
});

test('Viewer intent set before media exists applies when the video appears', () => {
  const f = fixture({}, false); f.context.dlWebUnmute(); f.doc.body.appendChild(f.media); f.cycle(); assertAudible(f.media);
});

test('explicit Viewer mute survives Play and Pause; Unmute restores volume', () => {
  const f = fixture(); f.context.dlWebUnmute(); f.context.dlWebMute();
  f.context.dlWebPlay(); f.cycle(); assert.equal(f.media.muted, true);
  f.context.dlWebPause(); f.context.dlWebPlay(); f.cycle(); assert.equal(f.media.muted, true);
  f.context.dlWebUnmute(); f.flush(); assertAudible(f.media);
});

test('saved mute initializes a new document and also survives repeated injection', () => {
  const f = fixture({ muted: true }); f.media.muted = false; f.media.volume = 0.2; f.cycle();
  assert.equal(f.media.muted, true); assert.equal(f.media.volume, 1);
  f.install({ muted: false }); assertAudible(f.media);
});

test('volumechange events enforce Viewer policy and settle without an event loop', () => {
  const f = fixture(); f.context.dlWebUnmute(); f.cycle();
  f.media.muted = true; f.media.volume = 0; f.flush(); assertAudible(f.media);
});

test('replacement media inherits audible policy, then explicit mute policy', () => {
  const f = fixture(); f.context.dlWebUnmute(); f.cycle(); f.media.remove();
  const replacement = new f.Media(); f.doc.body.appendChild(replacement); f.cycle(); assertAudible(replacement);
  f.context.dlWebMute(); replacement.remove(); const next = new f.Media(); next.muted = false;
  f.doc.body.appendChild(next); f.cycle(); assert.equal(next.muted, true); assert.equal(next.volume, 1);
  assert.equal(f.media.listeners.get('volumechange')?.size || 0, 0, 'detached media handlers are removed');
});

test('Scout stays silent through Unmute, Play and source-site volume changes', () => {
  const f = fixture({ scout: true }); f.context.dlWebUnmute(); f.context.dlWebPlay(); f.cycle();
  f.media.muted = false; f.media.volume = 1; f.cycle();
  assert.equal(f.media.muted, true); assert.equal(f.media.volume, 0);
});

test('Viewer and Scout policy remain independent across separate documents', () => {
  const viewer = fixture(); const scout = fixture({ scout: true }); viewer.cycle(); scout.cycle();
  assertAudible(viewer.media); assert.equal(scout.media.muted, true); assert.equal(scout.media.volume, 0);
});

test('isolation retains one media stage when post-isolation geometry changes', () => {
  const f = fixture({ isolate: false }); f.media.remove();
  const shell = new f.Element('div'); shell.classList.add('player-shell'); shell.rect = { left: 0, top: 0, width: 443, height: 300 };
  const inner = new f.Element('div'); inner.classList.add('player'); inner.rect = { left: 0, top: 0, width: 200, height: 112 };
  const servers = new f.Element('div');
  f.doc.body.appendChild(shell); shell.appendChild(inner); inner.appendChild(f.media); shell.appendChild(servers);
  f.context.dlSetVideoIsolation(true);
  const initial = f.context.__dlIsolatedTarget;
  assert.equal(initial === inner, true, 'same-boundary media wrapper retains its controls');
  inner.rect = { left: 0, top: 0, width: 443, height: 250 }; f.media.rect = { ...inner.rect };
  for (let i = 0; i < 20; i++) {
    f.cycle(); assert.equal(f.context.__dlIsolatedTarget === initial, true, `stage changes on cycle ${i}`);
  }
  assert.equal(servers.classList.contains('dl-isolated-hidden'), true);
});

test('disabling isolation removes classes and detached media gets a new stage', () => {
  const f = fixture(); f.cycle(); f.context.dlSetVideoIsolation(false);
  assert.equal(f.media.classList.contains('dl-isolated-stage'), false);
  f.media.remove(); const replacement = new f.Media(); f.doc.body.appendChild(replacement);
  f.context.dlSetVideoIsolation(true); f.cycle(); assert.equal(f.context.__dlIsolatedTarget === replacement, true);
  assert.equal(replacement.isConnected, true);
});
