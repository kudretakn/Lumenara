#!/usr/bin/env python3
"""Fail-closed summary of the S2 emulator-only, single-APK compilation experiment."""
import argparse
import hashlib
import json
import math
import re
from pathlib import Path

ARMS = {"none": "aColdNone", "required-profile": "bColdRequiredProfile"}


def distribution(values):
    if len(values) < 10 or any(isinstance(v, bool) or not isinstance(v, (int, float))
                              or not math.isfinite(v) or v <= 0 for v in values):
        raise ValueError("S2 requires n>=10 finite positive timing samples in each arm")
    ordered = sorted(values)
    return {"n": len(values), "p50_ms": ordered[math.ceil(len(values) * .50) - 1],
            "p95_ms": ordered[math.ceil(len(values) * .95) - 1], "max_ms": max(values),
            "samples_ms": values, "percentile_method": "nearest-rank"}


def summarize(root, apk, source_sha, ci_url):
    records = []
    for path in Path(root).rglob("*benchmarkData.json"):
        records.extend(json.loads(path.read_text())["benchmarks"])
    arms = {}
    for arm, method in ARMS.items():
        matches = [r for r in records if r.get("className", "").endswith("S2StartupComparisonTest")
                   and r.get("name") == method]
        if len(matches) != 1:
            raise ValueError("S2 missing/duplicate benchmark record: " + method)
        initial = distribution(matches[0]["metrics"]["timeToInitialDisplayMs"]["runs"])
        full_paths = list(Path(root).rglob("S2-full-hub-" + arm + ".jsonl"))
        compilation_paths = list(Path(root).rglob("S2-compilation-" + arm + ".txt"))
        if len(full_paths) != 1 or len(compilation_paths) != 1:
            raise ValueError("S2 missing/duplicate full-Hub or compilation evidence: " + arm)
        full_rows = [json.loads(row) for row in full_paths[0].read_text().splitlines()]
        if [row["iteration"] for row in full_rows] != list(range(initial["n"])):
            raise ValueError("S2 full-Hub iterations do not match Macrobenchmark")
        compilation = compilation_paths[0].read_text()
        if [int(i) for i in re.findall(r"^iteration=(\d+)$", compilation, re.M)] != list(range(initial["n"])):
            raise ValueError("S2 compilation evidence does not cover every launch")
        blocks = re.split(r"^iteration=\d+\n", compilation, flags=re.M)[1:]
        statuses = re.findall(r"\[status=([^]]+)]", compilation)
        if any(not re.findall(r"\[status=([^]]+)]", block) for block in blocks):
            raise ValueError("S2 missing compilation status for a launch")
        allowed = {"speed-profile"} if arm == "required-profile" else {"verify", "run-from-apk"}
        if not statuses or not set(statuses) <= allowed:
            raise ValueError("S2 wrong compilation status: " + arm)
        arms[arm] = {"initial_display": initial,
                     "full_hub_draw_diagnostic": distribution([row["fullHubProcessMs"] for row in full_rows]),
                     "compilation_statuses": sorted(set(statuses)),
                     "compilation_evidence_sha256": hashlib.sha256(compilation.encode()).hexdigest()}
    return {"schema_version": 1, "source_sha": source_sha, "ci_run_url": ci_url,
            "apk_sha256": hashlib.sha256(Path(apk).read_bytes()).hexdigest(),
            "variant": "benchmarkRelease (release-derived R8/resource shrinking, x86_64 experiment)",
            "startup_mode": "COLD", "emulator": "API36 Android TV x86_64 emulator-5580",
            "controlled_variable": "CompilationMode.None vs Partial(Require, warmupIterations=0), one installed APK",
            "startup_dex_layout_optimization": False, "arms": arms,
            "limits": ["Emulator timings do not predict ARM32 TV speed.",
                       "Full-Hub process-age draw is an app diagnostic, not independently verified presentation.",
                       "Profile includes merged hand, dependency and generated rules; this does not isolate candidate-only benefit.",
                       "First-post-install latency, CPU15, warm starts and PSS are unmeasured.",
                       "ART reset is per arm; retained JIT/cache effects within each arm require review/repeated order-reversed runs."]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--results", required=True, type=Path)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--ci-run-url", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    report = summarize(args.results, args.apk, args.source_sha, args.ci_run_url)
    args.output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
