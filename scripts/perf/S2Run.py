#!/usr/bin/env python3
"""Explicit CI/lead entry point: allowlisted emulator collection and one-APK A/B.

Never invoked by ordinary builds. No commit, push, data clear or uninstall. Run on
an otherwise empty disposable AVD. The host gate runs before Gradle/device writes.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "build/wp20-profile-candidates"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def only_selected_device(output, serial):
    devices = [line.split()[0] for line in output.splitlines()[1:] if line.strip()]
    if devices != [serial]:
        raise ValueError("S2 requires exactly one attached emulator; refusing connected-task fan-out")


def one(paths, description):
    paths = list(paths)
    if len(paths) != 1:
        raise ValueError("S2 expected exactly one " + description + ": " + str(paths))
    return paths[0]


def run(command, log=None, timeout=1200, append=False):
    if log:
        with Path(log).open("a" if append else "w") as stream:
            result = subprocess.run([str(p) for p in command], cwd=ROOT, stdout=stream,
                                    stderr=subprocess.STDOUT, timeout=timeout)
        if result.returncode:
            # Keep complete failure output visible and retained as an artifact.
            print(Path(log).read_text(), file=sys.stderr)
            raise RuntimeError("S2 command failed; see " + str(log))
        return ""
    return subprocess.run([str(p) for p in command], cwd=ROOT, check=True, text=True,
                          capture_output=True, timeout=timeout).stdout


def generate_profiles(gradle, output):
    # Equivalent to :app:tasks --all | grep -i baselineprofile, without a shell
    # pipeline hiding a Gradle failure. Retain the full listing as an artifact too.
    task_log = output / "baseline-profile-tasks.log"
    run([*gradle, ":app:tasks", "--all"], task_log)
    matches = [line for line in task_log.read_text().splitlines()
               if "baselineprofile" in line.lower()]
    diagnostic = ":app:tasks --all | grep -i baselineprofile\n" + "\n".join(matches) + "\n"
    print(diagnostic, flush=True)
    generation_log = output / "generation.log"
    generation_log.write_text(diagnostic)
    # Plugin 1.5.0 uses an empty variant suffix when mergeIntoMain=true.
    run([*gradle, "-Pandroid.testInstrumentationRunnerArguments.class=dev.lumenara.baselineprofile.BaselineProfileGenerator",
         ":app:generateBaselineProfile"], generation_log, append=True)


def execute(output, source_sha, ci_url):
    serial = os.environ.get("ANDROID_SERIAL", "")
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
    adb = sdk / "platform-tools/adb"
    gate = ROOT / "baselineprofile/Wp20ProfileGate.py"
    allowlist = ROOT / "baselineprofile/Wp20EmulatorSerials.txt"
    # This check also protects callers outside GitHub Actions. No arbitrary serial option.
    run([sys.executable, gate, "--serial", serial, "--allowlist", allowlist])
    only_selected_device(run([adb, "devices"]), serial)
    if output.exists() or BUILD.exists() or (ROOT / "app/src/main/generated/baselineProfiles").exists():
        raise ValueError("S2 requires fresh output/build/candidate directories; stale evidence is forbidden")
    output.mkdir(parents=True)
    def selected(*args, **kwargs):
        run([sys.executable, gate, "--serial", serial, "--allowlist", allowlist])
        only_selected_device(run([adb, "devices"]), serial)
        return run([adb, "-s", serial, *args], **kwargs)

    gradle = [ROOT / "gradlew", "--no-configuration-cache", "--dependency-verification=strict",
              "-Pwp20.generateProfiles=true"]
    hands = [ROOT / "app/src/main/baseline-prof.txt", ROOT / "app/src/main/startup-prof.txt"]
    saved = {path: path.read_bytes() for path in hands}
    try:
        generate_profiles(gradle, output)
        candidates = ROOT / "app/src/main/generated/baselineProfiles"
        for name in ("baseline-prof.txt", "startup-prof.txt"):
            path = candidates / name
            if not path.is_file() or not any(line and not line.startswith("#") for line in path.read_text().splitlines()):
                raise ValueError("S2 missing/empty generated candidate: " + name)
        shutil.copytree(candidates, output / "candidate")
        if any(path.read_bytes() != content for path, content in saved.items()):
            raise ValueError("S2 generation unexpectedly changed the hand-kept profiles")
        # A second invocation packages the collected source candidates. Both comparison arms
        # subsequently use this exact single APK, never the non-minified collection APK.
        run([*gradle, ":app:assembleBenchmarkRelease", ":baselineprofile:assembleBenchmarkRelease"],
            output / "optimized-build.log")
        app = one((BUILD / "app/outputs/apk/benchmarkRelease").glob("*.apk"), "benchmarkRelease app APK")
        runner = one((BUILD / "baselineprofile/outputs/apk/benchmarkRelease").glob("*.apk"), "benchmark runner APK")
        mapping = BUILD / "app/outputs/mapping/benchmarkRelease/mapping.txt"
        if not mapping.is_file() or not mapping.stat().st_size:
            raise ValueError("S2 benchmarkRelease must have R8 mapping evidence")
        analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
        signer = one(sorted((sdk / "build-tools").glob("*/apksigner"))[-1:], "SDK apksigner")
        app_manifest = ET.fromstring(run([analyzer, "manifest", "print", app]))
        if app_manifest.get("package") != "dev.lumenara.tv" or app_manifest.find("application").get(ANDROID + "debuggable", "false") != "false":
            raise ValueError("S2 comparison requires the non-debuggable release-derived app")
        run([sys.executable, ROOT / "scripts/perf/S36ProfileInspect.py", app,
             "--source-sha", source_sha, "--ci-run-url", ci_url, "--repo", ROOT,
             "--apksigner", signer, "--apkanalyzer", analyzer, "--mapping", mapping,
             "--profile-processing-output", output / "optimized-build.log",
             "--output", output / "S36ProfileInspect.json"])
        inspection = json.loads((output / "S36ProfileInspect.json").read_text())
        if inspection["apk"]["embedded_profiles"]["baseline.prof"]["status"] != "header_recognized":
            raise ValueError("S2 optimized APK lacks a packaged baseline profile")
        if "x86_64" not in inspection["apk"]["abis"]:
            raise ValueError("S2 comparison APK must retain the emulator ABI")
        shutil.copy2(app, output / "S2-benchmarkRelease.apk")
        shutil.copy2(mapping, output / "mapping.txt")
        # Keep the exact same source/history/cache through the optimized forward replacement.
        selected("install", "-r", app)
        selected("install", "-r", runner)
        manifest = ET.fromstring(run([analyzer, "manifest", "print", runner]))
        package = manifest.get("package")
        instrumentation = manifest.find("instrumentation")
        if not package or not package.startswith("dev.lumenara.baselineprofile") or instrumentation is None:
            raise ValueError("S2 unexpected producer instrumentation manifest")
        component = package + "/" + instrumentation.get(ANDROID + "name")
        try:
            selected("shell", "am", "instrument", "-w", "-r",
                     "-e", "class", "dev.lumenara.baselineprofile.S2StartupComparisonTest",
                     "-e", "wp20.profileSerial", serial,
                     "-e", "androidx.benchmark.suppressErrors", "EMULATOR",
                     "-e", "additionalTestOutputDir", "/sdcard/Android/data/" + package + "/files",
                     component, log=output / "comparison.log", timeout=600)
        finally:
            selected("pull", "/sdcard/Android/data/" + package + "/files", output / "results", timeout=120)
        # am instrument can return shell success for a crashed/failed test process.
        test_output = (output / "comparison.log").read_text()
        if not re.search(r"OK \(2 tests\)", test_output) or "FAILURES!!!" in test_output:
            raise ValueError("S2 benchmark tests did not both complete successfully")
        run([sys.executable, ROOT / "scripts/perf/S2StartupReport.py", "--results", output / "results",
             "--apk", app, "--source-sha", source_sha, "--ci-run-url", ci_url,
             "--output", output / "S2StartupComparison.json"])
    finally:
        archive_and_restore(output, saved)


def archive_and_restore(output, saved):
    """A failed artifact copy must still remove source candidates and restore hand rules."""
    candidates = ROOT / "app/src/main/generated/baselineProfiles"
    try:
        if BUILD.exists():
            for path in BUILD.rglob("*-prof.txt"):
                target = output / "raw-profiles" / path.relative_to(BUILD)
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(path, target)
        if candidates.exists() and not (output / "candidate").exists():
            shutil.copytree(candidates, output / "candidate")
    finally:
        try:
            if candidates.exists():
                shutil.rmtree(candidates)
        finally:
            for path, content in saved.items():
                if not path.exists() or path.read_bytes() != content:
                    path.write_bytes(content)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--ci-run-url", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-fA-F]{40}", args.source_sha):
        parser.error("S2 requires the full source SHA")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit("S2 job timed out"))
    execute(args.output.resolve(), args.source_sha, args.ci_run_url)


if __name__ == "__main__":
    main()
