# Device capture experiment contract

This standalone Android experiment captures internal playback audio into local PCM WAV chunks. It feeds the existing scout through an explicit capture ZIP import. It does not yet perform transcription on the phone, obtain future audio, or synchronize captions to an external player's media clock.

## Build and ownership

- Self-contained Gradle build under `device-audio-capture/`; Android Java sources in `app/src/main/java/com/dialoguelens/capture/`.
- Package/namespace/application ID `com.dialoguelens.capture`; min API 29, compile/target API 36; AGP 8.10.1, Gradle 8.11.1, Java 17.
- Native platform APIs only. No Internet, camera, storage-wide, accessibility, or overlay permission. `RECORD_AUDIO` is required by Android playback capture; the microphone is never selected.
- Core agent owns `CaptureService.java`, `CaptureStore.java`, `PcmWavWriter.java`, and any core-only helper classes/tests.
- UI agent owns `MainActivity.java`, `AndroidManifest.xml`, and resources.
- Import agent owns `tools/`, importer tests, and `FORMAT.md`.
- Parent owns Gradle config, build/bootstrap, top-level README, final verification and packaging.

## Java boundary

`CaptureService` exposes `ACTION_START`, `ACTION_STOP`, and extras `EXTRA_RESULT_CODE`, `EXTRA_RESULT_DATA`, `EXTRA_DURATION_SECONDS`, `EXTRA_SOURCE_PACKAGE`. Source package is `com.google.android.youtube`, `com.android.chrome`, or empty for all eligible media apps. Duration is 30, 180, or 600 seconds, with 180 the default. Public static `boolean isRunning()` is only an in-process observation, not durable proof.

`CaptureStore` exposes static `JSONObject readStatus(Context)`, static `File latestSessionDir(Context)`, static `void exportLatest(Context, OutputStream)` throwing IOException, and static `void recoverInterruptedSession(Context)` to mark a stale capture as interrupted when no service is running. Export is permitted only after the session ends and includes `manifest.json` plus finalized chunk WAV files. All files remain local until the user saves/shares them. Store methods must not accidentally replace or discard a completed prior session on cancelled consent.

UI starts the service only from a visible user action after RECORD_AUDIO and a fresh MediaProjection consent result. Service calls startForeground before getMediaProjection. Stop/revocation closes finalized chunks and releases resources. No persisted consent Intent; no automatic restart. Include an ongoing notification and Stop action. POST_NOTIFICATIONS denial does not deny capture.

## Export schema

`manifest.json` has these required fields:

```json
{
  "schema": "dialoguelens.device-audio-capture.v1",
  "session_id": "UUID",
  "source_type": "android_playback_capture",
  "source_package": "com.google.android.youtube",
  "status": "completed",
  "end_reason": "duration_reached",
  "sample_rate": 16000,
  "channels": 1,
  "sample_format": "pcm_s16le",
  "frame_count": 2880000,
  "target_duration_s": 180,
  "start_request_monotonic_ns": 0,
  "media_timeline": {"kind": "capture_relative_unanchored"},
  "chunks": [
    {"sequence": 0, "file": "chunk-000.wav", "first_frame": 0,
     "frame_count": 480000, "sha256": "64 lowercase hex characters",
     "peak_abs": 1234, "rms_normalized": 0.01}
  ]
}
```

Real values replace the illustrative numbers. Chunks are 30 seconds, with a shorter final chunk. `frame_count` is mono sample frames, never bytes. Use exact returned AudioRecord read counts; native AudioRecord 16 kHz is preferred, 48 kHz mono is a declared fallback. Hash covers the complete WAV. Optional `audio_timestamps` array contains observed `frame_position`, `nano_time`, and `timebase: "MONOTONIC"`; it never asserts correspondence to YouTube position. Chunk file names contain no directories. Valid terminal states: `completed`, `stopped`, `error`, `interrupted`. Live state: `capturing`.

`readStatus` additionally returns user-facing `message` and may expose current `frame_count`, `elapsed_s`, `peak_abs`, `rms_normalized`, and `audio_detected` for the signal display. Distinguish no signal from a diagnosed source block. Preserve silent chunks as evidence but do not label them successful speech. Bound memory and disk by the selected duration. Foreground-service survival, source compatibility, and synchronization require real device testing.

## Import contract

Importer validates ZIP paths/size/schema, status, all hashes, WAV formats, sequence/contiguous frame ranges, and totals before producing a single PCM WAV and provenance for the existing scout. No overwrite by default. Reject missing or corrupt chunks. Reject all-zero capture by default; permit forensic import only with an explicit flag. 48 kHz fallback must be explicitly resampled to 16 kHz using ffmpeg, retaining original hashes and source counts in provenance. Original media timeline stays unanchored. Synthetic tests must be labeled synthetic and never counted as device capture success.
