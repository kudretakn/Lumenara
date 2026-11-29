"""Aggregate artifact visibility fixtures and parsed workflow concurrency policy."""
from contextlib import redirect_stdout, redirect_stderr
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import yaml

from Wp01Shards import ALGORITHM, partition_tests

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("wp10_gate", ROOT / "scripts/Wp10DeviceGate.py")
GATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GATE)


def reports():
    full = {f"example.Class{i}#test": "PASS" for i in range(6)}
    return [{"schema_version": 1, "success": True, "errors": [],
             "shard": {"count": 3, "index": index, "algorithm": ALGORITHM},
             "full_inventory": {"results": full, "errors": []},
             "inventory": {"results": dict.fromkeys(shard, "PASS"), "errors": []},
             "results": dict.fromkeys(shard, "PASS")}
            for index, shard in enumerate(partition_tests(full, 3))]


def write_reports(destination, fixture):
    for number, report in enumerate(fixture):
        artifact = destination / f"android-tv-debug-api36-s{number}"
        artifact.mkdir(parents=True)
        (artifact / "Wp01-results.json").write_text(json.dumps(report), encoding="utf-8")


class Wp01ArtifactRetryTest(unittest.TestCase):
    def gate(self, initial, downloads):
        """Run the CLI entry point, substituting only GitHub downloads and waits."""
        with tempfile.TemporaryDirectory(prefix="Wp01 aggregate ") as folder:
            root = Path(folder)
            write_reports(root, initial)
            fixtures = iter(downloads)

            def download(argv, **kwargs):
                self.assertEqual(["gh", "run", "download", "123", "--repo", "owner/repo",
                                  "--pattern", "android-tv-debug-api36-s*", "--dir"], argv[:-1])
                self.assertEqual({"check": True, "timeout": 120}, kwargs)
                fixture = next(fixtures)
                if isinstance(fixture, Exception):
                    raise fixture
                write_reports(Path(argv[-1]), fixture)

            stdout, stderr = io.StringIO(), io.StringIO()
            with patch.object(sys, "argv", ["Wp10DeviceGate.py", "--shard-reports", str(root),
                                            "--num-shards", "3", "--download-run-id", "123",
                                            "--repository", "owner/repo"]), \
                 patch.dict(os.environ, {"WP10_NEEDS": json.dumps(
                     {name: {"result": "success"} for name in GATE.REQUIRED})}), \
                 patch.object(GATE.time, "sleep") as sleep, \
                 patch.object(GATE.subprocess, "run", side_effect=download) as run, \
                 redirect_stdout(stdout), redirect_stderr(stderr):
                code = GATE.main()
            return code, stdout.getvalue(), stderr.getvalue(), run.call_count, sleep.call_args_list

    def test_complete_initial_download_does_not_wait_or_download_again(self):
        code, stdout, stderr, calls, sleeps = self.gate(reports(), [])
        self.assertEqual((0, "", 0, []), (code, stderr, calls, sleeps))
        self.assertIn("Shard reports found (3/3)", stdout)
        for index in range(3):
            self.assertIn(f"android-tv-debug-api36-s{index}", stdout)

    def test_late_artifact_can_arrive_on_any_of_three_retries(self):
        for retry in range(1, 4):
            with self.subTest(retry=retry):
                code, stdout, stderr, calls, sleeps = self.gate(
                    reports()[:2], [reports()[:2]] * (retry - 1) + [reports()])
                self.assertEqual((0, "", retry), (code, stderr, calls))
                self.assertEqual([(10,)] * retry, [call.args for call in sleeps])
                self.assertIn(f"Shard artifacts found (attempt {retry + 1})", stdout)
                self.assertIn("6 tests covered across 3 debug shards", stdout)

    def test_missing_or_extra_reports_stay_red_after_bounded_retries(self):
        for fixture in ([], reports()[:2], reports() + [reports()[0]]):
            with self.subTest(count=len(fixture)):
                code, stdout, stderr, calls, sleeps = self.gate(fixture, [fixture] * 3)
                self.assertEqual((1, 3, 3), (code, calls, len(sleeps)))
                self.assertIn("WP10 device gate rejected: Missing or extra shard reports", stderr)
                self.assertIn(f"Shard reports found ({len(fixture)}/3)", stdout)

    def test_each_retry_uses_a_fresh_snapshot(self):
        # Combining these downloads would incorrectly manufacture three reports.
        code, _, stderr, calls, _ = self.gate(
            reports()[:2], [reports()[2:], reports()[:2], reports()[2:]])
        self.assertEqual((1, 3), (code, calls))
        self.assertIn("Missing or extra shard reports", stderr)

    def test_download_errors_retry_but_never_turn_green_without_complete_snapshot(self):
        for error in (subprocess.CalledProcessError(1, "gh"), subprocess.TimeoutExpired("gh", 120)):
            with self.subTest(error=error):
                code, stdout, _, calls, _ = self.gate([], [error, reports()])
                self.assertEqual((0, 2), (code, calls))
                self.assertIn("Shard download failed", stdout)
                code, _, stderr, calls, _ = self.gate([], [error] * 3)
                self.assertEqual((1, 3), (code, calls))
                self.assertIn("final download failed", stderr)

    def test_failed_duplicate_or_malformed_reports_are_not_retried(self):
        failed = reports()
        failed[0]["success"] = False
        for fixture in (failed, [reports()[0]] * 3, [None] * 3):
            with self.subTest(fixture=fixture):
                code, _, stderr, calls, sleeps = self.gate(fixture, [])
                self.assertEqual((1, 0, []), (code, calls, sleeps))
                self.assertIn("WP10 device gate rejected:", stderr)
        code, _, stderr, calls, _ = self.gate([], [failed])
        self.assertEqual((1, 1), (code, calls))
        self.assertIn("Shard gate did not pass", stderr)


class Wp01WorkflowPolicyTest(unittest.TestCase):
    def setUp(self):
        self.workflow = yaml.safe_load((ROOT / ".github/workflows/android.yml").read_text())

    def test_main_runs_are_isolated_and_pr_runs_cancel_superseded_runs(self):
        concurrency = self.workflow["concurrency"]
        # Main must have a per-run group: cancel=false alone still replaces pending runs.
        self.assertEqual(
            "android-${{ github.ref }}-${{ github.ref == 'refs/heads/main' && github.run_id || 'shared' }}",
            concurrency["group"])
        self.assertEqual("${{ github.event_name == 'pull_request' }}", concurrency["cancel-in-progress"])

    def test_aggregate_download_and_retry_are_scoped_to_current_run(self):
        device = self.workflow["jobs"]["device"]
        self.assertEqual({"contents": "read", "actions": "read"}, device["permissions"])
        download = next(step for step in device["steps"]
                        if step.get("uses") == "actions/download-artifact@v4")
        self.assertEqual({"pattern": GATE.SHARD_PATTERN, "path": "device-shards"}, download["with"])
        gate = next(step for step in device["steps"] if "Wp10DeviceGate.py" in step.get("run", ""))
        self.assertIn("--download-run-id '${{ github.run_id }}'", gate["run"])
        self.assertIn("--repository '${{ github.repository }}'", gate["run"])
        self.assertEqual("${{ github.token }}", gate["env"]["GH_TOKEN"])


if __name__ == "__main__":
    unittest.main()
