"""Synthetic control/format checks; these never run a real ASR model."""
from array import array
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import wave

import scout_capture as scout


def write_json(path, data):
    path.write_text(json.dumps(data), encoding="utf-8")


def raw(text="  Unchanged English. ", start=0, end=1000, language="en"):
    return {"params": {"language": "auto", "translate": False},
            "result": {"language": language},
            "transcription": [{"text": text, "offsets": {"from": start, "to": end}}]}


class ScoutTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def fixtures(self, samples):
        folder, runtime = self.root / "input", self.root / "runtime"
        folder.mkdir()
        (runtime / "build/bin").mkdir(parents=True)
        audio = folder / "capture_16k.wav"
        pcm = b"".join(int(value).to_bytes(2, "little", signed=True) for value in samples)
        with wave.open(str(audio), "wb") as f:
            f.setparams((1, 2, scout.RATE, 0, "NONE", "not compressed"))
            f.writeframes(pcm)
        audio_hash = scout.sha(audio)
        count = len(samples)
        fmt = {"channels": 1, "sample_rate_hz": scout.RATE, "sample_width_bytes": 2,
               "frame_count": count, "duration_seconds": count / scout.RATE}
        prov = {"schema": "dialoguelens-device-capture-provenance-v1", "audio_format": fmt,
                "audio_sha256": audio_hash, "pcm_sha256": hashlib.sha256(pcm).hexdigest(),
                "source_archive_sha256": "a" * 64, "duration_s": count / scout.RATE,
                "media_timeline": {"kind": "capture_relative_unanchored"},
                "synthetic_fixture": True, "capture_complete": True}
        receipt = {"schema": "dialoguelens-capture-import-receipt-v1", "status": "imported",
                   "audio_file": audio.name, "provenance_file": "source_provenance.json",
                   "audio_sha256": audio_hash, "source_archive_sha256": "a" * 64,
                   "output_frame_count": count, "output_sample_rate_hz": scout.RATE,
                   "duration_seconds": count / scout.RATE,
                   "media_timeline": {"kind": "capture_relative_unanchored"}}
        write_json(folder / "source_provenance.json", prov)
        write_json(folder / "import_receipt.json", receipt)
        cli, model = runtime / "build/bin/whisper-cli", runtime / "test-model.bin"
        cli.write_bytes(b"synthetic executable fixture; never run")
        cli.chmod(0o700)
        model.write_bytes(b"synthetic model fixture")
        manifest = {"runtime": {"commit": "b" * 40, "sha256": "c" * 64},
                    "model": {"filename": model.name, "name": "synthetic-only",
                              "sha256": scout.sha(model), "bytes": model.stat().st_size}}
        model_manifest = self.root / "model_manifest.json"
        write_json(model_manifest, manifest)
        write_json(runtime / "asr_assets.json", manifest)
        write_json(runtime / "runtime_receipt.json", {"commit": "b" * 40,
                   "source_archive_sha256": "c" * 64, "cli_sha256": scout.sha(cli)})
        return folder, runtime, model_manifest

    def test_exact_long_gaps_keep_original_offsets(self):
        samples = array("h", [0] * 20000 + [1] * 500 + [0] * 17000 + [-1] * 700)
        segments, gaps = scout.plan_segments(samples)
        self.assertEqual(gaps, [(0, 20000), (20500, 37500)])
        self.assertEqual([(s["first_frame"], s["end_frame_exclusive"]) for s in segments],
                         [(20000, 20500), (37500, 38200)])

    def test_one_sample_amplitude_and_short_quiet_gap_are_retained(self):
        samples = array("h", [1] * 20 + [0] * 15999 + [-1] * 20)
        segments, gaps = scout.plan_segments(samples)
        self.assertEqual(gaps, [])
        self.assertEqual([(s["first_frame"], s["frame_count"]) for s in segments], [(0, len(samples))])

    def test_all_zero_even_shorter_than_gap_threshold_has_no_segments(self):
        for count in [1, 15999, 32000]:
            with self.subTest(count=count):
                segments, _ = scout.plan_segments(array("h", [0] * count))
                self.assertEqual(segments, [])

    def test_180_second_limit_does_not_skip_or_duplicate_samples(self):
        samples = array("h", [1]) * (181 * scout.RATE)
        segments, gaps = scout.plan_segments(samples)
        self.assertEqual(gaps, [])
        self.assertEqual([s["frame_count"] for s in segments], [180 * scout.RATE, scout.RATE])
        self.assertEqual(segments[0]["end_frame_exclusive"], segments[1]["first_frame"])
        self.assertTrue(all(s["split_for_context_limit"] for s in segments))

    def test_offset_mapping_clipping_and_verbatim_text(self):
        samples = array("h", [0] * 16000 + [1] * 8000)
        segment = {"id": "segment-000", "first_frame": 16000, "frame_count": 8000}
        source = raw(start=250, end=750)
        cues, dropped, language, route = scout.normalize_cues(source, segment, samples)
        self.assertEqual((language, route), ("en", "passthrough_en"))
        self.assertEqual(dropped, [])
        self.assertEqual((cues[0]["start"], cues[0]["end"]), (1.25, 1.5))
        self.assertTrue(cues[0]["clipped_to_segment"])
        self.assertEqual(cues[0]["raw_offsets_ms"], {"from": 250, "to": 750})
        self.assertEqual(cues[0]["translated_text"], source["transcription"][0]["text"])

    def test_zero_only_and_outside_cues_are_explicitly_dropped(self):
        samples = array("h", [0] * 8000 + [1] * 8000)
        segment = {"id": "segment-000", "first_frame": 0, "frame_count": 16000}
        source = raw(start=0, end=400)
        source["transcription"].extend([
            {"text": "retained", "offsets": {"from": 400, "to": 1000}},
            {"text": "outside", "offsets": {"from": 1100, "to": 1300}},
        ])
        cues, dropped, _, _ = scout.normalize_cues(source, segment, samples)
        self.assertEqual([c["original_text"] for c in cues], ["retained"])
        self.assertEqual([c["reason"] for c in dropped], ["entirely_exact_zero", "outside_segment"])

    def test_language_routing_never_claims_japanese_translation(self):
        segment = {"id": "segment-000", "first_frame": 0, "frame_count": 16000}
        for language, route in [("ja", "pending_translation"), ("fr", "unsupported_language"),
                                (None, "unsupported_language")]:
            with self.subTest(language=language):
                cues, _, _, found = scout.normalize_cues(raw(language=language), segment, array("h", [1] * 16000))
                self.assertEqual(found, route)
                self.assertNotIn("translated_text", cues[0])

    def test_invalid_overlapping_raw_intervals_fail_without_retiming(self):
        source = raw(start=0, end=800)
        source["transcription"].append({"text": "overlap", "offsets": {"from": 700, "to": 1000}})
        with self.assertRaisesRegex(ValueError, "overlap"):
            scout.normalize_cues(source, {"id": "s", "first_frame": 0, "frame_count": 16000}, [1] * 16000)

    def test_tampered_wav_is_rejected(self):
        folder, _, _ = self.fixtures([1] * 100)
        audio = folder / "capture_16k.wav"
        audio.write_bytes(audio.read_bytes()[:-1] + b"\x01")
        with self.assertRaisesRegex(ValueError, "WAV hash mismatch"):
            scout.validate_input(folder)

    def test_tampered_provenance_pcm_hash_is_rejected(self):
        folder, _, _ = self.fixtures([1] * 100)
        p = folder / "source_provenance.json"
        d = json.loads(p.read_text())
        d["pcm_sha256"] = "0" * 64
        write_json(p, d)
        with self.assertRaisesRegex(ValueError, "PCM hash mismatch"):
            scout.validate_input(folder)

    def test_changed_executable_is_rejected(self):
        _, runtime, manifest = self.fixtures([1] * 100)
        (runtime / "build/bin/whisper-cli").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "executable hash mismatch"):
            scout.validate_runtime(runtime, manifest)

    def test_changed_model_is_rejected(self):
        _, runtime, manifest = self.fixtures([1] * 100)
        (runtime / "test-model.bin").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "model size/hash mismatch"):
            scout.validate_runtime(runtime, manifest)

    def test_existing_output_is_preserved_without_starting_asr(self):
        folder, runtime, manifest = self.fixtures([1] * 100)
        output = self.root / "existing"
        output.mkdir()
        (output / "marker").write_text("keep")
        with patch.object(scout.subprocess, "run") as process:
            with self.assertRaisesRegex(ValueError, "new directory"):
                scout.run_capture(folder, runtime, manifest, output)
            process.assert_not_called()
        self.assertEqual((output / "marker").read_text(), "keep")

    def test_all_zero_run_has_no_language_or_model_invocation(self):
        folder, runtime, manifest = self.fixtures([0] * 8000)
        with patch.object(scout.subprocess, "run") as process:
            result = scout.run_capture(folder, runtime, manifest, self.root / "output")
            process.assert_not_called()
        self.assertEqual(result["status"], "completed_no_signal")
        self.assertEqual(result["segments"], [])
        self.assertEqual(result["cues"], [])
        self.assertEqual(result["timing"]["asr_seconds"], 0)
        self.assertTrue(result["synthetic_fixture"])

    def test_per_segment_auto_language_and_pending_japanese(self):
        folder, runtime, manifest = self.fixtures([1] * 16000 + [0] * 16000 + [2] * 16000)
        outputs = [raw(text=" Long verbatim English exceeding a subtitle speed threshold without censorship. "),
                   raw(text="日本語です。", language="ja")]
        commands = []
        def fake_run(command, **kwargs):
            commands.append(command)
            write_json(Path(command[command.index("-of") + 1] + ".json"), outputs[len(commands)-1])
            kwargs["stdout"].write(b"synthetic ASR stub; no model ran\n")
            return subprocess.CompletedProcess(command, 0)
        with patch.object(scout.subprocess, "run", side_effect=fake_run):
            result = scout.run_capture(folder, runtime, manifest, self.root / "output")
        self.assertEqual(result["status"], "pending_translation")
        self.assertEqual(len(commands), 2)
        self.assertTrue(all(c[c.index("-l") + 1] == "auto" for c in commands))
        self.assertEqual([c["start"] for c in result["cues"]], [0.0, 2.0])
        self.assertEqual(result["cues"][0]["translated_text"], outputs[0]["transcription"][0]["text"])
        self.assertNotIn("translated_text", result["cues"][1])
        self.assertFalse(result["translation_performed"])


if __name__ == "__main__":
    unittest.main()
