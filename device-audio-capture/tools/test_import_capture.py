"""Synthetic format/security fixtures only; never phone-capture success evidence.

These tests run no ASR, translation or performance benchmark. The one ffmpeg
test checks actual resampling of explicitly synthetic PCM using a local binary.
"""
from __future__ import annotations

import copy
import hashlib
import io
import json
import math
from pathlib import Path
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import wave
import zipfile

import import_capture as importer


class ImportCaptureTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="synthetic-capture-test-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.output = self.root / "new_import"

    def fixture(self, *, rate=16000, frames=None, status="completed", target=30, silent=False):
        """Make test bytes, with synthetic origin explicitly recorded in the manifest."""
        if frames is None:
            frames = [rate * target if status == "completed" else rate * 2]
        manifest = {
            "schema": importer.CAPTURE_SCHEMA,
            "session_id": "e2000000-0000-4000-8000-000000000001",
            "source_type": "android_playback_capture", "source_package": "com.android.chrome",
            "status": status, "end_reason": "duration_reached" if status == "completed" else "synthetic_test_stop",
            "sample_rate": rate, "channels": 1, "sample_format": "pcm_s16le",
            "frame_count": sum(frames), "target_duration_s": target,
            "start_request_monotonic_ns": 1_000_000_000,
            "recording_start_monotonic_ns": 1_200_000_000,
            "ended_monotonic_ns": 1_200_000_000 + round(sum(frames) / rate * 1e9),
            "wall_started_at_utc": "2026-01-01T00:00:00Z",
            "sample_rate_preferred": 16000, "sample_rate_fallback_used": rate == 48000,
            "media_timeline": {"kind": "capture_relative_unanchored"},
            "audio_timestamps": [{"frame_position": 0, "nano_time": 1_200_000_000, "timebase": "MONOTONIC"}],
            "synthetic_fixture": True, "chunks": [],
        }
        entries = {}
        expected_pcm = []
        # Include -32768: its absolute peak must be 32768 rather than overflowing.
        pattern = [0] * 8 if silent else [-32768, -12000, -3, 0, 3, 12000, 32767, 0]
        packed = struct.pack("<8h", *pattern)
        cursor = 0
        for sequence, count in enumerate(frames):
            repeat, remainder = divmod(count, 8)
            pcm = packed * repeat + packed[:remainder * 2]
            expected_pcm.append(pcm)
            energy = repeat * sum(value * value for value in pattern) + sum(value * value for value in pattern[:remainder])
            peak = max(abs(value) for value in pattern[:min(count, 8)])
            buffer = io.BytesIO()
            with wave.open(buffer, "wb") as wav:
                wav.setnchannels(1)
                wav.setsampwidth(2)
                wav.setframerate(rate)
                wav.writeframes(pcm)
            name = f"chunk-{sequence:03d}.wav"
            entries[name] = buffer.getvalue()
            manifest["chunks"].append({
                "sequence": sequence, "file": name, "first_frame": cursor,
                "frame_count": count, "sha256": hashlib.sha256(entries[name]).hexdigest(),
                "peak_abs": peak, "rms_normalized": math.sqrt(energy / count) / 32768,
            })
            cursor += count
        return manifest, entries, b"".join(expected_pcm)

    def write_zip(self, manifest, entries, *, compression=zipfile.ZIP_DEFLATED, raw_manifest=None, extras=()):
        path = self.root / "synthetic_fixture.zip"
        with zipfile.ZipFile(path, "w", compression=compression) as archive:
            archive.writestr("manifest.json", raw_manifest if raw_manifest is not None else json.dumps(manifest, allow_nan=False))
            for name, data in entries.items():
                archive.writestr(name, data)
            for name, data in extras:
                archive.writestr(name, data)
        return path

    def rejected(self, code, manifest=None, entries=None, *, path=None, **options):
        if path is None:
            path = self.write_zip(manifest, entries)
        with self.assertRaises(importer.CaptureImportError) as caught:
            importer.import_capture(path, self.output, **options)
        self.assertEqual(caught.exception.code, code)
        self.assertFalse(self.output.exists(), "Invalid input must not publish an output directory")

    def test_valid_synthetic_fixture_preserves_exact_pcm_and_provenance(self):
        manifest, entries, pcm = self.fixture()
        path = self.write_zip(manifest, entries)
        receipt = importer.import_capture(path, self.output)
        self.assertEqual(set(item.name for item in self.output.iterdir()),
                         {"capture_16k.wav", "source_provenance.json", "import_receipt.json"})
        with wave.open(str(self.output / "capture_16k.wav"), "rb") as wav:
            self.assertEqual((wav.getnchannels(), wav.getframerate(), wav.getsampwidth(), wav.getcomptype()),
                             (1, 16000, 2, "NONE"))
            self.assertEqual(wav.readframes(wav.getnframes()), pcm)
        provenance = json.loads((self.output / "source_provenance.json").read_text())
        self.assertTrue(receipt["synthetic_fixture"])
        self.assertEqual(receipt["evidence_scope"], "synthetic_format_fixture")
        self.assertFalse(provenance["source_origin_verified"])
        self.assertEqual(provenance["capture"]["chunks"], manifest["chunks"])
        self.assertEqual(provenance["pcm_sha256"], hashlib.sha256(pcm).hexdigest())
        self.assertEqual(provenance["source_archive_sha256"], hashlib.sha256(path.read_bytes()).hexdigest())
        self.assertEqual(provenance["capture"]["measured_peak_abs"], 32768)
        self.assertEqual(provenance["media_timeline"], {"kind": "capture_relative_unanchored"})
        self.assertIsNone(provenance["source_media_offset_s"])
        self.assertFalse(provenance["external_player_clock_verified"])
        self.assertFalse(provenance["acquisition_timing"]["source_acquisition_in_processing_clock"])
        self.assertEqual(provenance["acquisition_timing"]["recording_to_end_seconds"], 30)
        self.assertEqual(json.loads((self.output / "import_receipt.json").read_text()), receipt)

    def test_finalized_partial_states_need_explicit_flag_and_remain_partial(self):
        for state in ("stopped", "error", "interrupted"):
            with self.subTest(state=state):
                manifest, entries, _ = self.fixture(status=state)
                path = self.write_zip(manifest, entries)
                self.rejected("partial_capture", path=path)
                target = self.root / ("partial_" + state)
                receipt = importer.import_capture(path, target, allow_partial=True)
                self.assertEqual(receipt["capture_status"], state)
                self.assertFalse(receipt["capture_complete"])
                self.assertTrue(receipt["warnings"])

    def test_live_session_cannot_be_imported_even_with_override(self):
        manifest, entries, _ = self.fixture(status="capturing")
        self.rejected("not_terminal", manifest, entries, allow_partial=True)

    def test_all_zero_capture_requires_forensic_flag_and_retains_warning(self):
        manifest, entries, _ = self.fixture(silent=True)
        path = self.write_zip(manifest, entries)
        self.rejected("silent_capture", path=path)
        receipt = importer.import_capture(path, self.output, allow_silence=True)
        self.assertTrue(receipt["forensic_silence_override"])
        self.assertTrue(any("not speech" in item for item in receipt["warnings"]))
        provenance = json.loads((self.output / "source_provenance.json").read_text())
        self.assertEqual(provenance["output_signal"]["peak_abs"], 0)
        self.assertFalse(provenance["output_signal"]["speech_verified"])

    def test_refuses_existing_directory_and_existing_symlink(self):
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries)
        self.output.mkdir()
        sentinel = self.output / "keep.txt"
        sentinel.write_text("keep")
        with self.assertRaisesRegex(importer.CaptureImportError, "Output already exists"):
            importer.import_capture(path, self.output)
        self.assertEqual(sentinel.read_text(), "keep")
        link = self.root / "dangling"
        link.symlink_to(self.root / "does_not_exist")
        with self.assertRaisesRegex(importer.CaptureImportError, "Output already exists"):
            importer.import_capture(path, link)
        self.assertTrue(link.is_symlink())

    def test_missing_chunk_and_unlisted_extra_file(self):
        manifest, entries, _ = self.fixture()
        self.rejected("chunk_missing", manifest, {})
        path = self.write_zip(manifest, entries, extras=[("unexpected.txt", b"metadata")])
        self.rejected("zip_extra", path=path)

    def test_no_chunks_or_no_frames_rejected(self):
        manifest, _entries, _ = self.fixture(status="stopped")
        manifest["chunks"] = []
        self.rejected("no_chunks", manifest, {}, allow_partial=True)
        manifest["frame_count"] = 0
        self.rejected("schema", manifest, {}, allow_partial=True)

    def test_complete_wav_hash_mismatch(self):
        manifest, entries, _ = self.fixture()
        changed = bytearray(entries["chunk-000.wav"])
        changed[100] ^= 1
        entries["chunk-000.wav"] = bytes(changed)
        self.rejected("hash_mismatch", manifest, entries)

    def test_crc_corruption_rejected_before_manifest_hash_validation(self):
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries, compression=zipfile.ZIP_STORED)
        with zipfile.ZipFile(path) as archive:
            offset = archive.getinfo("chunk-000.wav").header_offset
        blob = bytearray(path.read_bytes())
        name_size, extra_size = struct.unpack_from("<HH", blob, offset + 26)
        blob[offset + 30 + name_size + extra_size + 100] ^= 1
        path.write_bytes(blob)
        self.rejected("zip_corrupt", path=path)

    def test_malformed_deflate_is_a_structured_rejection(self):
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries)
        with zipfile.ZipFile(path) as archive:
            offset = archive.getinfo("chunk-000.wav").header_offset
        blob = bytearray(path.read_bytes())
        name_size, extra_size = struct.unpack_from("<HH", blob, offset + 26)
        # BFINAL=1, BTYPE=3 is an invalid DEFLATE block, not just a CRC mismatch.
        blob[offset + 30 + name_size + extra_size] = 0x07
        path.write_bytes(blob)
        self.rejected("zip_corrupt", path=path)

    def test_unfinalized_and_truncated_wav_are_rejected_even_with_matching_hash(self):
        manifest, entries, _ = self.fixture()
        for kind in ("unfinalized", "truncated"):
            with self.subTest(kind=kind):
                updated = copy.deepcopy(manifest)
                raw = bytearray(entries["chunk-000.wav"])
                if kind == "unfinalized":
                    struct.pack_into("<I", raw, 4, 0)
                else:
                    raw = raw[:-2]
                updated["chunks"][0]["sha256"] = hashlib.sha256(raw).hexdigest()
                self.rejected("wav_finalization", updated, {"chunk-000.wav": raw})

    def test_wav_frame_count_must_match_manifest(self):
        manifest, entries, _ = self.fixture(status="stopped")
        manifest["frame_count"] -= 1
        manifest["chunks"][0]["frame_count"] -= 1
        self.rejected("wav_frames", manifest, entries, allow_partial=True)

    def test_wav_format_must_match_manifest(self):
        manifest, entries, _ = self.fixture()
        raw = bytearray(entries["chunk-000.wav"])
        struct.pack_into("<H", raw, 22, 2)  # Stereo header falsely attached to mono data.
        manifest["chunks"][0]["sha256"] = hashlib.sha256(raw).hexdigest()
        self.rejected("wav_format", manifest, {"chunk-000.wav": raw})

    def test_sequence_frame_gap_overlap_and_total_rejected(self):
        manifest, entries, _ = self.fixture(status="stopped", target=180, frames=[480000, 160])
        for field, value, code in (("sequence", 2, "sequence"), ("first_frame", 480001, "frame_gap"),
                                   ("first_frame", 479999, "frame_gap")):
            with self.subTest(field=field, value=value):
                updated = copy.deepcopy(manifest)
                updated["chunks"][1][field] = value
                self.rejected(code, updated, entries, allow_partial=True)
        manifest["frame_count"] += 1
        self.rejected("frame_total", manifest, entries, allow_partial=True)

    def test_multi_chunk_partial_preserves_contiguous_pcm(self):
        manifest, entries, pcm = self.fixture(status="stopped", target=180, frames=[480000, 160])
        receipt = importer.import_capture(self.write_zip(manifest, entries), self.output, allow_partial=True)
        self.assertEqual(receipt["output_frame_count"], 480160)
        with wave.open(str(self.output / "capture_16k.wav"), "rb") as wav:
            self.assertEqual(wav.readframes(wav.getnframes()), pcm)

    def test_short_nonfinal_chunk_rejected(self):
        manifest, entries, _ = self.fixture(status="stopped", target=30, frames=[160, 160])
        self.rejected("chunk_length", manifest, entries, allow_partial=True)

    def test_duration_overrun_and_false_completed_status_rejected(self):
        manifest, entries, _ = self.fixture()
        manifest["frame_count"] += 1
        self.rejected("duration_overrun", manifest, entries)
        manifest["frame_count"] = 479999
        self.rejected("incomplete_completed", manifest, entries)
        manifest["frame_count"] = 480000
        manifest["target_duration_s"] = 601
        self.rejected("schema", manifest, entries)

    def test_zip_paths_duplicates_links_and_excess_entries_rejected(self):
        manifest, entries, _ = self.fixture()
        for name in ("../escape.wav", "/absolute.wav", "folder/chunk.wav", "folder\\chunk.wav", "C:escape.wav"):
            with self.subTest(name=name):
                path = self.write_zip(manifest, entries, extras=[(name, b"x")])
                self.rejected("zip_path", path=path)
        with self.assertWarns(UserWarning):
            path = self.write_zip(manifest, entries, extras=[("manifest.json", b"{}")])
        self.rejected("zip_duplicate", path=path)
        link = zipfile.ZipInfo("link.wav")
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        path = self.write_zip(manifest, entries, extras=[(link, b"outside")])
        self.rejected("zip_type", path=path)
        path = self.write_zip(manifest, entries, extras=[(f"extra-{i}.wav", b"x") for i in range(20)])
        self.rejected("zip_limits", path=path)

    def test_declared_zip_bomb_size_is_rejected_without_decompression(self):
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries)
        blob = bytearray(path.read_bytes())
        central = blob.find(b"PK\x01\x02")
        struct.pack_into("<I", blob, central + 24, importer.MAX_UNCOMPRESSED_BYTES + 1)
        path.write_bytes(blob)
        self.rejected("zip_limits", path=path)

    def test_archive_size_limit_and_lying_central_count(self):
        # A sparse oversized file exercises the limit without allocating its contents.
        path = self.root / "oversized.zip"
        with path.open("wb") as stream:
            stream.write(b"PK\x03\x04")
            stream.truncate(importer.MAX_ARCHIVE_BYTES + 1)
        self.rejected("zip_size", path=path)
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries)
        blob = bytearray(path.read_bytes())
        eocd = blob.rfind(b"PK\x05\x06")
        struct.pack_into("<HH", blob, eocd + 8, 1, 1)
        path.write_bytes(blob)
        self.rejected("zip_structure", path=path)

    def test_required_schema_types_duplicate_keys_nonfinite_and_alignment_rejected(self):
        manifest, entries, _ = self.fixture()
        for key, value in (("sample_rate", True), ("channels", True), ("frame_count", "480000"),
                           ("schema", "another-schema")):
            with self.subTest(key=key):
                updated = copy.deepcopy(manifest)
                updated[key] = value
                self.rejected("audio_format" if key == "channels" else "schema", updated, entries)
        updated = copy.deepcopy(manifest)
        del updated["source_type"]
        self.rejected("schema", updated, entries)
        raw = json.dumps(manifest)
        path = self.write_zip(manifest, entries, raw_manifest=raw[:-1] + ', "channels": 1}')
        self.rejected("schema", path=path)
        path = self.write_zip(manifest, entries, raw_manifest=raw.replace('"rms_normalized":', '"rms_normalized": NaN, "ignored":', 1))
        self.rejected("schema", path=path)
        updated = copy.deepcopy(manifest)
        updated["chunks"][0]["rms_normalized"] = 10**500
        self.rejected("schema", updated, entries)
        manifest["media_timeline"] = {"kind": "capture_relative_unanchored", "youtube_position_s": 500}
        self.rejected("timeline", manifest, entries)

    def test_signal_statistics_are_measured_and_must_match(self):
        manifest, entries, _ = self.fixture()
        manifest["chunks"][0]["peak_abs"] = 123
        self.rejected("signal_metadata", manifest, entries)
        manifest["chunks"][0]["peak_abs"] = 32768
        manifest["chunks"][0]["rms_normalized"] = 0
        self.rejected("signal_metadata", manifest, entries)

    def test_optional_clock_order_and_fallback_metadata_must_be_consistent(self):
        manifest, entries, _ = self.fixture()
        manifest["ended_monotonic_ns"] = 1_100_000_000
        self.rejected("timing", manifest, entries)
        manifest["ended_monotonic_ns"] = 31_200_000_000
        manifest["sample_rate_fallback_used"] = True
        self.rejected("schema", manifest, entries)

    def test_core_fixture_alias_retains_explicit_synthetic_classification(self):
        manifest, entries, _ = self.fixture()
        del manifest["synthetic_fixture"]
        manifest["synthetic_test_fixture"] = True
        receipt = importer.import_capture(self.write_zip(manifest, entries), self.output)
        self.assertTrue(receipt["synthetic_fixture"])
        self.assertEqual(receipt["evidence_scope"], "synthetic_format_fixture")

    @unittest.skipUnless(shutil.which("ffmpeg"), "A local ffmpeg is required for the real resampling check")
    def test_real_ffmpeg_48k_conversion_retains_original_counts_and_hashes(self):
        manifest, entries, _pcm = self.fixture(rate=48000)
        receipt = importer.import_capture(self.write_zip(manifest, entries), self.output)
        self.assertEqual(receipt["source_frame_count"], 1440000)
        self.assertEqual(receipt["output_frame_count"], 480000)
        provenance = json.loads((self.output / "source_provenance.json").read_text())
        self.assertEqual(provenance["capture"]["sample_rate"], 48000)
        self.assertEqual(provenance["capture"]["chunks"][0]["sha256"], manifest["chunks"][0]["sha256"])
        self.assertTrue(provenance["conversion"]["resampled"])
        self.assertIn("ffmpeg version", provenance["conversion"]["ffmpeg_version"])
        self.assertEqual(provenance["audio_format"]["sample_rate_hz"], 16000)
        with wave.open(str(self.output / "capture_16k.wav"), "rb") as wav:
            self.assertEqual((wav.getnchannels(), wav.getframerate(), wav.getsampwidth(), wav.getnframes()),
                             (1, 16000, 2, 480000))
            self.assertTrue(any(wav.readframes(wav.getnframes())))

    @unittest.skipUnless(shutil.which("ffmpeg"), "A local ffmpeg is required for the real resampling check")
    def test_real_ffmpeg_partial_frame_rounding_is_explicit(self):
        manifest, entries, _ = self.fixture(rate=48000, status="stopped", frames=[48001])
        receipt = importer.import_capture(self.write_zip(manifest, entries), self.output, allow_partial=True)
        self.assertLessEqual(abs(receipt["output_frame_count"] - 48001 / 3), 1)
        provenance = json.loads((self.output / "source_provenance.json").read_text())
        self.assertEqual(provenance["capture"]["frame_count"], 48001)
        self.assertFalse(provenance["capture_complete"])
        self.assertEqual(provenance["conversion"]["rounding_difference_output_frames"],
                         receipt["output_frame_count"] - 48001 / 3)

    def test_missing_ffmpeg_does_not_publish_partial_output(self):
        manifest, entries, _ = self.fixture(rate=48000)
        path = self.write_zip(manifest, entries)
        with mock.patch.object(importer.shutil, "which", return_value=None):
            self.rejected("ffmpeg_missing", path=path)

    def test_cli_outputs_metadata_receipt_and_structured_errors(self):
        manifest, entries, _ = self.fixture()
        path = self.write_zip(manifest, entries)
        script = Path(importer.__file__).resolve()
        result = subprocess.run([sys.executable, str(script), str(path), "--output-dir", str(self.output)],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)
        receipt = json.loads(result.stdout)
        self.assertEqual(receipt["status"], "imported")
        self.assertNotIn("pcm", receipt)
        self.assertNotIn("transcript", receipt)
        result = subprocess.run([sys.executable, str(script), str(path), "--output-dir", str(self.output)],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 2)
        self.assertEqual(json.loads(result.stderr)["code"], "output_exists")
        self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
