#!/usr/bin/env python3
"""Inspect an existing shipping APK and host profile evidence; never contacts a device.

No Gradle, adb, profile generation, installation, or compilation is invoked. Optional
Android SDK tools run with fixed read-only arguments. A packaged profile is not
proof of ART installation/compilation, coverage, or startup DEX layout optimization.
See S36README.md for evidence requirements and examples.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile


DEX = re.compile(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex")
RULE = re.compile(r"[HSP]*L([^;]+);(?:->.*)?")
ANDROID = "{http://schemas.android.com/apk/res/android}"
GROUPS = {
    "app": "dev/lumenara/tv/",
    "designsystem": "dev/lumenara/design/",
    "data": "dev/lumenara/data/",
    "compose_ui": "androidx/compose/ui/",
    "compose_foundation": "androidx/compose/foundation/",
    "tv_material": "androidx/tv/material3/",
    "coil": "coil/",
}


def digest(path):
    value = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(chunk)
    return value.hexdigest()


def evidence(path):
    return {"sha256": digest(path), "bytes": Path(path).stat().st_size}


def inspect_apk(path):
    result = evidence(path)
    profiles = {}
    dex = []
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        if len(names) != len(set(names)):
            raise ValueError("duplicate ZIP entries in APK")
        if "AndroidManifest.xml" not in names or "classes.dex" not in names:
            raise ValueError("APK requires AndroidManifest.xml and classes.dex")
        result["abis"] = sorted({name.split("/")[1] for name in names
                                 if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name)})
        result["manifest_sha256"] = hashlib.sha256(apk.read("AndroidManifest.xml")).hexdigest()
        for name in sorted(names):
            if DEX.fullmatch(name):
                with apk.open(name) as stream:
                    header = stream.read(112)
                if len(header) < 112 or not re.fullmatch(rb"dex\n[0-9]{3}\x00", header[:8]):
                    raise ValueError("invalid DEX header")
                dex.append({"name": name, "bytes": apk.getinfo(name).file_size,
                            "header_checksum_hex": header[8:12][::-1].hex()})
        for name, magic in (("baseline.prof", b"pro\x00"), ("baseline.profm", b"prm\x00")):
            entry = "assets/dexopt/" + name
            if entry not in names:
                profiles[name] = {"status": "absent"}
                continue
            data = apk.read(entry)
            valid = len(data) >= 8 and data[:4] == magic and bool(re.fullmatch(rb"[0-9]{3}\x00", data[4:8]))
            profiles[name] = {"status": "header_recognized" if valid else "invalid_header",
                              "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest(),
                              "format_version": data[4:7].decode("ascii") if valid else None,
                              "body_validation": "unmeasured"}
    result.update(dex=dex, embedded_profiles=profiles)
    return result


def mapping_classes(text):
    """R8 class mapping only; member lines cannot change namespace attribution."""
    classes = {}
    for line in text.splitlines():
        match = re.fullmatch(r"([^\s]+) -> ([^\s]+):", line)
        if match:
            classes[match[2].replace(".", "/")] = match[1].replace(".", "/")
    return classes


def profile_rules(text, mapping=None):
    """Count decoded text rules, not methods compiled or complete UI-path coverage."""
    mapping = mapping or {}
    counts = dict.fromkeys(GROUPS, 0)
    total = startup = unrecognized = other = 0
    for line in text.splitlines():
        rule = line.split("#", 1)[0].strip()
        if not rule:
            continue
        match = RULE.fullmatch(rule)
        if not match:
            unrecognized += 1
            continue
        total += 1
        startup += int("S" in rule[:rule.index("L")])
        original = mapping.get(match[1], match[1])
        group = next((key for key, prefix in GROUPS.items() if original.startswith(prefix)), None)
        if group is None:
            other += 1
        else:
            counts[group] += 1
    return {"recognized_rule_count": total, "s_flag_rule_count": startup,
            "namespace_rule_counts": counts, "other_namespace_rules": other,
            "unrecognized_lines": unrecognized,
            "meaning": "decoded text rule inventory; not ART coverage or startup layout evidence"}


def run_host(tool, args, run=subprocess.run):
    result = run([str(tool), *args], capture_output=True, text=True, timeout=60, check=False)
    if result.returncode != 0:
        # Tool stderr can include arbitrary paths/manifest content; do not copy it to the report.
        raise ValueError("host inspection tool failed (exit %s)" % result.returncode)
    return result.stdout


def signing(path, tool, run=subprocess.run):
    output = run_host(tool, ["verify", "--verbose", "--print-certs", str(path)], run)
    certs = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", output, re.M)
    if not certs:
        raise ValueError("apksigner returned no signer certificate SHA-256")
    return {"status": "verified", "certificate_sha256": sorted({cert.lower() for cert in certs})}


def manifest(path, tool, run=subprocess.run):
    output = run_host(tool, ["manifest", "print", str(path)], run)
    root = ET.fromstring(output)
    app = root.find("application")
    if app is None:
        raise ValueError("APK manifest has no application")
    installer = any(element.get(ANDROID + "name") == "androidx.profileinstaller.ProfileInstallerInitializer"
                    for element in app.iter("meta-data"))
    return {"status": "inspected_from_apk", "application_id": root.get("package"),
            "version_code": root.get(ANDROID + "versionCode"),
            "version_name": root.get(ANDROID + "versionName"),
            "debuggable": app.get(ANDROID + "debuggable", "false"),
            "profileinstaller_initializer_declared": installer,
            "meaning": "declaration does not establish profile write or compilation"}


def source_configuration(root):
    """Narrow inventory of current inputs; do not infer final packaging from source."""
    root = Path(root)
    script = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
    # Current checked-in configuration uses literal assignments. Unknown stays unknown.
    flags = {}
    for name in ("automaticGenerationDuringBuild", "saveInSrc", "mergeIntoMain", "dexLayoutOptimization"):
        match = re.search(r"^\s*" + name + r"\s*=\s*(true|false)\s*$", script, re.M)
        flags[name] = match[1] == "true" if match else None
    output_dir = re.search(r'^\s*baselineProfileOutputDir\s*=\s*"([^"]+)"\s*$', script, re.M)
    baseline = profile_rules((root / "app/src/main/baseline-prof.txt").read_text(encoding="utf-8"))
    startup = profile_rules((root / "app/src/main/startup-prof.txt").read_text(encoding="utf-8"))
    readme = (root / "baselineprofile/README.md").read_text(encoding="utf-8")
    conflicts = []
    if baseline["recognized_rule_count"] and "have been removed" in readme:
        conflicts.append("README says handwritten rules removed; app main baseline contains rules")
    if output_dir is None and 'baselineProfileOutputDir="."' in readme:
        conflicts.append("README claims explicit main output directory; build uses plugin default")
    return {"literal_flags": flags, "explicit_output_directory": output_dir[1] if output_dir else None,
            "main_baseline": baseline, "main_startup": startup, "documentation_conflicts": conflicts,
            "meaning": "source inputs only; inspect the exact shipping APK separately"}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--ci-run-url", required=True)
    parser.add_argument("--repo", type=Path, help="also inventory checked-out profile configuration")
    parser.add_argument("--apksigner", type=Path, help="SDK apksigner executable; verifies existing APK")
    parser.add_argument("--apkanalyzer", type=Path, help="SDK apkanalyzer executable; reads packaged manifest")
    parser.add_argument("--decoded-profile", type=Path, help="host-decoded profile from this APK, never a TV dump")
    parser.add_argument("--decoded-profile-apk-sha256", help="explicit APK association for host-decoded evidence")
    parser.add_argument("--mapping", type=Path, help="matching release R8 mapping.txt")
    parser.add_argument("--profile-processing-output", type=Path, help="matching CI profile-processing log")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    if not re.fullmatch(r"[0-9a-fA-F]{40}", args.source_sha):
        parser.error("--source-sha requires the full 40-character Git SHA")
    if bool(args.decoded_profile) != bool(args.decoded_profile_apk_sha256):
        parser.error("decoded profile requires both file and explicit APK SHA-256 association")
    try:
        inputs = [args.apk, args.decoded_profile, args.mapping, args.profile_processing_output]
        if args.output and args.output.resolve() in {path.resolve() for path in inputs if path}:
            raise ValueError("output must not overwrite an evidence input")
        apk = inspect_apk(args.apk)
        report = {"schema_version": 1, "apk": apk, "source_sha": args.source_sha.lower(),
                  "ci_run_url": args.ci_run_url,
                  "signature": signing(args.apk, args.apksigner) if args.apksigner else {"status": "unmeasured"},
                  "manifest": manifest(args.apk, args.apkanalyzer) if args.apkanalyzer else {"status": "unmeasured"},
                  "decoded_profile": {"status": "unmeasured"},
                  "startup_layout": {"status": "unmeasured", "reason": "baseline S flags do not prove DEX layout optimization"},
                  "device_profile_written": {"status": "unmeasured"},
                  "device_profile_compiled": {"status": "unmeasured"}}
        if args.decoded_profile:
            if args.decoded_profile_apk_sha256.lower() != apk["sha256"]:
                raise ValueError("decoded profile APK SHA-256 association mismatch")
            if apk["embedded_profiles"]["baseline.prof"]["status"] != "header_recognized":
                raise ValueError("decoded evidence requires an embedded baseline profile with a recognized header")
            mapping = mapping_classes(args.mapping.read_text(encoding="utf-8")) if args.mapping else {}
            report["decoded_profile"] = {
                "status": "host_text_inspected", **evidence(args.decoded_profile),
                "apk_association": "operator supplied SHA matches; preserve decoder command/output separately",
                **profile_rules(args.decoded_profile.read_text(encoding="utf-8"), mapping)}
        for name in ("mapping", "profile_processing_output"):
            path = getattr(args, name)
            report[name] = evidence(path) if path else {"status": "unmeasured"}
        if args.repo:
            report["source_configuration"] = source_configuration(args.repo)
        encoded = json.dumps(report, indent=2, sort_keys=True) + "\n"
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(encoded, encoding="utf-8")
        else:
            sys.stdout.write(encoded)
        return 0
    except (OSError, ValueError, zipfile.BadZipFile, ET.ParseError, subprocess.SubprocessError) as error:
        print("S36 profile inspection failed: " + str(error), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
