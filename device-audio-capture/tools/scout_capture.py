#!/usr/bin/env python3
"""Bounded, measured ASR for validated device captures; no translation provider.

Only exact digital-zero gaps are removed. Nonzero audio is not proof of speech.
Times remain relative to the captured WAV, never an external player's playhead.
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
import subprocess
import sys
import time
import wave

from import_capture import strict_json

RATE = 16000
MAX_FRAMES = 600 * RATE
MAX_SEGMENT_FRAMES = 180 * RATE
ZERO_GAP_FRAMES = RATE
SCHEMA = "dialoguelens-device-scout-v1"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        while block := f.read(1024 * 1024):
            h.update(block)
    return h.hexdigest()


def read_json(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), "Expected a regular JSON file: " + str(path))
    require(path.stat().st_size <= 8 * 1024 * 1024, "JSON file exceeds the 8 MiB bound")
    return strict_json(path.read_bytes())


def write_json(path, value):
    path = Path(path)
    temp = path.with_name("." + path.name + ".tmp")
    with temp.open("x", encoding="utf-8") as f:
        json.dump(value, f, ensure_ascii=False, indent=2, allow_nan=False)
        f.write("\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(temp, path)


def validate_input(folder):
    folder = Path(folder)
    audio = folder / "capture_16k.wav"
    prov_path, receipt_path = folder / "source_provenance.json", folder / "import_receipt.json"
    prov, receipt = read_json(prov_path), read_json(receipt_path)
    require(prov.get("schema") == "dialoguelens-device-capture-provenance-v1"
            and receipt.get("schema") == "dialoguelens-capture-import-receipt-v1"
            and receipt.get("status") == "imported", "Expected validated capture importer output")
    require(receipt.get("audio_file") == audio.name and receipt.get("provenance_file") == prov_path.name,
            "Importer receipt filenames do not match the fixed input files")
    require(audio.is_file() and not audio.is_symlink()
            and audio.stat().st_size <= MAX_FRAMES * 2 + 65536, "Invalid or oversized capture WAV")
    audio_hash = sha(audio)
    require(audio_hash == prov.get("audio_sha256") == receipt.get("audio_sha256"), "Input WAV hash mismatch")
    with wave.open(str(audio), "rb") as f:
        require((f.getnchannels(), f.getframerate(), f.getsampwidth(), f.getcomptype()) == (1, RATE, 2, "NONE"),
                "Input must be mono 16 kHz PCM16 WAV")
        count = f.getnframes()
        require(0 < count <= MAX_FRAMES, "Capture must be positive and at most 600 seconds")
        pcm = f.readframes(count)
    require(len(pcm) == count * 2, "Truncated input PCM")
    require(hashlib.sha256(pcm).hexdigest() == prov.get("pcm_sha256"), "Input PCM hash mismatch")
    fmt = prov.get("audio_format", {})
    require(fmt == {"channels": 1, "sample_rate_hz": RATE, "sample_width_bytes": 2,
                    "frame_count": count, "duration_seconds": count / RATE}, "Provenance audio format mismatch")
    require(receipt.get("output_frame_count") == count and receipt.get("output_sample_rate_hz") == RATE
            and receipt.get("duration_seconds") == prov.get("duration_s") == count / RATE,
            "Importer/provenance duration mismatch")
    archive_hash = prov.get("source_archive_sha256")
    require(isinstance(archive_hash, str) and re.fullmatch(r"[0-9a-f]{64}", archive_hash)
            and receipt.get("source_archive_sha256") == archive_hash, "Importer/provenance archive identity mismatch")
    require(prov.get("media_timeline", {}).get("kind") == "capture_relative_unanchored"
            and receipt.get("media_timeline", {}).get("kind") == "capture_relative_unanchored",
            "Only the unanchored capture timeline is supported")
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    return samples, pcm, {"input_audio_sha256": audio_hash,
        "input_pcm_sha256": prov["pcm_sha256"], "source_provenance_sha256": sha(prov_path),
        "import_receipt_sha256": sha(receipt_path), "source_provenance": prov}


def validate_runtime(folder, model_manifest):
    folder = Path(folder).resolve()
    manifest = read_json(model_manifest)
    assets, receipt = read_json(folder / "asr_assets.json"), read_json(folder / "runtime_receipt.json")
    require(manifest.get("runtime") == assets.get("runtime") and isinstance(manifest.get("runtime"), dict),
            "Selected model/runtime source pins differ")
    source_pin = manifest["runtime"]
    require(receipt.get("commit") == source_pin.get("commit")
            and receipt.get("source_archive_sha256") == source_pin.get("sha256"), "Runtime source receipt mismatch")
    model_spec = manifest.get("model", {})
    filename = model_spec.get("filename")
    require(isinstance(filename, str) and Path(filename).name == filename and filename not in ("", ".", ".."),
            "Model filename must be local to the runtime")
    model, cli = folder / filename, folder / "build/bin/whisper-cli"
    require(model.is_file() and not model.is_symlink() and model.stat().st_size == model_spec.get("bytes")
            and sha(model) == model_spec.get("sha256"), "Pinned model size/hash mismatch")
    require(cli.is_file() and not cli.is_symlink() and os.access(cli, os.X_OK)
            and sha(cli) == receipt.get("cli_sha256"), "Pinned ASR executable hash mismatch")
    if receipt.get("openblas_library_sha256"):
        require(sha(folder / "openblas/lib/libopenblas.so.0") == receipt["openblas_library_sha256"],
                "Pinned OpenBLAS library hash mismatch")
    return cli, model, {"model_manifest_sha256": sha(model_manifest),
        "runtime_receipt_sha256": sha(folder / "runtime_receipt.json"),
        "model_sha256": model_spec["sha256"], "cli_sha256": receipt["cli_sha256"],
        "model_name": model_spec.get("name"), "runtime_commit": source_pin["commit"]}


def plan_segments(samples):
    """Keep every nonzero sample, excluding only exact-zero runs >= one second."""
    gaps, zero_start = [], None
    for frame, value in enumerate(samples):
        if value == 0 and zero_start is None:
            zero_start = frame
        if value != 0 and zero_start is not None:
            if frame - zero_start >= ZERO_GAP_FRAMES:
                gaps.append((zero_start, frame))
            zero_start = None
    if zero_start is not None and len(samples) - zero_start >= ZERO_GAP_FRAMES:
        gaps.append((zero_start, len(samples)))
    if not any(samples):
        return [], gaps
    segments, cursor = [], 0
    for gap_start, gap_end in gaps + [(len(samples), len(samples))]:
        region_end = gap_start
        split = region_end - cursor > MAX_SEGMENT_FRAMES
        while cursor < region_end:
            end = min(region_end, cursor + MAX_SEGMENT_FRAMES)
            segments.append({"id": f"segment-{len(segments):03d}", "first_frame": cursor,
                "end_frame_exclusive": end, "frame_count": end - cursor,
                "start_s": cursor / RATE, "end_s": end / RATE,
                "split_for_context_limit": split, "padding_frames": 0})
            cursor = end
        cursor = gap_end
    return segments, gaps


def language_route(language):
    return {"en": "passthrough_en", "ja": "pending_translation"}.get(language, "unsupported_language")


def normalize_cues(raw, segment, samples):
    language = raw.get("result", {}).get("language")
    require(language is None or isinstance(language, str), "Malformed detected language")
    language = language if language and language != "auto" else None
    route = language_route(language)
    entries = raw.get("transcription")
    require(isinstance(entries, list) and len(entries) <= 2000, "Malformed or oversized ASR cue list")
    cues, dropped, previous_end = [], [], None
    for index, entry in enumerate(entries):
        require(isinstance(entry, dict), "Malformed ASR cue")
        text, offsets = entry.get("text"), entry.get("offsets", {})
        require(isinstance(text, str) and len(text) <= 100000 and isinstance(offsets, dict), "Malformed ASR text/offsets")
        start, end = offsets.get("from"), offsets.get("to")
        require(type(start) is int and type(end) is int and start < end, "Invalid ASR offset interval")
        require(previous_end is None or start >= previous_end, "ASR cue intervals overlap or move backwards")
        previous_end = end
        a = min(segment["frame_count"], max(0, start * RATE // 1000))
        b = min(segment["frame_count"], max(0, end * RATE // 1000))
        first, last = segment["first_frame"] + a, segment["first_frame"] + b
        reason = ("empty_text" if not text.strip() else "outside_segment" if a >= b
                  else "entirely_exact_zero" if not any(samples[first:last]) else None)
        if reason:
            dropped.append({"raw_cue_index": index, "reason": reason,
                            "raw_offsets_ms": offsets, "original_text": text})
            continue
        cue = {"id": f"{segment['id']}:cue-{index:03d}", "start": first / RATE, "end": last / RATE,
               "original_text": text, "language": language, "route": route,
               "raw_offsets_ms": offsets, "capture_first_frame": first, "capture_end_frame_exclusive": last,
               "clipped_to_segment": a != start * RATE // 1000 or b != end * RATE // 1000,
               "alignment": "ASR segment offsets plus exact capture-frame origin; not verified word timing"}
        if route == "passthrough_en":
            cue["translated_text"] = text
        cues.append(cue)
    return cues, dropped, language, route


def run_capture(input_dir, runtime, model_manifest, output, threads=6):
    started = time.monotonic()
    output = Path(output)
    require(not output.exists() and not output.is_symlink(), "Output must be a new directory; nothing was overwritten")
    require(type(threads) is int and 1 <= threads <= 8, "Choose one to eight ASR threads")
    samples, pcm, source = validate_input(input_dir)
    cli, model, pins = validate_runtime(runtime, model_manifest)
    plans, gaps = plan_segments(samples)
    output.mkdir(parents=True, exist_ok=False)
    warnings = ["Nonzero samples establish signal, not verified speech or transcription accuracy.",
        "ASR language scores are model diagnostics, not calibrated accuracy.",
        "Times are capture-relative; no external video clock or word-level alignment is verified.",
        "Processing time excludes capture, export, upload, import, and runtime installation.",
        "English is passed through verbatim; readability and ASR accuracy require review.",
        "Segments have no shared recognition context; boundaries can lose cross-segment context."]
    if any(s["split_for_context_limit"] for s in plans):
        warnings.append("A nonzero region exceeded 180 seconds and was split without overlap or shared context.")
    if not source["source_provenance"].get("capture_complete"):
        warnings.append("The imported recording is partial; this run cannot establish complete-video coverage.")
    result = {"schema": SCHEMA, "status": "processing", "started_at_utc": datetime.now(timezone.utc).isoformat(),
        "input_audio_sha256": source["input_audio_sha256"], "duration_s": len(samples) / RATE,
        "input_identity": {k: v for k, v in source.items() if k != "source_provenance"},
        "runtime": pins, "target_language": "en", "cues": [], "segments": [], "warnings": warnings,
        "synthetic_fixture": source["source_provenance"].get("synthetic_fixture", False),
        "segmentation": {"method": "exact_digital_zero_gaps", "minimum_gap_frames": ZERO_GAP_FRAMES,
            "sample_rate_hz": RATE, "padding_frames": 0, "maximum_segment_frames": MAX_SEGMENT_FRAMES,
            "zero_spans": [{"first_frame": a, "end_frame_exclusive": b, "start_s": a / RATE, "end_s": b / RATE} for a, b in gaps]},
        "quality_status": "review_required", "translation_performed": False,
        "timing": {"started_monotonic": started, "completed_monotonic": None,
                   "processing_seconds": None, "asr_seconds": 0.0}}
    write_json(output / "source_provenance.json", source["source_provenance"])
    write_json(output / "result.json", result)
    try:
        for plan in plans:
            work = output / plan["id"]
            work.mkdir()
            audio = work / "input.wav"
            with wave.open(str(audio), "wb") as f:
                f.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
                f.writeframes(pcm[plan["first_frame"] * 2:plan["end_frame_exclusive"] * 2])
            command = [str(cli), "-m", str(model), "-f", str(audio.resolve()),
                       "-l", "auto", "-t", str(threads), "-ojf", "-of", str((work / "asr").resolve())]
            segment = {**plan, "command": command, "input_audio_sha256": sha(audio), "status": "processing",
                       "raw_asr_file": str(Path(plan["id"]) / "asr.json"), "log_file": str(Path(plan["id"]) / "asr.log")}
            result["segments"].append(segment)
            write_json(work / "request.json", segment)
            segment["started_monotonic"] = time.monotonic()
            try:
                with (work / "asr.log").open("wb") as log:
                    process = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=False,
                        timeout=max(600, math.ceil(plan["frame_count"] / RATE * 12)))
                segment["exit_code"] = process.returncode
                require(process.returncode == 0, "ASR process failed; see retained segment log")
            finally:
                segment["completed_monotonic"] = time.monotonic()
                segment["asr_seconds"] = segment["completed_monotonic"] - segment["started_monotonic"]
                result["timing"]["asr_seconds"] += segment["asr_seconds"]
                segment["log_sha256"] = sha(work / "asr.log")
            raw = read_json(work / "asr.json")
            require(raw.get("params", {}).get("language") == "auto"
                    and raw.get("params", {}).get("translate") is False, "ASR was not automatic-language transcription")
            segment["raw_asr_sha256"] = sha(work / "asr.json")
            cues, dropped, language, route = normalize_cues(raw, segment, samples)
            segment.update(status="completed", language=language, route=route, dropped_cues=dropped,
                           cue_ids=[cue["id"] for cue in cues])
            matches = re.findall(r"auto-detected language:\s*([a-z]+)\s*\(p\s*=\s*([0-9.]+)\)",
                                 (work / "asr.log").read_text(errors="replace"))
            if matches and matches[-1][0] == language:
                score = float(matches[-1][1])
                if math.isfinite(score) and 0 <= score <= 1:
                    segment["language_model_score"] = score
            if dropped:
                warnings.append(f"{plan['id']}: {len(dropped)} raw cues were excluded; see dropped_cues and raw ASR.")
            if any(c["clipped_to_segment"] for c in cues):
                warnings.append(f"{plan['id']}: ASR intervals were clipped to actual segment boundaries; raw offsets are retained.")
            if not cues:
                warnings.append(f"{plan['id']}: Nonzero audio produced no usable cues; speech content remains unverified.")
            result["cues"].extend(cues)
            write_json(work / "receipt.json", segment)
            write_json(output / "result.json", result)
        routes = {s["route"] for s in result["segments"]}
        result["status"] = ("completed_no_signal" if not plans else
            "unsupported_language" if "unsupported_language" in routes else
            "pending_translation" if "pending_translation" in routes else
            "no_usable_cues" if not result["cues"] else "completed")
    except Exception as error:
        result.update(status="failed", error={"type": type(error).__name__, "message": str(error)})
        if result["segments"]:
            result["segments"][-1]["status"] = "failed"
    finally:
        completed = time.monotonic()
        result["timing"].update(completed_monotonic=completed, processing_seconds=completed - started)
        write_json(output / "result.json", result)
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("input-dir", "runtime", "model-manifest", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--threads", type=int, default=6)
    args = parser.parse_args(argv)
    try:
        result = run_capture(**vars(args))
        print(json.dumps({"status": result["status"], "cue_count": len(result["cues"]),
                          "result": str(args.output / "result.json"), "timing": result["timing"]}))
        return 2 if result["status"] == "failed" else 0
    except (ValueError, OSError, wave.Error) as error:
        print(json.dumps({"status": "error", "type": type(error).__name__, "message": str(error)}), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
