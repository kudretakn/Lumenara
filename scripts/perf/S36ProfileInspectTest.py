import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
import warnings
import zipfile

from S36ProfileInspect import (inspect_apk, main, manifest, mapping_classes,
                               profile_rules, signing, source_configuration)


class S36ProfileInspectTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.apk = self.root / "shipping.apk"

    def write_apk(self, profiles=True):
        header = b"dex\n039\0" + b"\x12\x34\x56\x78" + bytes(100)
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"binary manifest")
            archive.writestr("classes.dex", header)
            archive.writestr("classes2.dex", header)
            archive.writestr("lib/armeabi-v7a/libvlc.so", b"fixture")
            if profiles:
                archive.writestr("assets/dexopt/baseline.prof", b"pro\0" + b"010\0fixture")
                archive.writestr("assets/dexopt/baseline.profm", b"prm\0" + b"002\0fixture")

    def test_exact_artifact_inventory_does_not_claim_profile_body_validity(self):
        self.write_apk()
        result = inspect_apk(self.apk)
        self.assertEqual(hashlib.sha256(self.apk.read_bytes()).hexdigest(), result["sha256"])
        self.assertEqual(["armeabi-v7a"], result["abis"])
        self.assertEqual(["classes.dex", "classes2.dex"], [dex["name"] for dex in result["dex"]])
        self.assertEqual("78563412", result["dex"][0]["header_checksum_hex"])
        self.assertEqual("010", result["embedded_profiles"]["baseline.prof"]["format_version"])
        self.assertEqual("unmeasured", result["embedded_profiles"]["baseline.prof"]["body_validation"])

    def test_missing_and_malformed_profiles_are_distinct(self):
        self.write_apk(profiles=False)
        self.assertEqual("absent", inspect_apk(self.apk)["embedded_profiles"]["baseline.prof"]["status"])
        with zipfile.ZipFile(self.apk, "a") as archive:
            archive.writestr("assets/dexopt/baseline.prof", b"broken")
        self.assertEqual("invalid_header", inspect_apk(self.apk)["embedded_profiles"]["baseline.prof"]["status"])

    def test_duplicate_zip_entries_fail_closed(self):
        self.write_apk()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.apk, "a") as archive:
                archive.writestr("classes.dex", b"duplicate")
        with self.assertRaisesRegex(ValueError, "duplicate"):
            inspect_apk(self.apk)

    def test_decoded_rules_use_matching_r8_class_names_and_separate_s_flags(self):
        mapping = mapping_classes("dev.lumenara.tv.BrowseKt -> a.b:\n    void draw() -> a\n"
                                  "dev.lumenara.design.ComponentsKt -> c.d:\n")
        rules = "# comment\nHSLa/b;->x()V\nLc/d;\nHLandroidx/compose/ui/Composer;\n" \
                "PLcoil/ImageLoader;\nHLdev/lumenara/data/Repository;\nmalformed secret\n"
        result = profile_rules(rules, mapping)
        self.assertEqual(5, result["recognized_rule_count"])
        self.assertEqual(1, result["s_flag_rule_count"])
        for group in ("app", "designsystem", "compose_ui", "coil", "data"):
            self.assertEqual(1, result["namespace_rule_counts"][group])
        self.assertEqual(1, result["unrecognized_lines"])
        self.assertNotIn("secret", json.dumps(result))

    def test_host_commands_only_verify_signature_and_read_packaged_manifest(self):
        calls = []
        cert = "ab" * 32
        xml = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
               'package="dev.lumenara.tv" android:versionCode="22" android:versionName="0.7.0">'
               '<application><provider><meta-data '
               'android:name="androidx.profileinstaller.ProfileInstallerInitializer"/>'
               '</provider></application></manifest>')

        def run(command, **kwargs):
            calls.append(command)
            self.assertEqual(60, kwargs["timeout"])
            output = "Signer #1 certificate SHA-256 digest: " + cert if command[1] == "verify" else xml
            return subprocess.CompletedProcess(command, 0, output, "")

        self.assertEqual([cert], signing(self.apk, "/sdk/apksigner", run)["certificate_sha256"])
        result = manifest(self.apk, "/sdk/apkanalyzer", run)
        self.assertEqual("dev.lumenara.tv", result["application_id"])
        self.assertEqual("22", result["version_code"])
        self.assertTrue(result["profileinstaller_initializer_declared"])
        self.assertEqual([["/sdk/apksigner", "verify", "--verbose", "--print-certs", str(self.apk)],
                          ["/sdk/apkanalyzer", "manifest", "print", str(self.apk)]], calls)

    def test_failed_signature_tool_is_not_reported_as_verified(self):
        def run(command, **kwargs):
            return subprocess.CompletedProcess(command, 1, "", "private stderr")
        with self.assertRaisesRegex(ValueError, "host inspection tool failed") as error:
            signing(self.apk, "/sdk/apksigner", run)
        self.assertNotIn("private", str(error.exception))

    def test_source_documentation_conflicts_are_reported_without_editing_inputs(self):
        (self.root / "app/src/main").mkdir(parents=True)
        (self.root / "baselineprofile").mkdir()
        build = self.root / "app/build.gradle.kts"
        build.write_text("baselineProfile {\n automaticGenerationDuringBuild = false\n"
                         " saveInSrc = true\n mergeIntoMain = true\n dexLayoutOptimization = false\n}\n")
        (self.root / "app/src/main/baseline-prof.txt").write_text("Ldev/lumenara/tv/MainActivity;\n")
        (self.root / "app/src/main/startup-prof.txt").write_text("# no layout rules\n")
        (self.root / "baselineprofile/README.md").write_text('Rules have been removed. baselineProfileOutputDir="."')
        before = build.read_bytes()
        result = source_configuration(self.root)
        self.assertEqual(2, len(result["documentation_conflicts"]))
        self.assertFalse(result["literal_flags"]["dexLayoutOptimization"])
        self.assertEqual(0, result["main_startup"]["recognized_rule_count"])
        self.assertEqual(before, build.read_bytes())

    def test_cli_leaves_coverage_installation_compilation_and_layout_unmeasured(self):
        self.write_apk()
        output = self.root / "report.json"
        self.assertEqual(0, main([str(self.apk), "--source-sha", "1" * 40,
                                  "--ci-run-url", "https://ci.example/run/1", "--output", str(output)]))
        report = json.loads(output.read_text())
        for key in ("signature", "manifest", "decoded_profile", "startup_layout",
                    "device_profile_written", "device_profile_compiled"):
            self.assertEqual("unmeasured", report[key]["status"])

    def test_cli_rejects_wrong_artifact_association_and_input_overwrite(self):
        self.write_apk()
        decoded = self.root / "decoded.txt"
        decoded.write_text("Ldev/lumenara/tv/MainActivity;\n")
        args = [str(self.apk), "--source-sha", "1" * 40, "--ci-run-url", "https://ci.example/run/1"]
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, main(args + ["--decoded-profile", str(decoded),
                                            "--decoded-profile-apk-sha256", "0" * 64]))
            original = self.apk.read_bytes()
            self.assertEqual(2, main(args + ["--output", str(self.apk)]))
            self.assertEqual(original, self.apk.read_bytes())
        self.assertEqual(0, main(args + ["--decoded-profile", str(decoded),
                                        "--decoded-profile-apk-sha256", hashlib.sha256(original).hexdigest(),
                                        "--output", str(self.root / "decoded-report.json")]))


if __name__ == "__main__":
    unittest.main()
