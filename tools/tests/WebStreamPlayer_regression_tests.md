# WebStreamPlayer audio and isolation regression tests

These checks execute the JavaScript extracted directly from `WebStreamPlayer.kt`.
They contain neutral, local fixtures and do not access external video sites.

## Executable logic tests

```sh
node --test tools/tests/web_stream_hook.test.cjs
```

Requires Node.js, with no third-party packages. The DOM double models media properties,
queued `volumechange` events, element replacement, and controlled input rectangles.
It does not render CSS, run Android WebView, or verify sound from a device speaker.

The 11 cases cover zero-volume unmute, new documents, late media, explicit mute across
Play/Pause, saved mute and repeated hook injection, site volume changes, replacement
media, Scout silence, separate Viewer/Scout policy, stable stage selection after
geometry changes, and isolation cleanup/replacement.

## Browser layout tests

```sh
node --test tools/tests/web_stream_hook.browser.test.cjs
```

Requires the `playwright` Node package and a working Chromium installation.
Set `CHROMIUM_EXECUTABLE` if Chromium is installed at a nonstandard path, or use
Playwright's installed browser. These 13 scenarios use real browser media properties
and CSS layout, including viewport bounds and a player beside server-selection buttons.
They still do not verify native Android lifecycle or device audio output.

## Compare against an older hook

Set `DL_WEBSTREAM_SOURCE` to a Kotlin file containing the earlier hook. For example:

```sh
git show ec38b03c4641a499c8792033a0406c73b8721ea1:app/src/main/java/com/example/ui/player/WebStreamPlayer.kt > /tmp/dialoguelens-webstream-before.kt
DL_WEBSTREAM_SOURCE=/tmp/dialoguelens-webstream-before.kt node --test tools/tests/web_stream_hook.test.cjs
```

## Verification on December 22, 2026

- Patched hook: **11 logic tests passed**.
- Original `ec38b03` hook: **2 passed, 9 failed**, including failure to restore
  zero volume and promotion of a media wrapper to a parent containing page controls.
- Browser test file: JavaScript syntax check passed, but **browser scenarios were not run**.
  The available Chromium launcher lacked its browser binary. A normal Playwright
  browser download returned HTTP 403, so no browser or on-device success is claimed.
- `git diff --check` passed.

Before shipping, run the browser suite and verify audible playback, hardware-volume
control, navigation, pause/resume, and stable sizing in the current Android build.
