#!/usr/bin/env python3
"""Validate a local Android capture ZIP and prepare an existing scout input.

Only the standard library is needed for 16 kHz input. A local ffmpeg executable
is required for the declared 48 kHz fallback. This does not verify that an export
actually came from a phone, identify speech, or establish a player's media clock.
"""
from __future__ import annotations

import argparse
from array import array
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import time
import uuid
import wave
import zipfile
import zlib


CAPTURE_SCHEMA = "dialoguelens.device-audio-capture.v1"
IMPORTER_VERSION = "dialoguelens-capture-import-v1"
MAX_DURATION_SECONDS = 600
CHUNK_SECONDS = 30
MAX_ARCHIVE_BYTES = 100 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 100 * 1024 * 1024
MAX_MANIFEST_BYTES = 1024 * 1024
MAX_WAV_OVERHEAD_BYTES = 64 * 1024
MAX_CHUNK_BYTES = CHUNK_SECONDS * 48000 * 2 + MAX_WAV_OVERHEAD_BYTES
MAX_ZIP_ENTRIES = 1 + MAX_DURATION_SECONDS // CHUNK_SECONDS
MAX_AUDIO_TIMESTAMPS = 2001
TERMINAL_STATUSES = {"completed", "stopped", "error", "interrupted"}
REQUIRED_MANIFEST_FIELDS = {
    "schema", "session_id", "source_type", "source_package", "status", "end_reason",
    "sample_rate", "channels", "sample_format", "frame_count", "target_duration_s",
    "start_request_monotonic_ns", "media_timeline", "chunks",
}
REQUIRED_CHUNK_FIELDS = {
    "sequence", "file", "first_frame", "frame_count", "sha256", "peak_abs", "rms_normalized",
}
SAFE_FILENAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,119}\Z", re.ASCII)
SHA256 = re.compile(r"[0-9a-f]{64}\Z", re.ASCII)


class CaptureImportError(ValueError):
    """A rejected input or unavailable local conversion, with a stable error code."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def require(condition: bool, code: str, message: str) -> None:
    if not condition:
        raise CaptureImportError(code, message)


def integer(value, name: str, minimum: int = 0, maximum: int = 2**63 - 1) -> int:
    require(type(value) is int and minimum <= value <= maximum,
            "schema", f"{name} must be an integer in [{minimum}, {maximum}].")
    return value


def normalized_rms(value, name: str) -> float:
    require(type(value) in (int, float) and 0 <= value <= 1 and math.isfinite(value),
            "schema", f"{name} must be a finite number in [0, 1].")
    return float(value)


def sha256_file(stream) -> str:
    digest = hashlib.sha256()
    stream.seek(0)
    while block := stream.read(1024 * 1024):
        digest.update(block)
    stream.seek(0)
    return digest.hexdigest()


def file_hash(path: Path) -> str:
    with path.open("rb") as stream:
        return sha256_file(stream)


def strict_json(data: bytes) -> dict:
    def unique_keys(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "schema", "Duplicate JSON object keys are not permitted.")
            result[key] = value
        return result

    def reject_constant(_value):
        raise CaptureImportError("schema", "Nonfinite JSON numbers are not permitted.")

    try:
        value = json.loads(data.decode("utf-8"), object_pairs_hook=unique_keys,
                           parse_constant=reject_constant)
    except CaptureImportError:
        raise
    except (UnicodeError, ValueError, RecursionError) as error:
        raise CaptureImportError("schema", "manifest.json must contain bounded, valid UTF-8 JSON.") from error
    require(type(value) is dict, "schema", "manifest.json must contain an object.")
    return value


def check_zip_directory(stream, archive_bytes: int) -> None:
    """Bound central-directory allocation before zipfile constructs ZipInfo objects.

    ZIP64, split archives and appended/prepended payloads are unnecessary for a
    <=100 MiB, <=21-entry phone export, and are deliberately unsupported.
    """
    require(22 <= archive_bytes <= MAX_ARCHIVE_BYTES, "zip_size",
            "Capture ZIP must be nonempty and at most 100 MiB.")
    stream.seek(0)
    require(stream.read(4) == b"PK\x03\x04", "zip_structure", "Expected a plain capture ZIP.")
    tail_size = min(archive_bytes, 65535 + 22)
    stream.seek(archive_bytes - tail_size)
    tail = stream.read(tail_size)
    offset = tail.rfind(b"PK\x05\x06")
    require(offset >= 0 and offset + 22 <= len(tail), "zip_structure",
            "ZIP end-of-central-directory record is missing.")
    (_signature, disk, directory_disk, disk_count, total_count, directory_size,
     directory_offset, comment_size) = struct.unpack_from("<4s4H2IH", tail, offset)
    require(offset + 22 + comment_size == len(tail), "zip_structure",
            "ZIP has an invalid final record or trailing payload.")
    require(disk == directory_disk == 0 and disk_count == total_count,
            "zip_structure", "Split ZIP archives are not supported.")
    require(1 <= total_count <= MAX_ZIP_ENTRIES, "zip_limits",
            "Capture ZIP must contain at most 21 entries.")
    eocd_offset = archive_bytes - tail_size + offset
    require(directory_offset + directory_size == eocd_offset and directory_offset >= 30,
            "zip_structure", "ZIP central directory is out of bounds; ZIP64 is unsupported.")
    # Every central-directory entry occupies at least 46 bytes. This also bounds
    # malformed metadata that could contradict the EOCD count before allocation.
    require(46 * total_count <= directory_size <= MAX_MANIFEST_BYTES,
            "zip_limits", "ZIP central directory exceeds the bounded export format.")
    stream.seek(directory_offset)
    central = stream.read(directory_size)
    cursor = 0
    for _ in range(total_count):
        require(cursor + 46 <= len(central) and central[cursor:cursor + 4] == b"PK\x01\x02",
                "zip_structure", "Malformed ZIP central-directory entry.")
        name_size, extra_size, entry_comment_size = struct.unpack_from("<HHH", central, cursor + 28)
        cursor += 46 + name_size + extra_size + entry_comment_size
        require(cursor <= len(central), "zip_structure", "Truncated ZIP central-directory entry.")
    require(cursor == len(central), "zip_structure", "ZIP entry count does not match its directory.")
    stream.seek(0)


def index_zip(archive: zipfile.ZipFile) -> dict[str, zipfile.ZipInfo]:
    entries = archive.infolist()
    require(1 <= len(entries) <= MAX_ZIP_ENTRIES, "zip_limits", "Too many ZIP entries.")
    result = {}
    seen_folded = set()
    total = 0
    for entry in entries:
        name = entry.filename
        require(entry.orig_filename == name and SAFE_FILENAME.fullmatch(name) is not None,
                "zip_path", "ZIP entries must be simple file names without paths or special characters.")
        require(name.casefold() not in seen_folded, "zip_duplicate", "Duplicate ZIP file names are not permitted.")
        seen_folded.add(name.casefold())
        mode = entry.external_attr >> 16
        require(not entry.is_dir() and not (entry.external_attr & 0x10)
                and stat.S_IFMT(mode) in (0, stat.S_IFREG),
                "zip_type", "ZIP entries must be regular files; links and directories are forbidden.")
        require(not entry.flag_bits & 1, "zip_encryption", "Encrypted capture ZIPs are not supported.")
        require(entry.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
                "zip_compression", "Only stored or DEFLATE capture entries are supported.")
        limit = MAX_MANIFEST_BYTES if name == "manifest.json" else MAX_CHUNK_BYTES
        require(0 < entry.file_size <= limit and 0 <= entry.compress_size <= MAX_ARCHIVE_BYTES,
                "zip_limits", "A ZIP entry exceeds its bounded uncompressed size.")
        total += entry.file_size
        require(total <= MAX_UNCOMPRESSED_BYTES, "zip_limits", "ZIP exceeds 100 MiB uncompressed.")
        result[name] = entry
    require("manifest.json" in result, "manifest_missing", "Capture ZIP has no manifest.json.")
    return result


def read_entry(archive: zipfile.ZipFile, entry: zipfile.ZipInfo) -> bytes:
    """Stream to a hard limit, and reach EOF so zipfile checks the entry CRC."""
    parts = []
    count = 0
    with archive.open(entry, "r") as stream:
        while block := stream.read(min(65536, entry.file_size + 1 - count)):
            count += len(block)
            require(count <= entry.file_size, "zip_limits", "ZIP entry expanded past its declared size.")
            parts.append(block)
    require(count == entry.file_size, "zip_corrupt", "ZIP entry is truncated.")
    return b"".join(parts)


def validate_manifest(manifest: dict, entries: dict, allow_partial: bool) -> None:
    require(REQUIRED_MANIFEST_FIELDS <= manifest.keys(), "schema", "Capture manifest is missing required fields.")
    require(manifest["schema"] == CAPTURE_SCHEMA, "schema", "Unsupported capture schema.")
    require(manifest["source_type"] == "android_playback_capture", "schema", "Unexpected capture source_type.")
    require(manifest["source_package"] in ("", "com.google.android.youtube", "com.android.chrome"),
            "schema", "source_package must be a supported playback-capture selection.")
    try:
        session_id = uuid.UUID(manifest["session_id"]) if type(manifest["session_id"]) is str else None
    except (ValueError, AttributeError):
        session_id = None
    require(session_id is not None and str(session_id) == manifest["session_id"],
            "schema", "session_id must be a canonical UUID.")
    status = manifest["status"]
    require(type(status) is str and status in TERMINAL_STATUSES, "not_terminal",
            "Only finalized completed, stopped, error or interrupted sessions can be imported.")
    require(status == "completed" or allow_partial, "partial_capture",
            "Partial capture: use --allow-partial to import finalized stopped/error/interrupted evidence.")
    reason = manifest["end_reason"]
    require(type(reason) is str and 0 < len(reason) <= 128
            and all(character.isprintable() for character in reason),
            "schema", "end_reason must be a nonempty printable string of at most 128 characters.")
    rate = integer(manifest["sample_rate"], "sample_rate")
    require(rate in (16000, 48000), "audio_format", "Only 16 kHz or 48 kHz captures are supported.")
    require(type(manifest["channels"]) is int and manifest["channels"] == 1
            and manifest["sample_format"] == "pcm_s16le", "audio_format", "Capture must be mono PCM16 little endian.")
    target = integer(manifest["target_duration_s"], "target_duration_s", 1, MAX_DURATION_SECONDS)
    require(target in (30, 180, 600), "schema", "target_duration_s must be 30, 180 or 600.")
    frames = integer(manifest["frame_count"], "frame_count", 1, rate * MAX_DURATION_SECONDS)
    require(frames <= rate * target, "duration_overrun", "Capture exceeds its selected target duration.")
    if status == "completed":
        require(reason == "duration_reached" and frames == rate * target, "incomplete_completed",
                "A completed capture must contain exactly the selected duration and end with duration_reached.")
    integer(manifest["start_request_monotonic_ns"], "start_request_monotonic_ns")
    require(manifest["media_timeline"] == {"kind": "capture_relative_unanchored"},
            "timeline", "Capture must declare capture_relative_unanchored with no external media alignment.")
    chunks = manifest["chunks"]
    require(type(chunks) is list and 1 <= len(chunks) <= MAX_ZIP_ENTRIES - 1,
            "no_chunks", "Capture needs 1 to 20 finalized chunks.")
    cursor = 0
    names = set()
    for sequence, chunk in enumerate(chunks):
        require(type(chunk) is dict and REQUIRED_CHUNK_FIELDS <= chunk.keys(),
                "schema", "Each chunk must include all required metadata fields.")
        require(integer(chunk["sequence"], "chunk.sequence") == sequence, "sequence",
                "Chunk sequences must start at zero and be contiguous in manifest order.")
        require(integer(chunk["first_frame"], "chunk.first_frame") == cursor, "frame_gap",
                "Chunk frame ranges must be contiguous, with no gaps or overlap.")
        count = integer(chunk["frame_count"], "chunk.frame_count", 1, rate * CHUNK_SECONDS)
        require(sequence == len(chunks) - 1 or count == rate * CHUNK_SECONDS,
                "chunk_length", "Only the final chunk may be shorter than 30 seconds.")
        name = chunk["file"]
        require(type(name) is str and SAFE_FILENAME.fullmatch(name) is not None
                and name.endswith(".wav") and name not in names,
                "zip_path", "Each chunk must reference a unique local .wav file name.")
        require(name in entries, "chunk_missing", "A manifest-listed WAV chunk is missing from the ZIP.")
        names.add(name)
        require(type(chunk["sha256"]) is str and SHA256.fullmatch(chunk["sha256"]) is not None,
                "schema", "Chunk SHA256 values must be lowercase 64-digit hex strings.")
        integer(chunk["peak_abs"], "chunk.peak_abs", 0, 32768)
        normalized_rms(chunk["rms_normalized"], "chunk.rms_normalized")
        cursor += count
    require(cursor == frames, "frame_total", "Chunk frame total does not match manifest.frame_count.")
    require(set(entries) == names | {"manifest.json"}, "zip_extra", "Capture ZIP contains unlisted files.")
    validate_optional_metadata(manifest)


def validate_optional_metadata(manifest: dict) -> None:
    request = manifest["start_request_monotonic_ns"]
    recording = manifest.get("recording_start_monotonic_ns")
    ended = manifest.get("ended_monotonic_ns")
    for name in ("recording_start_monotonic_ns", "ended_monotonic_ns"):
        if name in manifest:
            integer(manifest[name], name)
            require(manifest[name] >= request, "timing", "Capture monotonic observations precede the start request.")
    if recording is not None and ended is not None:
        require(ended >= recording, "timing", "Capture ended before its recorded start.")
    for name in ("synthetic_fixture", "synthetic_test_fixture", "sample_rate_fallback_used", "audio_detected"):
        if name in manifest:
            require(type(manifest[name]) is bool, "schema", f"{name} must be a boolean.")
    if "sample_rate_preferred" in manifest:
        require(type(manifest["sample_rate_preferred"]) is int and manifest["sample_rate_preferred"] == 16000,
                "schema", "sample_rate_preferred must be 16000.")
    if "sample_rate_fallback_used" in manifest:
        require(manifest["sample_rate_fallback_used"] == (manifest["sample_rate"] == 48000),
                "schema", "Fallback flag contradicts the captured sample rate.")
    if "peak_abs" in manifest:
        integer(manifest["peak_abs"], "peak_abs", 0, 32768)
    if "rms_normalized" in manifest:
        normalized_rms(manifest["rms_normalized"], "rms_normalized")
    if "wall_started_at_utc" in manifest:
        value = manifest["wall_started_at_utc"]
        require(type(value) is str and 0 < len(value) <= 64, "schema", "Invalid wall_started_at_utc.")
        try:
            stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
            require(stamp.utcoffset() is not None and stamp.utcoffset().total_seconds() == 0,
                    "schema", "wall_started_at_utc must use UTC.")
        except ValueError as error:
            raise CaptureImportError("schema", "Invalid wall_started_at_utc.") from error
    timestamps = manifest.get("audio_timestamps", [])
    require(type(timestamps) is list and len(timestamps) <= MAX_AUDIO_TIMESTAMPS,
            "schema", "audio_timestamps must be a bounded array of observations.")
    previous_frame = previous_time = -1
    for item in timestamps:
        require(type(item) is dict and {"frame_position", "nano_time", "timebase"} <= item.keys()
                and item["timebase"] == "MONOTONIC", "schema", "Invalid audio timestamp observation.")
        frame = integer(item["frame_position"], "audio_timestamp.frame_position")
        observed = integer(item["nano_time"], "audio_timestamp.nano_time")
        require(frame >= previous_frame and observed >= previous_time,
                "timing", "Audio timestamp observations must be ordered in their MONOTONIC clock.")
        previous_frame, previous_time = frame, observed


def parse_pcm_wav(data: bytes, sample_rate: int, expected_frames: int | None = None) -> bytes:
    """Require a finalized RIFF PCM WAV, checking lengths that wave alone ignores."""
    require(len(data) >= 44 and data[:4] == b"RIFF" and data[8:12] == b"WAVE",
            "wav_format", "Chunk is not a PCM RIFF/WAVE file.")
    require(struct.unpack_from("<I", data, 4)[0] + 8 == len(data), "wav_finalization",
            "WAV RIFF length is not finalized or contains trailing/truncated bytes.")
    cursor = 12
    format_seen = False
    pcm = None
    while cursor < len(data):
        require(cursor + 8 <= len(data), "wav_corrupt", "Truncated WAV chunk header.")
        kind, size = struct.unpack_from("<4sI", data, cursor)
        start = cursor + 8
        end = start + size
        cursor = end + (size & 1)
        require(cursor <= len(data), "wav_corrupt", "WAV chunk length exceeds the finalized file.")
        if kind == b"fmt ":
            require(not format_seen and pcm is None and size in (16, 18),
                    "wav_format", "Expected exactly one standard PCM fmt chunk before the audio data.")
            fmt, channels, rate, byte_rate, block_align, bits = struct.unpack_from("<HHIIHH", data, start)
            require((fmt, channels, rate, byte_rate, block_align, bits)
                    == (1, 1, sample_rate, sample_rate * 2, 2, 16),
                    "wav_format", "WAV format disagrees with declared mono PCM16 capture rate.")
            require(size == 16 or data[start + 16:start + 18] == b"\x00\x00",
                    "wav_format", "PCM WAV must not contain a nonempty format extension.")
            format_seen = True
        elif kind == b"data":
            require(format_seen and pcm is None and size > 0 and size % 2 == 0,
                    "wav_format", "Expected one nonempty, frame-aligned PCM data chunk.")
            if expected_frames is not None:
                require(size == expected_frames * 2, "wav_frames", "WAV data frame count disagrees with its manifest.")
            pcm = data[start:end]
    require(format_seen and pcm is not None, "wav_format", "WAV is missing PCM format or data.")
    require(len(data) - len(pcm) <= MAX_WAV_OVERHEAD_BYTES,
            "wav_limits", "WAV contains excessive nonaudio metadata.")
    return pcm


def signal_stats(pcm: bytes) -> tuple[int, int, float]:
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    peak = max(-min(samples), max(samples))
    sum_squares = sum(value * value for value in samples)
    return peak, sum_squares, math.sqrt(sum_squares / len(samples)) / 32768


def check_signal_metadata(metadata: dict, peak: int, rms: float) -> None:
    if "peak_abs" in metadata:
        require(metadata["peak_abs"] == peak, "signal_metadata", "Reported peak does not match captured PCM.")
    if "rms_normalized" in metadata:
        require(math.isclose(metadata["rms_normalized"], rms, rel_tol=1e-6, abs_tol=1e-10),
                "signal_metadata", "Reported RMS does not match captured PCM.")


def resample(source: Path, destination: Path) -> dict:
    executable = shutil.which("ffmpeg")
    require(executable is not None, "ffmpeg_missing", "48 kHz capture requires a local ffmpeg executable on PATH.")
    arguments = ["-hide_banner", "-nostdin", "-loglevel", "error", "-n", "-i", str(source),
                 "-map", "0:a:0", "-vn", "-sn", "-dn", "-ac", "1", "-ar", "16000",
                 "-af", "aresample=16000:resampler=swr:dither_method=none", "-c:a", "pcm_s16le",
                 "-map_metadata", "-1", "-fflags", "+bitexact", "-flags:a", "+bitexact",
                 "-f", "wav", str(destination)]
    started = time.monotonic()
    try:
        version = subprocess.run([executable, "-version"], check=True, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, timeout=5).stdout.decode("utf-8", "replace").splitlines()[0][:240]
        subprocess.run([executable, *arguments], check=True, stdout=subprocess.DEVNULL,
                       stderr=subprocess.PIPE, timeout=60)
    except (subprocess.SubprocessError, OSError, IndexError) as error:
        raise CaptureImportError("resample_failed", "Local ffmpeg could not finish the 48-to-16 kHz conversion.") from error
    recorded_arguments = list(arguments)
    recorded_arguments[recorded_arguments.index(str(source))] = "<validated_source_48k.wav>"
    recorded_arguments[-1] = "<capture_16k.wav>"
    return {"method": "ffmpeg_libswresample", "resampled": True, "ffmpeg_version": version,
            "arguments_with_path_placeholders": recorded_arguments,
            "elapsed_seconds": time.monotonic() - started}


def write_json(path: Path, value: dict) -> None:
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, ensure_ascii=False, allow_nan=False)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())


def import_capture(capture_zip: Path | str, output_dir: Path | str, *,
                   allow_partial: bool = False, allow_silence: bool = False) -> dict:
    """Return a metadata-only receipt. Invalid input never publishes an output directory."""
    started_ns = time.monotonic_ns()
    capture_zip = Path(capture_zip).expanduser().absolute()
    output_dir = Path(output_dir).expanduser().absolute()
    require(not os.path.lexists(output_dir), "output_exists", "Output already exists; choose a new output directory.")
    with tempfile.TemporaryDirectory(prefix="dialoguelens-capture-import-") as work_name:
        work = Path(work_name)
        original_wav = work / "validated_source.wav"
        output_wav = work / "capture_16k.wav"
        with capture_zip.open("rb") as stream:
            metadata = os.fstat(stream.fileno())
            require(stat.S_ISREG(metadata.st_mode), "zip_type", "Capture ZIP must be a regular local file.")
            check_zip_directory(stream, metadata.st_size)
            archive_hash = sha256_file(stream)
            try:
                with zipfile.ZipFile(stream, "r") as archive:
                    entries = index_zip(archive)
                    manifest_bytes = read_entry(archive, entries["manifest.json"])
                    manifest = strict_json(manifest_bytes)
                    validate_manifest(manifest, entries, allow_partial)
                    source_rate = manifest["sample_rate"]
                    source_pcm_hash = hashlib.sha256()
                    source_peak = source_energy = 0
                    with wave.open(str(original_wav), "wb") as joined:
                        joined.setnchannels(1)
                        joined.setsampwidth(2)
                        joined.setframerate(source_rate)
                        for chunk in manifest["chunks"]:
                            raw = read_entry(archive, entries[chunk["file"]])
                            require(hashlib.sha256(raw).hexdigest() == chunk["sha256"], "hash_mismatch",
                                    "A complete WAV SHA256 does not match the capture manifest.")
                            pcm = parse_pcm_wav(raw, source_rate, chunk["frame_count"])
                            peak, energy, rms = signal_stats(pcm)
                            check_signal_metadata(chunk, peak, rms)
                            source_peak = max(source_peak, peak)
                            source_energy += energy
                            source_pcm_hash.update(pcm)
                            joined.writeframesraw(pcm)
            except (zipfile.BadZipFile, NotImplementedError, RuntimeError, EOFError,
                    UnicodeError, zlib.error) as error:
                raise CaptureImportError("zip_corrupt", "Capture ZIP is corrupt or uses an unsupported structure.") from error
            require(sha256_file(stream) == archive_hash, "source_changed", "Capture ZIP changed during import.")
        source_frames = manifest["frame_count"]
        source_rms = math.sqrt(source_energy / source_frames) / 32768
        check_signal_metadata(manifest, source_peak, source_rms)
        source_all_zero = source_peak == 0
        require(not source_all_zero or allow_silence, "silent_capture",
                "Capture PCM is all zero. Use --allow-silence only to preserve forensic evidence.")
        if source_rate == 48000:
            conversion = resample(original_wav, output_wav)
        else:
            original_wav.rename(output_wav)
            conversion = {"method": "lossless_pcm_concatenation", "resampled": False, "elapsed_seconds": 0.0}
        require(0 < output_wav.stat().st_size <= MAX_DURATION_SECONDS * 16000 * 2 + MAX_WAV_OVERHEAD_BYTES,
                "output_format", "Converted WAV exceeds the bounded output format.")
        output_pcm = parse_pcm_wav(output_wav.read_bytes(), 16000)
        output_frames = len(output_pcm) // 2
        expected_frames = source_frames * 16000 / source_rate
        require(abs(output_frames - expected_frames) <= (1 if source_rate == 48000 else 0),
                "resample_frames", "Converted frame count differs from the source duration by more than one output frame.")
        output_peak, _output_energy, output_rms = signal_stats(output_pcm)
        require(output_peak > 0 or allow_silence, "silent_output",
                "Conversion produced all-zero PCM. Use --allow-silence only for forensic import.")
        output_hash = file_hash(output_wav)
        output_pcm_hash = hashlib.sha256(output_pcm).hexdigest()
        del output_pcm
        conversion.update({"input_sample_rate_hz": source_rate, "output_sample_rate_hz": 16000,
                           "input_frame_count": source_frames, "output_frame_count": output_frames,
                           "rounding_difference_output_frames": output_frames - expected_frames})
        partial = manifest["status"] != "completed"
        forensic = source_all_zero or output_peak == 0
        synthetic = manifest.get("synthetic_fixture", False) or manifest.get("synthetic_test_fixture", False)
        warnings = []
        if partial:
            warnings.append("Partial terminal capture; only its finalized contiguous audio was imported.")
        if forensic:
            warnings.append("All-zero PCM accepted for forensic inspection; it is not speech or source-access success evidence.")
        if synthetic:
            warnings.append("Explicitly synthetic fixture; it is not evidence of a successful phone capture.")
        audio_format = {"channels": 1, "sample_rate_hz": 16000, "sample_width_bytes": 2,
                        "frame_count": output_frames, "duration_seconds": output_frames / 16000}
        capture = {key: manifest[key] for key in REQUIRED_MANIFEST_FIELDS if key != "chunks"}
        capture["chunks"] = [{key: chunk[key] for key in sorted(REQUIRED_CHUNK_FIELDS)} for chunk in manifest["chunks"]]
        for name in ("recording_start_monotonic_ns", "ended_monotonic_ns", "wall_started_at_utc",
                     "sample_rate_preferred", "sample_rate_fallback_used", "audio_detected"):
            if name in manifest:
                capture[name] = manifest[name]
        capture["audio_timestamps"] = [
            {key: item[key] for key in ("frame_position", "nano_time", "timebase")}
            for item in manifest.get("audio_timestamps", [])
        ]
        capture.update({"pcm_sha256": source_pcm_hash.hexdigest(), "duration_seconds": source_frames / source_rate,
                        "measured_peak_abs": source_peak, "measured_rms_normalized": source_rms})
        ended = manifest.get("ended_monotonic_ns")
        recording = manifest.get("recording_start_monotonic_ns")
        audio_ready_ns = time.monotonic_ns()
        provenance = {
            "schema": "dialoguelens-device-capture-provenance-v1",
            "source_type": "android_playback_capture", "source_package": manifest["source_package"],
            "source_acquisition_mode": "local_android_playback_capture_export",
            "source_origin_verified": False, "synthetic_fixture": synthetic,
            "evidence_scope": "synthetic_format_fixture" if synthetic else "validated_export_only",
            "capture_complete": not partial, "forensic_silence_override": forensic,
            "source_archive_sha256": archive_hash, "source_archive_size_bytes": metadata.st_size,
            "capture_manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
            "media_timeline": {"kind": "capture_relative_unanchored"},
            "source_media_offset_s": None, "external_player_clock_verified": False,
            "capture_relative_start_s": 0.0, "capture_relative_end_s_exclusive": source_frames / source_rate,
            "audio_path": str(output_dir / "capture_16k.wav"), "audio_sha256": output_hash,
            "pcm_sha256": output_pcm_hash, "duration_s": output_frames / 16000, "audio_format": audio_format,
            "output_signal": {"peak_abs": output_peak, "rms_normalized": output_rms, "speech_verified": False},
            "capture": capture, "conversion": conversion,
            "acquisition_timing": {
                "capture_clock_domain": "android_device_monotonic", "capture_clock_aligned_to_host": False,
                "request_to_end_seconds": None if ended is None else (ended - manifest["start_request_monotonic_ns"]) / 1e9,
                "recording_to_end_seconds": None if ended is None or recording is None else (ended - recording) / 1e9,
                "export_and_transfer_seconds": None,
                "collection_elapsed_inferred_from_pcm_duration": False,
                "source_acquisition_in_processing_clock": False, "end_to_end_readiness_measured": False,
            },
            "import": {"version": IMPORTER_VERSION, "code_sha256": file_hash(Path(__file__).resolve()),
                       "imported_at_utc": datetime.now(timezone.utc).isoformat(),
                       "host_import_started_monotonic_ns": started_ns,
                       "validated_audio_ready_at_host_monotonic_ns": audio_ready_ns,
                       "validation_and_conversion_seconds": (audio_ready_ns - started_ns) / 1e9,
                       "allow_partial_requested": allow_partial, "allow_silence_requested": allow_silence},
            "published_captions_or_cached_translations_read": False, "asr_performed": False,
            "translation_performed": False,
            "benchmark_input_availability": "The whole imported WAV exists before the scout starts. Its processing clock excludes phone collection, export, transfer and import.",
            "later_readiness_measurement_requires": [
                "Actual source collection and export/transfer intervals, including waits and failed attempts.",
                "Import and scout processing intervals on a deliberately related end-to-end clock.",
                "Independent external-player media alignment before claiming synchronized captions or a playback lead.",
            ],
            "warnings": warnings,
        }
        receipt = {
            "schema": "dialoguelens-capture-import-receipt-v1", "status": "imported",
            "session_id": manifest["session_id"], "capture_status": manifest["status"],
            "capture_complete": not partial, "synthetic_fixture": synthetic,
            "evidence_scope": provenance["evidence_scope"], "forensic_silence_override": forensic,
            "source_archive_sha256": archive_hash, "source_sample_rate_hz": source_rate,
            "source_frame_count": source_frames, "chunk_count": len(manifest["chunks"]),
            "output_sample_rate_hz": 16000, "output_frame_count": output_frames,
            "duration_seconds": output_frames / 16000, "audio_sha256": output_hash,
            "audio_file": "capture_16k.wav", "provenance_file": "source_provenance.json",
            "media_timeline": {"kind": "capture_relative_unanchored"}, "warnings": warnings,
        }
        write_json(work / "source_provenance.json", provenance)
        write_json(work / "import_receipt.json", receipt)
        # Claim the destination only after every validation/conversion succeeds.
        # mkdir is exclusive even if another importer races this final step.
        output_dir.parent.mkdir(parents=True, exist_ok=True)
        try:
            output_dir.mkdir(mode=0o700)
        except FileExistsError as error:
            raise CaptureImportError("output_exists", "Output already exists; choose a new output directory.") from error
        published = []
        try:
            for name in ("capture_16k.wav", "source_provenance.json", "import_receipt.json"):
                destination = output_dir / name
                with (work / name).open("rb") as source, destination.open("xb") as sink:
                    published.append(destination)
                    shutil.copyfileobj(source, sink, length=1024 * 1024)
                    sink.flush()
                    os.fsync(sink.fileno())
                destination.chmod(0o600)
        except BaseException:
            for path in published:
                path.unlink(missing_ok=True)
            output_dir.rmdir()
            raise
        return receipt


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture_zip", type=Path, metavar="CAPTURE.zip")
    parser.add_argument("--output-dir", type=Path, required=True, metavar="NEWPATH")
    parser.add_argument("--allow-partial", action="store_true",
                        help="explicitly import finalized stopped/error/interrupted evidence")
    parser.add_argument("--allow-silence", action="store_true",
                        help="allow all-zero PCM for forensic inspection, never as capture-success evidence")
    args = parser.parse_args(argv)
    try:
        receipt = import_capture(args.capture_zip, args.output_dir,
                                 allow_partial=args.allow_partial, allow_silence=args.allow_silence)
    except (CaptureImportError, OSError) as error:
        print(json.dumps({"status": "error", "code": getattr(error, "code", "io_error"),
                          "message": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2
    print(json.dumps(receipt, indent=2, ensure_ascii=False, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
