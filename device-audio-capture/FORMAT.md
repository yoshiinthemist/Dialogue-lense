# Capture ZIP → scout input

This is a local import boundary for the existing scout experiment. It validates a
finished export and produces a WAV that the scout already accepts. Importing does
not prove that a phone captured a supported source, that the audio contains speech,
or that captions match an external player's position.

## Export from the phone

Start a capture from the app after choosing its duration and source selection.
Grant the requested recording and screen-capture consent. End the capture before
using Export. Save or transfer the ZIP explicitly; the app does not upload it.

The ZIP contains `manifest.json` and the finalized WAV chunks listed in that
manifest. The exact required manifest schema is in [CAPTURE_CONTRACT.md](CAPTURE_CONTRACT.md).
Frames mean mono sample frames, not bytes. Files contain signed 16-bit little-endian
PCM at either 16,000 Hz or the declared 48,000 Hz fallback. Each nonfinal chunk is
30 seconds; the last may be shorter. The hash covers each complete finalized WAV,
including its header. A session is completed only when it reaches exactly its
selected 30, 180 or 600 seconds of PCM.

`stopped`, `error`, and `interrupted` are partial terminal outcomes. They can retain
useful finalized audio, but their existence does not turn them into completed
captures. An interrupted session may lose its unfinished chunk. Empty sessions and
missing or damaged finalized chunks cannot be imported.

## Import

Use Python 3.10 or newer. The 16 kHz path needs only Python's standard library.
The 48 kHz path additionally needs an installed `ffmpeg` on `PATH`; the importer
does not download tools or dependencies.

From this `device-audio-capture` directory:

```bash
python3 tools/import_capture.py /path/to/capture.zip \
  --output-dir /path/to/imports/capture_001
```

The output directory must not already exist, even if empty. On success it contains:

| File | Purpose |
| --- | --- |
| `capture_16k.wav` | Concatenated, mono 16 kHz PCM16 audio for the existing scout. |
| `source_provenance.json` | Original capture metadata, hashes, source frame counts, conversion details, and clock limitations. |
| `import_receipt.json` | Compact metadata-only result, also printed as JSON on standard output. |

Input validation or conversion failure exits with code `2`, prints one JSON error
to standard error, and does not publish the output directory. No existing output
is overwritten. Temporary validation audio is removed when the process exits
normally or raises an error. The imported WAV contains the captured source audio;
the receipt and provenance contain metadata, not transcripts or source samples.

### Explicit evidence overrides

For a stopped, failed, or interrupted session with valid finalized chunks:

```bash
python3 tools/import_capture.py /path/to/partial_capture.zip \
  --output-dir /path/to/imports/partial_001 \
  --allow-partial
```

Its original status stays in provenance, `capture_complete` stays false, and the
receipt includes a partial-capture warning. `capturing` is never accepted.

All-zero PCM is rejected by default. To preserve it for investigation only:

```bash
python3 tools/import_capture.py /path/to/silent_capture.zip \
  --output-dir /path/to/imports/silent_evidence_001 \
  --allow-silence
```

Combine both flags if both conditions apply. Silence remains explicitly marked as
forensic evidence. Nonzero samples alone do not establish intelligible speech or
diagnose why a source was silent. Neither override skips integrity checks.

## What is checked

- A plain ZIP of at most 100 MiB on disk and at most 100 MiB uncompressed, with
  1–21 entries. The central-directory count and structure are bounded before
  Python allocates its ZIP entry objects. ZIP64 and split archives are unsupported.
- Only regular files with simple local names: no path traversal, absolute paths,
  backslashes, links, encryption, duplicate names, or unlisted payloads. Entries
  use stored or DEFLATE compression and are read to EOF under hard size bounds,
  including CRC validation. Highly compressible silence still remains bounded.
- A UTF-8 JSON object with the exact supported schema and every required field,
  strict numeric types, a canonical UUID, and no duplicate keys or nonfinite
  numbers. The manifest is limited to 1 MiB. Unknown optional fields are not copied
  into provenance; supported timing and signal fields are validated when present.
- A supported source selection, terminal status, capture duration of at most
  600 seconds, exactly completed targets, and an unanchored capture timeline.
- Contiguous zero-based chunk sequences, contiguous frame ranges without gaps or
  overlap, 30-second nonfinal chunks, and a sum equal to the session frame count.
- Every complete-WAV SHA256, finalized RIFF and data lengths, one PCM format/data
  pair, mono PCM16 at the declared rate, and actual data frames matching metadata.
  Non-audio WAV overhead is bounded to 64 KiB per file.
- Observed PCM peak and RMS against the recorded values, including the `-32768`
  sample edge. Reported RMS allows relative floating-point error up to `1e-6`
  or absolute error up to `1e-10`.
- A finalized, nonempty 16 kHz output with the expected frame count. A 48-to-16
  kHz conversion allows at most one output frame of rounding for a partial input
  whose frame count is not divisible by three.

For 16 kHz input, the concatenated PCM is unchanged. For 48 kHz input, a local
ffmpeg invocation explicitly resamples through libswresample, disables dithering,
and writes mono PCM16 at 16 kHz. The output is validated again. Provenance retains
the original source rate, frame counts, full-WAV hashes for every chunk, combined
source PCM hash, output hashes, actual conversion parameters, and ffmpeg version.
Original sample counts are never relabeled as 16 kHz counts.

## Use with the restored scout

The existing `parallel_scout.py` requires mono 16 kHz PCM16 WAV and reads the
provenance JSON into its run configuration. No scout source changes are needed.
Supply the actual paths for your restored runtime, model manifest, and engine:

```bash
python3 /path/to/dialoguelens_parallel_experiment/parallel_scout.py start \
  --audio /path/to/imports/capture_001/capture_16k.wav \
  --provenance /path/to/imports/capture_001/source_provenance.json \
  --output /path/to/new_runs/capture_scout_001 \
  --runtime /path/to/dialoguelens_scout_runtime_blas \
  --model-manifest /path/to/dialoguelens_scout_experiment/small_model_manifest.json \
  --engine /path/to/dialoguelens_scout_experiment/engine \
  --source-offset 0 \
  --window-seconds 180 \
  --asr-threads 6 \
  --language-workers 2 \
  --mode preavailable_media
```

Here, `--source-offset 0` means the first captured PCM frame. It does **not** mean
that YouTube, Chrome, or any other player was at media position zero. The imported
timeline remains `capture_relative_unanchored`; no player URL, source media offset,
or video alignment is fabricated. The existing runner still requires its external
translation handoffs and local ASR runtime. Import does not start that work.

### Measuring readiness honestly

The whole imported WAV already exists when a scout run starts. Its
`preavailable_media` clock excludes phone collection, exporting, transferring, and
importing. The runner's `realtime_gated_prerecorded_audio` mode only delays release
of this prerecorded audio; it does not reproduce or measure phone source capture.

The importer preserves available Android monotonic start/end observations and
AudioTimestamp samples. Those device clocks are not automatically aligned with
the host clock or the external player's clock. PCM duration is reported separately
and is never substituted for measured collection elapsed time. Export/transfer time
stays unknown unless a later experiment actually measures it.

A later end-to-end experiment must include real source collection, consent/setup
waits, failures/retries, export/transfer, import, and processing in an explicitly
related elapsed-time record. Its readiness claim also needs real player alignment
before it can say captions are synchronized or available ahead of playback. A
completed import, a processing-only scout result, or a synthetic fixture cannot
establish those outcomes.

## Focused importer verification

```bash
python3 -m unittest discover -s tools -p 'test_import_capture.py' -v
```

Tests create temporary **synthetic** waveform/ZIP fixtures with
`synthetic_fixture: true`. They check format compatibility, exact concatenation,
partial-state handling, missing/corrupt chunks, CRC/hash failures, frame gaps and
overlap, duration overruns, ZIP paths/links/size bounds, duplicate JSON fields,
silent evidence, refusal to overwrite, clock metadata, structured CLI errors, and
real local ffmpeg resampling. The resampling test is skipped if ffmpeg is absent;
the missing-ffmpeg failure path is checked separately. These are functional tests,
not phone-capture, ASR quality, speech-recognition, or performance results.
