"""Device-free acceptance checks for the actual S2 report, runner and source contract."""
import copy
import hashlib
import importlib.util
import json
import math
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch
import zlib

ROOT = Path(__file__).resolve().parents[2]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


REPORT = load("s2_report", ROOT / "scripts/perf/S2StartupReport.py")
RUN = load("s2_run", ROOT / "scripts/perf/S2Run.py")
INSPECT = load("s2_inspect", ROOT / "scripts/perf/S36ProfileInspect.py")


class S2StartupReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.apk = self.root / "same.apk"
        self.apk.write_bytes(b"one immutable optimized APK")
        self.records = {"benchmarks": []}
        for arm, method in REPORT.ARMS.items():
            self.records["benchmarks"].append({"className": "dev.lumenara.baselineprofile.S2StartupComparisonTest",
                "name": method, "metrics": {"timeToInitialDisplayMs": {"runs": list(range(10, 110, 10))}}})
            rows = [{"iteration": i, "fullHubProcessMs": 100 + i} for i in range(10)]
            (self.root / ("S2-full-hub-" + arm + ".jsonl")).write_text("\n".join(map(json.dumps, rows)))
            status = "speed-profile" if arm == "required-profile" else "verify"
            (self.root / ("S2-compilation-" + arm + ".txt")).write_text(
                "".join(f"iteration={i}\n[dev.lumenara.tv]\n x86_64: [status={status}]\n" for i in range(10)))
        self.write_records()

    def write_records(self):
        (self.root / "fixture-benchmarkData.json").write_text(json.dumps(self.records))

    def summary(self):
        return REPORT.summarize(self.root, self.apk, "a" * 40, "https://ci.example/run/1")

    def test_two_arms_bind_same_apk_with_raw_samples_and_p50_p95(self):
        result = self.summary()
        self.assertEqual(hashlib.sha256(self.apk.read_bytes()).hexdigest(), result["apk_sha256"])
        for arm in REPORT.ARMS:
            initial = result["arms"][arm]["initial_display"]
            self.assertEqual((10, 50, 100), (initial["n"], initial["p50_ms"], initial["p95_ms"]))
            self.assertEqual(10, len(initial["samples_ms"]))
            self.assertEqual(104, result["arms"][arm]["full_hub_draw_diagnostic"]["p50_ms"])
        self.assertFalse(result["startup_dex_layout_optimization"])
        self.assertTrue(any("not independently verified presentation" in text for text in result["limits"]))

    def test_fewer_than_ten_invalid_and_nonfinite_timings_fail(self):
        for samples in ([1] * 9, [1] * 9 + [0], [1] * 9 + [True], [1] * 9 + [math.inf],
                        [1] * 9 + [math.nan], [1] * 9 + ["1"]):
            with self.subTest(samples=samples), self.assertRaises(ValueError):
                REPORT.distribution(samples)

    def test_missing_and_duplicate_benchmark_arms_fail(self):
        original = copy.deepcopy(self.records)
        self.records["benchmarks"].pop()
        self.write_records()
        with self.assertRaises(ValueError):
            self.summary()
        self.records = original
        self.records["benchmarks"].append(copy.deepcopy(original["benchmarks"][0]))
        self.write_records()
        with self.assertRaises(ValueError):
            self.summary()

    def test_missing_duplicate_or_misaligned_full_hub_samples_fail(self):
        path = self.root / "S2-full-hub-none.jsonl"
        saved = path.read_text()
        for rows in (saved.splitlines()[:-1], saved.splitlines()[::-1], saved.splitlines() + saved.splitlines()[:1]):
            path.write_text("\n".join(rows))
            with self.assertRaises(ValueError):
                self.summary()
        path.unlink()
        with self.assertRaises(ValueError):
            self.summary()

    def test_wrong_or_missing_per_launch_compilation_fails(self):
        path = self.root / "S2-compilation-required-profile.txt"
        saved = path.read_text()
        for invalid in (saved.replace("speed-profile", "verify", 1),
                        saved.replace("[status=speed-profile]", "", 1),
                        saved.replace("iteration=9", "iteration=8")):
            path.write_text(invalid)
            with self.assertRaises(ValueError):
                self.summary()


class S2SafetyContractTest(unittest.TestCase):
    def test_generation_uses_merged_task_and_preserves_diagnostics_on_failure(self):
        gradle = [ROOT / "gradlew", "--no-configuration-cache", "--dependency-verification=strict",
                  "-Pwp20.generateProfiles=true"]
        listing = ("Other tasks\nassembleRelease - Assemble\n"
                   "generateBaselineProfile - Generates profiles\n"
                   "mergeBaselineProfile - Merges profiles\n")
        for returncode in (0, 1):
            with self.subTest(returncode=returncode), tempfile.TemporaryDirectory() as directory:
                output = Path(directory)

                def command_result(command, **kwargs):
                    kwargs["stdout"].write(listing if ":app:tasks" in command else "generation output\n")
                    return RUN.subprocess.CompletedProcess(command, 0 if ":app:tasks" in command else returncode)

                with patch.object(RUN.subprocess, "run", side_effect=command_result) as process, \
                        patch("builtins.print") as printed:
                    if returncode:
                        with self.assertRaises(RuntimeError):
                            RUN.generate_profiles(gradle, output)
                    else:
                        RUN.generate_profiles(gradle, output)
                commands = [call.args[0] for call in process.call_args_list]
                self.assertEqual([str(arg) for arg in [*gradle, ":app:tasks", "--all"]], commands[0])
                self.assertEqual([str(arg) for arg in [*gradle,
                    "-Pandroid.testInstrumentationRunnerArguments.class=dev.lumenara.baselineprofile.BaselineProfileGenerator",
                    ":app:generateBaselineProfile"]], commands[1])
                self.assertEqual(listing, (output / "baseline-profile-tasks.log").read_text())
                log = (output / "generation.log").read_text()
                self.assertTrue(log.startswith(":app:tasks --all | grep -i baselineprofile\n"))
                self.assertIn("generateBaselineProfile - Generates profiles\n", log)
                self.assertIn("mergeBaselineProfile - Merges profiles\n", log)
                self.assertNotIn("assembleRelease", log)
                self.assertTrue(log.endswith("generation output\n"))
                printed.assert_any_call(log.removesuffix("generation output\n"), flush=True)

    def test_task_listing_failure_stops_generation_and_keeps_output(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)

            def failed_listing(command, **kwargs):
                kwargs["stdout"].write("configuration failed\n")
                return RUN.subprocess.CompletedProcess(command, 1)

            with patch.object(RUN.subprocess, "run", side_effect=failed_listing) as process, \
                    patch("builtins.print"):
                with self.assertRaises(RuntimeError):
                    RUN.generate_profiles(["gradlew", "-Pwp20.generateProfiles=true"], output)
            self.assertEqual(1, process.call_count)
            self.assertEqual("configuration failed\n", (output / "baseline-profile-tasks.log").read_text())
            self.assertFalse((output / "generation.log").exists())

    def test_connected_task_cannot_fan_out_to_other_devices(self):
        RUN.only_selected_device("List of devices attached\nemulator-5580\tdevice\n", "emulator-5580")
        for entries in ("", "owner-tv\tdevice", "emulator-5554\tdevice", "emulator-5580\tdevice\nowner-tv\toffline"):
            with self.subTest(entries=entries), self.assertRaises(ValueError):
                RUN.only_selected_device("List of devices attached\n" + entries, "emulator-5580")

    def test_failed_artifact_copy_still_cleans_candidates_and_restores_hands(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            candidates = root / "app/src/main/generated/baselineProfiles"
            candidates.mkdir(parents=True)
            (candidates / "baseline-prof.txt").write_text("generated")
            hand = root / "app/src/main/baseline-prof.txt"
            hand.write_text("unexpected replacement")
            with patch.object(RUN, "ROOT", root), patch.object(RUN, "BUILD", root / "build"), \
                    patch.object(RUN.shutil, "copytree", side_effect=OSError("disk full")):
                with self.assertRaises(OSError):
                    RUN.archive_and_restore(root / "artifacts", {hand: b"original hand rules"})
            self.assertFalse(candidates.exists())
            self.assertEqual(b"original hand rules", hand.read_bytes())

    def test_actual_readme_and_configuration_agree_and_hand_rules_remain(self):
        source = INSPECT.source_configuration(ROOT)
        self.assertEqual([], source["documentation_conflicts"])
        self.assertFalse(source["literal_flags"]["automaticGenerationDuringBuild"])
        self.assertFalse(source["literal_flags"]["dexLayoutOptimization"])
        self.assertTrue(source["literal_flags"]["saveInSrc"])
        self.assertTrue(source["literal_flags"]["mergeIntoMain"])
        self.assertIsNone(source["explicit_output_directory"])
        self.assertEqual(16, source["main_baseline"]["recognized_rule_count"])
        self.assertEqual(0, source["main_startup"]["recognized_rule_count"])

    def test_runtime_serial_matches_reviewed_allowlist(self):
        allowed = {line.split("#")[0].strip() for line in (ROOT / "baselineprofile/Wp20EmulatorSerials.txt").read_text().splitlines()}
        allowed.discard("")
        self.assertEqual({"emulator-5580"}, allowed)
        fixture = (ROOT / "baselineprofile/src/main/java/dev/lumenara/baselineprofile/S2Fixture.kt").read_text()
        self.assertIn('getString("wp20.profileSerial") == "emulator-5580"', fixture)
        # .mp4 would cause the real playlist parser to classify Live fixtures as movies.
        self.assertIn('server.url("/live/$index")', fixture)
        self.assertNotIn('server.url("/live/$index.mp4")', fixture)

    def test_png_fixture_is_decodable_and_has_expected_dimensions(self):
        data = (ROOT / "baselineprofile/src/main/assets/S2Artwork.png").read_bytes()
        self.assertEqual(b"\x89PNG\r\n\x1a\n", data[:8])
        chunks = {}
        offset = 8
        while offset < len(data):
            size = struct.unpack(">I", data[offset:offset + 4])[0]
            tag, payload = data[offset + 4:offset + 8], data[offset + 8:offset + 8 + size]
            crc = struct.unpack(">I", data[offset + 8 + size:offset + 12 + size])[0]
            self.assertEqual(zlib.crc32(tag + payload) & 0xffffffff, crc)
            chunks[tag] = payload
            offset += 12 + size
        self.assertEqual((64, 36), struct.unpack(">II", chunks[b"IHDR"][:8]))
        self.assertEqual(36 * (1 + 64 * 3), len(zlib.decompress(chunks[b"IDAT"])))

    def test_ci_opt_in_job_is_dispatch_only_and_existing_jobs_unchanged(self):
        workflow = (ROOT / ".github/workflows/android.yml").read_text()
        job = workflow.split("\n  baseline-profile:\n", 1)[1]
        self.assertIn("if: github.event_name == 'workflow_dispatch' && inputs.s2_baseline_profile", job)
        self.assertIn("emulator-port: 5580", job)
        self.assertIn("api-level: 36", job)
        self.assertIn("arch: x86_64", job)
        self.assertIn("if: always()", job)
        for name in ("build", "optimized-build", "debug-device", "qa-smoke", "device"):
            self.assertIn("\n  " + name + ":\n", workflow)
        self.assertNotIn("git commit", job)
        self.assertNotIn("git push", job)


if __name__ == "__main__":
    unittest.main()
