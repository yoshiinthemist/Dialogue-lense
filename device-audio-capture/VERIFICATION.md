# Delivered capture experiment verification

- Android debug build and lint completed successfully. Lint reported zero errors and three advisory warnings (the intentionally pinned Gradle version, and conservative free-space checks).
- APK signature verification passed. The delivered APK is a debug-signed experiment.
- Package: `com.dialoguelens.capture.experiment`; Android API 29 minimum, target 36; no Internet permission.
- 28 importer tests passed, including a real local FFmpeg 48-to-16 kHz conversion on synthetic audio.
- The production Java PCM writer generated a synthetic 30-second WAV/ZIP that the Python importer accepted with 480,000 frames and an unchanged audio SHA-256.
- At the time this APK was delivered, no actual phone capture, YouTube speech, playback synchronization, or translation timing had been observed for this new input path. Subsequent device recordings and their results are reviewed separately from this build receipt.

Delivered file: `DialogueLens_Device_Audio_Capture.apk` (224197 bytes).

SHA-256: `65464bef7de2aacfd5877ff05522d614ec9127614618a2fb833ffa5fb8c87b8b`

Detailed receipts are in `verification/`. The synthetic fixture is explicitly labeled and cannot establish an on-device capture success.
