import json
from pathlib import Path
import runpy
import sys
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS))
import asr_regression_evidence as evidence

SCORE = runpy.run_path(str(TOOLS / "asr-regression.py"))


class AsrRegressionTest(unittest.TestCase):
    def setUp(self):
        self.expected = dict(source_revision="e23091f", sample_count=16000, manifest_sha256="1" * 64,
                             pcm_view_sha256="2" * 64, model_sha256={"encoder": "3" * 64},
                             execution_config={"vad": True})
        self.correct = dict(self.expected, asr_decode_calls=2)
        self.record = dict(input_samples=16000, audio_id=evidence.PCM_PREFIX + "2" * 64)
        self.ops = {"asr": {"calls": 2}}

    def test_unverified_and_wrong_files(self):
        self.assertEqual(evidence.check_run({}, self.record, {}, {}, self.expected)["status"], "unverified")
        result = evidence.check_run(dict(self.correct, pcm_view_sha256="4" * 64),
                                    self.record, {}, self.ops, self.expected)
        self.assertEqual(result["status"], "mismatch")
        self.assertIn("pcm_view_in_result", result["mismatches"])
        result = evidence.check_run(self.correct, self.record, {}, {"asr": {"calls": 3}}, self.expected)
        self.assertIn("asr_decode_calls", result["mismatches"])
        self.assertEqual(evidence.check_run(self.correct, self.record, {}, self.ops, self.expected)["status"], "verified")

    def test_file_trace_and_tokens(self):
        payload = dict(run_id="batch", results=[self.record, dict(self.record, stage_ms={"vad": 4})])
        with self.assertRaises(ValueError):
            evidence.file_record(payload)
        self.assertEqual(evidence.app_trace(evidence.file_record(payload, 1))["stage_ms"], {"vad": 4})
        token = dict(start_sample=0, end_sample=200, text="好", tokens=["好"], timestamps=[0.007])
        self.assertEqual(evidence.exact_tokens({"token_regions": [token]}, [(0, 200, "好")]), [(["好"], [0.007])])
        self.assertIsNone(evidence.exact_tokens({"token_regions": [token]}, [(0, 210, "好")]))

    def test_cer_and_overlapping_truth(self):
        errors = SCORE["character_errors"]("abcd", "axc")
        self.assertEqual((errors["substitutions"], errors["deletions"], errors["insertions"]), (1, 1, 0))
        self.assertEqual(SCORE["window_text"]([(0, 70, "甲"), (70, 100, "乙")], 0, 80), ("甲", 1))
        truth = [(0, 100, "A"), (50, 60, "B")]
        summary = SCORE["display_comparison"](truth, [[(0, 100, "P")], [(0, 100, "unknown")]],
                                              [{"P": "A"}, {}])
        self.assertEqual(summary["samples"], [{"correct": 90, "overlap_single": 10},
                                               {"unknown": 90, "overlap_unassigned": 10}])

    def test_strict_equal_and_crossing_boundary(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            case = dict(id="voice", samples=16000, pcm_view_sha256="2" * 64)
            arms = {}
            for name in ("a", "b"):
                folder = root / name
                folder.mkdir()
                arms[name] = dict(results=name, metadata={
                    key: self.expected[key] for key in ("source_revision", "model_sha256", "execution_config")
                })
                row = dict(start_sample=0, end_sample=16000, text="好")
                record = dict(self.record, speaker_turn_transcripts=[row],
                              decode_plan={"regions": [row], "actual_decode_calls": 2})
                (folder / "result.json").write_text(json.dumps({"results": [record]}), encoding="utf-8")
                (folder / "run-evidence.json").write_text(json.dumps(self.correct), encoding="utf-8")
            result = SCORE["run_case"](root, root, case, arms, False, True, "1" * 64, {})
            self.assertEqual(result["run_evidence"]["status"], "verified")
            self.assertEqual(result["decode_plan_status"], "verified")
            self.assertTrue(result["exact_raw_plan_and_text"])
            self.assertTrue(result["exact_asr_decode_calls"])
            self.assertIsNone(result["exact_tokens_and_timestamps"])
            (root / "reference.txt").write_text("好", encoding="utf-8")
            case.update(reference_text="reference.txt", reference_text_end_sample=8000)
            result = SCORE["run_case"](root, root, case, arms, False, True, "1" * 64, {})
            self.assertIsNone(result["cer"])
            self.assertEqual(result["evaluation_range"]["end_sample"], 8000)
            self.assertEqual(result["cer_crossing_regions_excluded"], [1, 1])


if __name__ == "__main__":
    unittest.main()
