#!/usr/bin/env python3
"""Fail the required device check unless every WP10 build/device dependency passed."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parent / "test-results"))
from Wp01Shards import verify_shards


REQUIRED = {"build", "optimized-build", "debug-device", "qa-smoke"}
SHARD_PATTERN = "android-tv-debug-api36-s*"
DOWNLOAD_RETRY_DELAYS = (10, 10, 10)


def read_reports(root, count, run_id=None, repository=None):
    """Retry only report-count mismatches; never retry a shard's test verdict."""
    with tempfile.TemporaryDirectory(prefix="wp10-shards-") as folder:
        for attempt in range(len(DOWNLOAD_RETRY_DELAYS) + 1):
            download_error = None
            if attempt:
                delay = DOWNLOAD_RETRY_DELAYS[attempt - 1]
                print(f"Shard report count mismatch; retry download {attempt}/"
                      f"{len(DOWNLOAD_RETRY_DELAYS)} after {delay}s", flush=True)
                time.sleep(delay)
                # A fresh snapshot prevents stale reports from hiding missing artifacts.
                root = Path(folder) / str(attempt)
                root.mkdir()
                try:
                    subprocess.run(["gh", "run", "download", str(run_id), "--repo", repository,
                                    "--pattern", SHARD_PATTERN, "--dir", str(root)],
                                   check=True, timeout=120)
                except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                    download_error = error
                    print(f"Shard download failed: {error}", flush=True)
            artifacts = sorted(path.name for path in root.iterdir() if path.is_dir()) if root.exists() else []
            paths = sorted(root.rglob("Wp01-results.json"))
            print(f"Shard artifacts found (attempt {attempt + 1}): {artifacts}", flush=True)
            print(f"Shard reports found ({len(paths)}/{count}): "
                  f"{[str(path.relative_to(root)) for path in paths]}", flush=True)
            if download_error is None and len(paths) == count:
                return [json.loads(path.read_text(encoding="utf-8")) for path in paths]
            if not run_id or attempt == len(DOWNLOAD_RETRY_DELAYS):
                raise ValueError("Missing or extra shard reports" +
                                 ("; final download failed" if download_error else ""))


def verify(needs):
    if not isinstance(needs, dict) or set(needs) != REQUIRED:
        raise ValueError("device must depend on exactly: " + ", ".join(sorted(REQUIRED)))
    failed = [name for name, job in needs.items()
              if not isinstance(job, dict) or job.get("result") != "success"]
    if failed:
        raise ValueError("Required builds/device matrix failed, skipped or cancelled: " + ", ".join(sorted(failed)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shard-reports", type=Path, default=Path("device-shards"))
    parser.add_argument("--num-shards", type=int, default=3)
    parser.add_argument("--download-run-id", help="Re-download this run's shards on count mismatch")
    parser.add_argument("--repository", help="Repository owning --download-run-id")
    args = parser.parse_args()
    if args.download_run_id and not args.repository:
        parser.error("--download-run-id requires --repository")
    try:
        verify(json.loads(os.environ["WP10_NEEDS"]))
        reports = read_reports(args.shard_reports, args.num_shards,
                               args.download_run_id, args.repository)
        tests = verify_shards(reports, args.num_shards)
    except (KeyError, ValueError, OSError) as error:
        print("WP10 device gate rejected: " + str(error), file=sys.stderr)
        return 1
    print("All builds, API28/2 GiB debug + QA and API36 debug + QA passed; "
          + str(tests) + " tests covered across " + str(args.num_shards) + " debug shards")
    return 0


if __name__ == "__main__":
    sys.exit(main())
