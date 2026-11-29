#!/usr/bin/env python3
"""WP01: one instrumentation protocol, deadline and verdict for both launchers."""
import argparse
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from Wp01Shards import ALGORITHM, partition_tests


class GateError(Exception):
    pass


def parse_instrumentation(text, exit_code):
    """Parse status bundles, never reusing a previous test's identity."""
    results, errors, totals = {}, [], set()
    bundle = {}
    end_codes = []
    normal_end = False
    failure_summary = False
    summaries, ignored = [], 0
    for line in text.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            if end_codes:
                errors.append("Test status after final completion")
            key, sep, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if sep:
                bundle[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            try:
                code = int(line.split(": ", 1)[1])
            except ValueError:
                errors.append("Malformed status code")
                bundle = {}
                continue
            if "numtests" in bundle:
                try:
                    totals.add(int(bundle["numtests"]))
                except ValueError:
                    errors.append("Malformed numtests")
            if code in (0, -1, -2, -3, -4):
                cls, method = bundle.get("class", ""), bundle.get("test", "")
                if not cls or not method or re.search(r"[\s,#]", cls + method):
                    errors.append("Terminal result without a valid class/test")
                else:
                    test = cls + "#" + method
                    if test in results:
                        errors.append("Duplicate terminal result: " + test)
                    ignored += int(code == -3)
                    results[test] = {0: "PASS", -1: "FAIL", -2: "FAIL", -3: "SKIP", -4: "SKIP"}[code]
            elif code not in (1, 2):
                errors.append("Unknown runner status: " + str(code))
            if "Error" in bundle or "shortMsg" in bundle:
                errors.append("Runner reported an error")
            bundle = {}
        elif line.startswith("INSTRUMENTATION_CODE: "):
            end_codes.append(line.split(": ", 1)[1])
        if re.match(r"^(OK \(\d+ tests?\)|FAILURES!!!)\s*$", line):
            normal_end = True
            summaries.append(line.strip())
            failure_summary = line.strip() == "FAILURES!!!"
        if re.match(r"^INSTRUMENTATION_(FAILED|ABORTED):", line) or re.match(
            r"^INSTRUMENTATION_RESULT: (shortMsg|Error)=", line
        ):
            errors.append("Instrumentation failed or aborted")
    if exit_code != 0:
        errors.append("Instrumentation exit: " + str(exit_code))
    if end_codes != ["-1"] or not normal_end or len(summaries) != 1:
        errors.append("Missing or invalid normal instrumentation completion")
    if len(summaries) == 1 and not failure_summary:
        count = int(re.search(r"\d+", summaries[0]).group())
        if count != len(results) - ignored or "FAIL" in results.values():
            errors.append("JUnit summary differs from terminal results")
    if failure_summary and "FAIL" not in results.values():
        errors.append("Runner failure summary without a failed test")
    if not results:
        errors.append("Zero terminal results")
    if len(totals) != 1 or next(iter(totals), 0) != len(results):
        errors.append("Missing/inconsistent test inventory (numtests)")
    return {"results": results, "errors": errors}


def final_verdict(inventory, attempts, allowed_skips):
    errors = list(inventory["errors"])
    expected = set(inventory["results"])
    if any(v == "FAIL" for v in inventory["results"].values()):
        errors.append("Inventory discovery failed")
    final = {}
    for attempt in attempts:
        errors.extend(attempt["errors"])
        actual = attempt["results"]
        requested = set(attempt.get("expected", expected))
        if set(actual) != requested:
            errors.append("Attempt results differ from requested inventory")
        for test, status in actual.items():
            if test not in expected:
                errors.append("Unexpected test: " + test)
                continue
            old = final.get(test)
            if old is not None and old not in ("FAIL", "TIMEOUT"):
                errors.append("Unexpected repeat: " + test)
            if old == "TIMEOUT" or status == "TIMEOUT":
                final[test] = "TIMEOUT"
            elif old == "FAIL":
                final[test] = "RETRIED" if status == "PASS" else "FAIL"
            else:
                final[test] = status
    if set(final) != expected:
        errors.append("Tests never ran: " + ", ".join(sorted(expected - set(final))))
    for test, status in final.items():
        if status == "FAIL":
            errors.append("Failed test: " + test)
        elif status == "TIMEOUT":
            errors.append("Timed out test: " + test)
        elif status == "SKIP" and test not in allowed_skips:
            errors.append("Unexpected skip: " + test)
    if not any(status in ("PASS", "RETRIED") for status in final.values()):
        errors.append("No passing tests")
    return final, sorted(set(errors))


class Deadline:
    def __init__(self, total, reserve):
        if not math.isfinite(total) or not math.isfinite(reserve) or total <= reserve or reserve < 1:
            raise GateError("Total timeout must exceed the positive artifact reserve")
        self.started = time.monotonic()
        self.ends = self.started + total
        self.reserve = reserve

    def remaining(self, artifacts=False):
        return max(0, self.ends - time.monotonic() - (0 if artifacts else self.reserve))

    def run(self, argv, log, cap, artifacts=False):
        remaining = self.remaining(artifacts)
        if remaining <= 0:
            Path(log).write_text("WP01: total time budget exhausted\n", encoding="utf-8")
            return 124
        with Path(log).open("w", encoding="utf-8") as output:
            try:
                return subprocess.run(argv, stdout=output, stderr=subprocess.STDOUT,
                                      timeout=min(cap, remaining), check=False).returncode
            except subprocess.TimeoutExpired:
                output.write("\nWP01: command timed out\n")
                return 124
            except OSError as error:
                output.write("WP01: command could not start: " + str(error) + "\n")
                return 127


def run_device(args):
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    # A summary exists even for setup failures: android.yml must not retry infrastructure
    # failures as though the emulator had never started. Old logs cannot enter the verdict.
    (out / "summary.txt").write_text("INFRA  Runner starting\n", encoding="utf-8")
    if args.num_shards < 1 or not 0 <= args.shard_index < args.num_shards:
        raise GateError("Require num-shards > 0 and 0 <= shard-index < num-shards")
    if args.test_timeout is not None and (not math.isfinite(args.test_timeout) or args.test_timeout <= 0):
        raise GateError("Per-test timeout must be finite and positive")
    if args.single_run and (args.test_timeout is not None or args.num_shards != 1):
        raise GateError("Single-run stateful smoke cannot use test isolation or sharding")
    deadline = Deadline(args.total_timeout, args.artifact_reserve)
    inventory = {"results": {}, "errors": ["No test inventory"]}
    full_inventory = inventory
    attempts, setup_errors, commands, warnings = [], [], [], []
    allowed = json.loads(Path(args.allowed_skips).read_text(encoding="utf-8"))
    if not isinstance(allowed, dict) or any(not isinstance(v, str) or not v.strip() for v in allowed.values()):
        raise GateError("Allowed skips must map exact Class#method IDs to nonempty reasons")
    adb = [args.adb]
    if args.serial:
        serial = args.serial
    else:
        devices_log = out / "devices.txt"
        if deadline.run(adb + ["devices"], devices_log, 15) != 0:
            raise GateError("Cannot list emulator devices")
        devices = re.findall(r"^(emulator-\d+)\s+device\s*$", devices_log.read_text(), re.M)
        if len(devices) != 1:
            raise GateError("Pass --serial (or ANDROID_SERIAL) for exactly one emulator")
        serial = devices[0]
    if not re.fullmatch(r"emulator-\d+", serial):
        raise GateError("Refusing to run tests on a non-emulator device: " + serial)
    adb += ["-s", serial]
    package = args.package
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*", package):
        raise GateError("Invalid app package")
    runner = args.runner
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*/[A-Za-z][A-Za-z0-9_.]*", runner):
        raise GateError("Invalid instrumentation runner")
    if args.test_class and not re.fullmatch(r"[A-Za-z0-9_.$#,\[\]-]+", args.test_class):
        raise GateError("Invalid class filter")
    app_apk = args.apk or str(Path(args.apk_dir) / "app-debug.apk")
    test_apk = args.test_apk or str(Path(args.apk_dir) / "app-debug-androidTest.apk")

    def command(name, argv, cap, artifacts=False):
        log = out / (name + ".txt")
        start = time.monotonic()
        code = deadline.run(adb + argv, log, cap, artifacts)
        commands.append({"name": name, "argv": adb + argv, "exit_code": code,
                         "seconds": round(time.monotonic() - start, 3)})
        return log, code

    def timeout_diagnostics(name, test):
        # Capture BEFORE force-stop. A late end-of-shard logcat can have rotated,
        # and a crash can leave am instrument waiting even after the app has died.
        # At most 20s, sharing the original deadline; retain most of the final
        # reserve for the usual artifact collection even at total-budget expiry.
        ends = time.monotonic() + min(20, deadline.remaining(artifacts=True) / 4)
        files, notes = [], ["Timed out: " + test, "App package: " + package]

        def capture(suffix, argv, cap):
            log, code = command(name + "-timeout-" + suffix, argv,
                                min(cap, max(0.001, ends - time.monotonic())), artifacts=True)
            files.append(log.name)
            return log, code

        pid_log, code = capture("pid", ["shell", "pidof", package], 2)
        raw_pids = pid_log.read_text(encoding="utf-8", errors="replace").split()
        pids = list(dict.fromkeys(raw_pids)) if code == 0 and raw_pids and all(
            re.fullmatch(r"[1-9][0-9]*", pid) for pid in raw_pids) else []
        if not pids:
            notes.append("No live app PID found (pidof exit " + str(code) + "); inspect timeout logcat for a crash.")
        for pid in pids:
            # debuggerd writes the backtraces directly to this artifact, independent
            # of logd/ANR trace permissions. Preserve failures, too (e.g. ptrace denied).
            # Leave time for the fallback and logcat even if debuggerd itself hangs.
            _, dump_code = capture("threads-" + pid, ["shell", "debuggerd", "-b", pid],
                                   min(10, max(0.001, (ends - time.monotonic()) * 0.6)))
            notes.append("PID " + pid + " debuggerd exit " + str(dump_code))
            if dump_code != 0:
                # Best effort Java dump if native backtracing is unavailable.
                capture("sigquit-" + pid, ["shell", "kill", "-3", pid], 2)
        capture("logcat", ["logcat", "-d", "-v", "threadtime"], 5)
        note_log = out / (name + "-timeout.txt")
        note_log.write_text("\n".join(notes) + "\n", encoding="utf-8")
        return [note_log.name] + files

    def instrument(name, extra, test=None):
        # Let the in-process outer JUnit rule dump Java stacks and fail BEFORE adb's
        # hard deadline kills the invocation. Raw sendStatus(stream) output stays in this log.
        diagnostic_args = []
        if test is not None and args.test_timeout is not None:
            invocation_budget = min(args.test_timeout, deadline.remaining())
            budget_ms = max(1, int((invocation_budget - min(10, invocation_budget / 4)) * 1000))
            diagnostic_args = ["-e", "lumenaraTimeoutMs", str(budget_ms)]
        log, code = command(name, ["shell", "am", "instrument", "-w", "-r"] + diagnostic_args + extra + [runner],
                            180 if name == "test-list" else (args.test_timeout or 1680))
        raw = log.read_text(encoding="utf-8", errors="replace")
        parsed = parse_instrumentation(raw, code)
        # A rule timeout must stay red after a passing retry, just like the adb deadline.
        for timed_out in re.findall(r"^INSTRUMENTATION_STATUS: lumenaraTimeoutTest=([^\s,#]+#[^\s,#]+)$",
                                    raw, re.MULTILINE):
            parsed["results"][timed_out] = "TIMEOUT"
            parsed["errors"].append("In-process test timed out: " + timed_out)
        parsed["log"] = log.name
        if test is not None and code == 124:
            parsed["results"][test] = "TIMEOUT"
            parsed["errors"].append("Per-test invocation timed out: " + test)
            parsed["timeout_diagnostics"] = timeout_diagnostics(name, test)
        if test is not None and (code != 0 or parsed["errors"]):
            # Killing adb alone need not stop native code on the emulator. Do this
            # before continuing/retrying; each stop still shares the total deadline.
            for index, target in enumerate(dict.fromkeys([package, runner.split("/")[0]])):
                if command(name + "-stop-" + str(index), ["shell", "am", "force-stop", target], 15)[1] != 0:
                    parsed["errors"].append("Cannot stop instrumentation after fault: " + target)
        return parsed

    try:
        # Buffer capacity is diagnostic only. Some images reject resizing while
        # booting (or permanently); never turn that into a setup failure.
        if command("logcat-size", ["logcat", "-G", "16M"], 5)[1] != 0:
            boot_ends = time.monotonic() + min(5, deadline.remaining())
            booted = False
            poll = 0
            while time.monotonic() < boot_ends:
                poll += 1
                log, code = command("logcat-size-boot-" + str(poll),
                                    ["shell", "getprop", "sys.boot_completed"],
                                    min(2, max(0.001, boot_ends - time.monotonic())))
                if code == 0 and log.read_text(encoding="utf-8", errors="replace").strip() == "1":
                    booted = True
                    break
                time.sleep(min(0.5, max(0, boot_ends - time.monotonic())))
            if not booted or command("logcat-size-retry", ["logcat", "-G", "16M"], 5)[1] != 0:
                warnings.append("Could not enlarge logcat buffer to 16M; continuing with the existing buffer"
                                + (" (device boot not confirmed)" if not booted else " (retry failed)"))
        for name, argv in [
            ("logcat-clear", ["logcat", "-c"]),
            ("animation-window", ["shell", "settings", "put", "global", "window_animation_scale", "0"]),
            ("animation-transition", ["shell", "settings", "put", "global", "transition_animation_scale", "0"]),
            ("animation-animator", ["shell", "settings", "put", "global", "animator_duration_scale", "0"]),
            ("install-app", ["install", "-r", "-g", app_apk]),
            ("install-tests", ["install", "-r", "-t", "-g", test_apk]),
        ]:
            if command(name, argv, 120)[1] != 0:
                raise GateError("Setup failed: " + name)
        selected = ["-e", "class", args.test_class] if args.test_class else []
        full_inventory = instrument("test-list", ["-e", "log", "true"] + selected)
        inventory = full_inventory
        (out / "all-tests.txt").write_text("\n".join(sorted(full_inventory["results"])) + "\n", encoding="utf-8")
        if full_inventory["errors"] or "FAIL" in full_inventory["results"].values():
            raise GateError("Inventory discovery did not complete successfully")
        shard_tests = partition_tests(full_inventory["results"], args.num_shards)[args.shard_index]
        inventory = {**full_inventory, "results": {test: full_inventory["results"][test] for test in shard_tests}}
        (out / "shard-tests.txt").write_text("\n".join(shard_tests) + "\n", encoding="utf-8")
        if not shard_tests:
            raise GateError("Empty shard inventory")
        if args.test_timeout is not None:
            for index, test in enumerate(shard_tests, 1):
                if deadline.remaining() <= 0:
                    setup_errors.append("Total time budget exhausted before all tests ran")
                    break
                attempt = instrument("instrument-test-" + str(index), ["-e", "class", test], test)
                attempt["expected"] = [test]
                attempts.append(attempt)
        else:
            if args.num_shards > 1:
                selected = ["-e", "class", ",".join(shard_tests)]
            first = instrument("instrument", selected)
            first["expected"] = shard_tests
            attempts.append(first)
        # Stateful QA uses a single execution, like connectedQaAndroidTest. Starting
        # instrumentation again force-stops the app but retains its WorkManager DB.
        # Default debug policy still continues missing tests and retries failures.
        for part in ([] if args.single_run or args.test_timeout is not None else range(1, 4)):
            done = set().union(*(set(a["results"]) for a in attempts))
            missing = sorted(set(inventory["results"]) - done)
            if not missing or deadline.remaining() <= 0:
                break
            continued = instrument("instrument-continue-" + str(part), ["-e", "class", ",".join(missing)])
            continued["expected"] = missing
            attempts.append(continued)
        failed = sorted({test for a in attempts for test, status in a["results"].items()
                         if status in ("FAIL", "TIMEOUT")})
        for index, test in enumerate([] if args.single_run else failed, 1):
            if deadline.remaining() <= 0:
                setup_errors.append("Total time budget exhausted before retries")
                break
            retry = instrument("instrument-retry-" + str(index), ["-e", "class", test],
                               test if args.test_timeout is not None else None)
            retry["expected"] = [test]
            attempts.append(retry)
    except GateError as error:
        setup_errors.append(str(error))
    finally:
        # Collection shares the final reserve. Only absent optional directories
        # are expected; disconnects, logcat errors and collection timeouts stay red.
        for name, argv in [
            ("logcat", ["logcat", "-d", "-v", "time"]),
            ("pull-files", ["pull", "/sdcard/Android/data/" + package + "/files/", str(out)]),
            ("pull-screens", ["pull", "/sdcard/Download/lumenara-ui", str(out)]),
        ]:
            log, code = command(name, argv, args.artifact_reserve / 3, artifacts=True)
            missing_optional_directory = name.startswith("pull-") and code == 1 and re.search(
                r"No such file or directory|remote object .* does not exist",
                log.read_text(encoding="utf-8", errors="replace")
            )
            if code != 0 and not missing_optional_directory:
                setup_errors.append("Artifact collection failed: " + name + " (exit " + str(code) + ")")
    final, errors = final_verdict(inventory, attempts, allowed)
    errors = sorted(set(errors + setup_errors))
    lines = [status + "  " + test + (" (allowed: " + allowed[test] + ")" if status == "SKIP" and test in allowed else "")
             for test, status in sorted(final.items())]
    lines += [("GATE  " if error.startswith(("Failed test:", "Timed out test:", "Unexpected skip:", "No passing tests")) else "INFRA  ")
              + error for error in errors]
    lines += ["WARNING  " + warning for warning in warnings]
    (out / "summary.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
    report = {"schema_version": 1, "success": not errors, "inventory": inventory,
              "full_inventory": full_inventory,
              "shard": {"count": args.num_shards, "index": args.shard_index, "algorithm": ALGORITHM},
              "test_timeout_seconds": args.test_timeout,
              "attempts": attempts, "results": final, "errors": errors, "warnings": warnings,
              "allowed_skips": allowed,
              "commands": commands, "elapsed_seconds": round(time.monotonic() - deadline.started, 3),
              "single_run": args.single_run,
              "total_timeout_seconds": args.total_timeout, "artifact_reserve_seconds": args.artifact_reserve}
    (out / "Wp01-results.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("\n".join(lines))
    return int(bool(errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk_dir", nargs="?", default="apks")
    parser.add_argument("out", nargs="?", default="screens")
    parser.add_argument("--apk")
    parser.add_argument("--test-apk")
    parser.add_argument("--package", default="dev.lumenara.tv.debug")
    parser.add_argument("--runner", default="dev.lumenara.tv.debug.test/androidx.test.runner.AndroidJUnitRunner")
    parser.add_argument("--class", dest="test_class", default="")
    parser.add_argument("--num-shards", type=int, default=1)
    parser.add_argument("--shard-index", type=int, default=0)
    parser.add_argument("--test-timeout", type=float,
                        help="Isolate each test invocation with this hard timeout in seconds (debug only)")
    parser.add_argument("--single-run", action="store_true",
                        help="Execute inventory once; no continuations or retries against persisted state")
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", ""))
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--total-timeout", type=float, default=1800)
    parser.add_argument("--artifact-reserve", type=float, default=120)
    parser.add_argument("--allowed-skips", default=str(Path(__file__).with_name("Wp01AllowedSkips.json")))
    args = parser.parse_args()
    try:
        return run_device(args)
    except (GateError, OSError, ValueError) as error:
        message = "INFRA  " + str(error)
        print(message, file=sys.stderr)
        out = Path(args.out)
        out.mkdir(parents=True, exist_ok=True)
        (out / "summary.txt").write_text(message + "\n", encoding="utf-8")
        (out / "Wp01-results.json").write_text(json.dumps({"schema_version": 1, "success": False,
                                                         "errors": [str(error)]}) + "\n", encoding="utf-8")
        return 1


if __name__ == "__main__":
    sys.exit(main())
