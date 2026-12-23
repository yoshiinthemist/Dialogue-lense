/*
 * Browser regression checks for the JavaScript actually shipped inside WebStreamPlayer.kt.
 * Run: node --test tools/tests/web_stream_hook.browser.test.cjs
 * Needs Playwright and Chromium. CHROMIUM_EXECUTABLE can select a local browser.
 * DL_WEBSTREAM_SOURCE can point at an older Kotlin file to demonstrate regressions.
 * All fixtures are local neutral HTML. These checks do not validate Android audio output.
 */
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { chromium } = require('playwright');
const { hook } = require('./web_stream_hook_source.cjs');

let browser;
before(async () => {
  const executablePath = process.env.CHROMIUM_EXECUTABLE ||
    (fs.existsSync('/usr/lib/chromium/chromium') ? '/usr/bin/chromium' : undefined);
  browser = await chromium.launch({
    executablePath,
    headless: true,
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--autoplay-policy=no-user-gesture-required'],
  });
});
after(async () => { await browser?.close(); });

const video = '<video id="media" muted controls style="width:200px;height:112px"></video>';

async function fixture(t, { html = video, options = {}, viewport = { width: 443, height: 250 } } = {}) {
  const context = await browser.newContext({ viewport });
  t.after(() => context.close());
  await context.route('**/*', route => route.abort());
  const page = await context.newPage();
  await page.setContent(`<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head><body>${html}</body></html>`);
  await page.evaluate(() => {
    // Native bridge calls are recorded; browser media and layout remain real.
    window.__reports = [];
    window.DialogueLensWeb = {
      onProgress: (...args) => window.__reports.push(args),
      onCapturedTracks() {}, onDirectMediaUrl() {}, onPageMetadata() {},
      onPopupBlocked() {}, onNavHeartbeat() {},
    };
    // Advance the production heartbeat deterministically in each scenario.
    window.setInterval = () => 1;
    for (const v of document.querySelectorAll('video')) {
      v.muted = true;
      v.volume = 0;
    }
  });
  await page.addScriptTag({ content: hook(options) });
  return page;
}

async function audioState(page, selector = '#media') {
  return page.locator(selector).evaluate(v => ({
    muted: v.muted, volume: v.volume, defaultMuted: v.defaultMuted,
  }));
}

async function cycles(page, count = 1) {
  await page.evaluate(n => { for (let i = 0; i < n; i++) window.__dlScanTracks(); }, count);
}

function assertFillsViewport(rect, label) {
  assert.ok(Math.abs(rect.x) < 1, `${label}: left=${rect.x}`);
  assert.ok(Math.abs(rect.y) < 1, `${label}: top=${rect.y}`);
  assert.ok(Math.abs(rect.width - 443) < 1, `${label}: width=${rect.width}`);
  assert.ok(Math.abs(rect.height - 250) < 1, `${label}: height=${rect.height}`);
}

test('Viewer unmute restores both live mute and zero element volume', async t => {
  const page = await fixture(t);
  await page.evaluate(() => window.dlWebUnmute());
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
});

test('new Viewer document initializes audible policy without another native mute toggle', async t => {
  const page = await fixture(t);
  await cycles(page);
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
});

test('unmute requested before a late media element is retained', async t => {
  const page = await fixture(t, { html: '<main id="mount"></main>' });
  await page.evaluate(() => window.dlWebUnmute());
  await page.evaluate(markup => {
    document.querySelector('#mount').innerHTML = markup;
    document.querySelector('video').volume = 0;
  }, video);
  await cycles(page);
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
});

test('explicit Viewer mute survives Play and Pause, then Unmute restores full element volume', async t => {
  const page = await fixture(t);
  await page.evaluate(() => { window.dlWebUnmute(); window.dlWebMute(); window.dlWebPlay(); });
  await cycles(page, 3);
  assert.equal((await audioState(page)).muted, true);
  await page.evaluate(() => { window.dlWebPause(); window.dlWebPlay(); });
  assert.equal((await audioState(page)).muted, true);
  await page.evaluate(() => window.dlWebUnmute());
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
});

test('saved Viewer mute initializes a newly loaded document', async t => {
  const page = await fixture(t, { options: { muted: true } });
  await page.evaluate(() => { const v = document.querySelector('video'); v.muted = false; v.volume = 0.2; });
  await cycles(page);
  const state = await audioState(page);
  assert.equal(state.muted, true);
  assert.equal(state.volume, 1);
});

test('a site volume change cannot strand an unmuted Viewer at zero volume', async t => {
  const page = await fixture(t);
  await page.evaluate(() => window.dlWebUnmute());
  await cycles(page);
  await page.evaluate(() => {
    const v = document.querySelector('video');
    v.muted = true;
    v.volume = 0;
    v.dispatchEvent(new Event('volumechange'));
  });
  await cycles(page);
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
});

test('replacement media inherits the current Viewer policy, including explicit mute', async t => {
  const page = await fixture(t);
  await page.evaluate(() => window.dlWebUnmute());
  await cycles(page);
  await page.evaluate(markup => {
    document.querySelector('video').outerHTML = markup;
    document.querySelector('video').volume = 0;
  }, video);
  await cycles(page);
  assert.deepEqual(await audioState(page), { muted: false, volume: 1, defaultMuted: false });
  await page.evaluate(() => window.dlWebMute());
  await page.evaluate(markup => {
    document.querySelector('video').outerHTML = markup;
    const v = document.querySelector('video');
    v.muted = false;
    v.volume = 0.2;
  }, video);
  await cycles(page);
  const state = await audioState(page);
  assert.equal(state.muted, true);
  assert.equal(state.volume, 1);
});

test('Scout remains silent after Unmute, Play, and a source-site volume change', async t => {
  const page = await fixture(t, { options: { scout: true } });
  await page.evaluate(() => { window.dlWebUnmute(); window.dlWebPlay(); });
  await cycles(page);
  await page.evaluate(() => {
    const v = document.querySelector('video'); v.muted = false; v.volume = 1;
  });
  await cycles(page);
  const state = await audioState(page);
  assert.equal(state.muted, true);
  assert.equal(state.volume, 0);
});

test('separate Viewer and Scout documents keep independent mute policies', async t => {
  const viewer = await fixture(t);
  const scout = await fixture(t, { options: { scout: true } });
  await cycles(viewer);
  await cycles(scout);
  assert.equal((await audioState(viewer)).muted, false);
  assert.equal((await audioState(viewer)).volume, 1);
  assert.equal((await audioState(scout)).muted, true);
  assert.equal((await audioState(scout)).volume, 0);
});

test('a video chosen as its own stage stays fixed to the viewport despite page siblings', async t => {
  const page = await fixture(t, {
    html: `<header style="height:95px">Page header</header>${video}<footer>Page footer</footer>`,
  });
  await cycles(page, 3);
  assertFillsViewport(await page.locator('#media').boundingBox(), 'standalone media');
  assert.equal(await page.locator('#media').evaluate(v => getComputedStyle(v).position), 'fixed');
});

test('repeated isolation does not promote a wrapper containing server buttons or squeeze the video', async t => {
  const page = await fixture(t, {
    html: `<div id="player-shell" class="player-shell" style="width:443px;height:300px">` +
      `<div id="inner-player" class="player" style="width:200px;height:112px">${video}</div>` +
      '<div id="servers"><button>Source A</button><button>Source B</button><button>Source C</button></div></div>',
  });
  const samples = await page.evaluate(() => {
    const result = [];
    for (let i = 0; i < 20; i++) {
      window.__dlScanTracks();
      const v = document.querySelector('video');
      const r = v.getBoundingClientRect();
      result.push({
        target: window.__dlIsolatedTarget?.id,
        rect: { x: r.x, y: r.y, width: r.width, height: r.height },
      });
    }
    return result;
  });
  assert.equal(new Set(samples.map(s => s.target)).size, 1, 'same media must retain one stage');
  assert.notEqual(samples[0].target, 'player-shell', 'page-level server chrome must not become the video stage');
  for (const [i, sample] of samples.entries()) assertFillsViewport(sample.rect, `cycle ${i}`);
});

test('turning video isolation off restores the original page layout', async t => {
  const page = await fixture(t, { html: `<header style="height:95px">Page header</header>${video}`, options: { isolate: false } });
  const original = await page.locator('#media').boundingBox();
  await page.evaluate(() => window.dlSetVideoIsolation(true));
  await cycles(page, 3);
  await page.evaluate(() => window.dlSetVideoIsolation(false));
  assert.deepEqual(await page.locator('#media').boundingBox(), original);
  assert.equal(await page.locator('.dl-isolated-stage').count(), 0);
});

test('a replacement video receives a new stable stage instead of retaining a detached target', async t => {
  const page = await fixture(t);
  await cycles(page, 3);
  await page.evaluate(markup => { document.querySelector('video').outerHTML = markup; }, video);
  await cycles(page, 3);
  assert.equal(await page.evaluate(() => window.__dlIsolatedTarget?.isConnected), true);
  assertFillsViewport(await page.locator('#media').boundingBox(), 'replacement media');
});
