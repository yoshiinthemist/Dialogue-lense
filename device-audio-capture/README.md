# DialogueLens Capture

A native Android experiment that records eligible **internal playback audio** into timed WAV chunks, then imports that recording into the measured DialogueLens scout. The capture APK records locally. It does not yet transcribe on the phone or connect to an autonomous translation server.

## First phone test

1. Install the test APK and open **DialogueLens Capture**.
2. Choose **YouTube** and **30 seconds · quick check**.
3. Tap **Start capture**. Grant Android's audio permission and approve its fresh sharing/capture prompt. Notification permission is optional.
4. Tap **Open YouTube**, then play an audible video. Keep the device unlocked during this first check.
5. Return after the recording stops. Check whether the app reports detected audio, then tap **Save capture ZIP**. Attach that saved ZIP to the DialogueLens conversation for the scout test.

Android uses a screen/audio sharing permission for this API. This application never creates a screen-video capture and never selects a microphone source. It captures the source app's eligible media/game audio. The **All eligible media apps** selection is broader and can include other apps playing media in the same Android profile.

The three-minute setting is the default for a longer scout input. A ten-minute setting is also available. Capture keeps running through ordinary switches to another app because a foreground service owns it; that lifecycle path still needs verification on the target phone. **Stop capture**, the notification's **Stop** action, and Android's projection controls can end a session.

### What the first result tells us

- Detected signal establishes nonzero captured samples. Listening/transcription is still required to establish that they contain the intended speech.
- Silence can mean paused/quiet playback, an app/profile mismatch, or source capture policy. The app does not invent a diagnosis.
- Some source apps or players exclude third-party capture. The phone's built-in recorder or Live Caption can have system privileges that this app does not have.
- Device capture receives audio as it plays. Getting ahead of a viewer requires a scouting pass or delayed viewing; it does not expose future unplayed audio.
- The recording's time starts at capture, not at YouTube's playhead. App switching, ads, pausing and seeking are not automatically mapped back to the original video.

## Local data and export

The app has no Internet permission. Recordings remain in its private storage until the user chooses a ZIP destination. Android backup and device transfer of recording storage are disabled.

It retains prior recordings and refuses a new session if its selected worst-case size would exceed the 256 MiB cumulative capture limit, or if free space is insufficient. This first UI exports the latest session only: **save each test ZIP before starting another test**. A new-start failure preserves the prior session for export. Clearing app storage or uninstalling removes local recordings, so export anything needed first.

Each export contains `manifest.json` and finalized 30-second mono PCM16 WAV chunks, with a shorter final chunk after an early stop. The preferred rate is 16 kHz; a declared 48 kHz fallback is supported. Chunk SHA-256 hashes, sample-frame boundaries, actual signal statistics, and available monotonic audio timestamps are recorded. Fresh Android consent is required for each new session; the consent token is never saved or silently reused.

## Feed the scout

See [FORMAT.md](FORMAT.md) for the complete schema, importer controls, and the existing scout invocation.

```bash
python3 tools/import_capture.py /path/to/phone-capture.zip \
  --output-dir /path/to/new-capture-input
```

This creates `capture_16k.wav`, `source_provenance.json`, and `import_receipt.json`. Missing/corrupt chunks and all-zero PCM are rejected. Finalized partial recordings require `--allow-partial`; silence can be imported only with the explicit forensic `--allow-silence` flag. These switches do not disable integrity validation.

The existing scout accepts the resulting WAV and provenance. Its `preavailable_media` processing clock starts after the imported recording exists. A new end-to-end lead-time claim must include the actual capture, transfer and import delays as well as processing; the earlier 6:22 figure must not be reused for this capture path.

### Recognize the captured language before translating

The original measured runner forces Japanese. Device playback can contain other languages, so use the language-aware capture adapter before assigning a Japanese translation job:

```bash
python3 tools/scout_capture.py \
  --input-dir /path/to/new-capture-input \
  --runtime /path/to/verified-whisper-runtime \
  --model-manifest /path/to/small_model_manifest.json \
  --output /path/to/new-recognition-run
```

The adapter verifies the input and runtime hashes, splits around long spans of **exact digital silence**, and preserves the original capture-relative time offsets. Quiet nonzero samples are retained. Each segment uses automatic language detection, with raw recognition output and actual timings saved for review. This is an exact-silence guard, not a voice-activity detector; nonzero sound can still be music or noise.

English recognition text passes through verbatim because the target language is already English. Japanese output is marked `pending_translation`; other languages are marked `unsupported_language`. A completed recognition result is not proof of word-perfect text or video synchronization. This adapter does not install a translation API, automatically upload phone recordings, or send phone push notifications.

## Build

This directory is an independent Android project inside the DialogueLens repository. It uses Java platform APIs, AGP 8.10.1, Gradle 8.11.1, Android SDK 36, build tools 35.0.0, and Java 17-compatible source. Android 10/API 29 or newer is required.

With an installed Android SDK and JDK 17 or newer:

```bash
./gradlew :app:assembleDebug :app:lintDebug
```

Set `ANDROID_HOME` to the SDK or supply your own untracked `local.properties`. The wrapper distribution SHA-256 is pinned. The output is `app/build/outputs/apk/debug/app-debug.apk`; the debug package ID is `com.dialoguelens.capture.experiment`.

## Verification

The verification directory records the actual build, signature/manifest checks, synthetic PCM writer checks and importer tests performed for the delivered artifact. The Java writer's synthetic ZIP has also been validated by the Python importer. Device recordings and their review evidence are kept outside this source repository. Synthetic fixtures are marked and are never presented as capture or performance measurements.

```bash
python3 -m unittest discover -s tools -p 'test_import_capture.py' -v
```

The standalone JVM test in `app/src/test/java/com/dialoguelens/capture/PcmWavWriterTest.java` has a `main` entry point. Compile it with `PcmWavWriter.java` and `SignalStats.java`, then run it with Java; it does not require an Android emulator or JUnit.

Further device checks cover permission cancellation/denial, notification Stop, rotation and interruption. Each needs its own observed result; this build receipt does not claim those lifecycle checks passed.

Language-routing and exact-silence regression checks can be run with:

```bash
python3 -m unittest discover -s tools -p 'test_scout_capture.py' -v
```

## Android references

- [Playback capture requirements and source policy](https://developer.android.com/media/platform/av-capture)
- [MediaProjection service startup order](https://developer.android.com/reference/android/media/projection/MediaProjectionManager)
- [Projection lifecycle and revocation](https://developer.android.com/media/grow/media-projection)
- [AudioRecord timestamps](https://developer.android.com/reference/android/media/AudioRecord)
- [Foreground notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission)
