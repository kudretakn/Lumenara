# S36 — artwork attribution and shipping profile evidence

This work adds measurement support. It makes no startup speed claim. Use the
draw/presentation and CPU measurement contract in [common.md](../../docs/perf/common.md).
Ordinary builds remain device-free; this tool never invokes Gradle or adb.

## Artwork evidence

Browse emits `s36_artwork_{channel,resume,navigation}_address_{ready,missing,error,cancelled}`
through the existing `LumenaraPerf` logger, with elapsed `ms` per resolver. Only
those literal surface/outcome labels are emitted; addresses, titles, IDs and
exception text are excluded. Timing starts **after** `awaitFirstDraw()`, so it
excludes time blocked on the shelves. It includes resolver suspension, including
repository address decryption/first key unwrap when those occur in that call.
Overlapping resolvers have independent start times. Count events per fixed label;
do not add their elapsed durations as CPU or serial wall time. Lazy-prefetched
surfaces may resolve too; these counts are not a visible-surface inventory.

`ready` means an address exists. It cannot establish a cache hit, HTTP request,
decode, image success or terminal draw. A `missing` result is an address outcome,
not evidence that its fallback has been presented. Cancellation propagates and
does not become a missing/error fallback. Existing `startup_image_loader_ready`
and `startup_hub_artwork_draw`/`startup_hub_full_draw` markers retain their meaning;
the last two record drawing, and require independent presentation evidence.

Further hooks require ownership of `Artwork.kt`, `LumenaraApp.kt` and
`Wp05HubChannelArtwork.kt`. Add fixed-label request outcomes at the outer artwork
interceptor (including early HTTP-policy/session-error exits), and Coil events
for fetch/decode attempts with decoded pixel dimensions. Track final request
outcomes separately from internal attempts: seven-day expiry currently calls
`chain.proceed` once to decode a disk hit, then discards it and calls it again
with write-only cache policies. Two decode attempts can belong to one terminal
request. Memory hits should continue to avoid disk access. Any retention fix needs
explicit memory-hit, fresh-disk, expired-disk, network/error and permission-key
regressions; no fix is claimed here. Per-surface success/error/missing **draw**
hooks must run after content draw, reset on request identity changes, exclude
offscreen surfaces, and keep Compose state publication on Main after traversal.

## Inspect the exact shipping APK offline

The lead supplies the actual signed release APK and matching CI artifacts. Example
command (instructions only; substitute actual paths and full source identity):

```sh
python3 scripts/perf/S36ProfileInspect.py /path/to/ci-signed-release.apk \
  --source-sha FULL_40_CHARACTER_GIT_SHA --ci-run-url https://ci.example/run/123 \
  --repo . --apksigner /path/to/sdk/build-tools/VERSION/apksigner \
  --apkanalyzer /path/to/sdk/cmdline-tools/VERSION/bin/apkanalyzer \
  --mapping /path/to/ci/mapping.txt \
  --profile-processing-output /path/to/ci/profile-processing.log \
  --output /tmp/s36-shipping-profile.json
```

The report records APK SHA/bytes/ABIs, DEX header checksums, packaged manifest
digest and profile asset SHA/bytes/header versions. A recognized profile header
does **not** validate its body. Supplied SDK tools verify the APK signature and
read the packaged manifest, including version and ProfileInstaller initializer
declaration. Missing SDK tools leave those fields unmeasured. A failed supplied
tool fails inspection. Artifact source SHA and CI URL are operator assertions;
the inspector cannot independently prove their connection to the APK.

If host tooling can decode the embedded profile against that APK, preserve its
command/output, then add `--decoded-profile /path/to/host-decoded.txt` and
`--decoded-profile-apk-sha256 EXACT_APK_SHA256`. Never use a TV-generated/dumped
profile. The inspector checks the supplied SHA association and inventories text
rules by app/designsystem/data/Compose/TV Material/Coil namespace, using the
supplied R8 class mapping when present. This is an inventory, not proof that
every costly path is covered. Without mapping, obfuscated app classes can fall
under `other_namespace_rules`. Missing decoded evidence stays unmeasured;
unrecognized lines are counted rather than silently treated as rules. Mapping
and processing-output hashes bind the retained files to the report, but their
same-build provenance still needs lead review.

With `--repo`, source inspection reports the two current documentation conflicts:
handwritten app rules exist despite the README saying removed; the build uses
the plugin's default generated directory despite the README claiming an explicit
main output directory. Correct `baselineprofile/README.md` to describe the actual
inputs/output before any experiment. Both automatic generation and startup layout
optimization remain disabled. Baseline `S` flags do not prove separate startup
layout optimization. Dependency profiles must be inspected in the packaged APK.

The current producer's empty history/artwork fixture and Hub-navigation wait do
not establish populated shelves or terminal artwork coverage. Its owner should
add deterministic local artwork and saved recent/resume history, require actual
populated and focusable shelves plus success/error fallback drawing, and keep
browse-only journeys outside startup collection. Retain the existing explicit
API36 x86_64 TV emulator serial allowlist and host/instrumentation checks.
Do not generate or promote a candidate as part of this offline inspection.

## Device and experiment follow-up (lead/owner only)

For an optional TV observation, retain only the app's ARM dexopt entry from
`dumpsys package dexopt`, and version/update fields from
`dumpsys package dev.lumenara.tv`. Existing narrowly filtered ProfileInstaller
logs may be inspected without clearing logcat; absence of logs proves nothing.
Missing permissions/output stay unmeasured. A profile write and ART compilation
are separate facts. `speed-profile` alone proves neither complete coverage nor
installer provenance. Delayed installation cannot accelerate the first Hub
that already finished. Retained runtime-learned profiles/dex metadata can also
affect later launches. The inspector leaves both device states unmeasured.

Do not reset compilation, clear/save/dump profiles, signal the process, force
compilation, root, instrument or generate profiles on the TV. Compare the first
normal post-upgrade launch separately from later launches after ordinary
idle/charging optimization, recording available dexopt state each time. That is
observational evidence. Controlled profile/no-profile work belongs on disposable
emulators using the same optimized release/R8/resource/ABI configuration with
the candidate profile as the controlled variable. Collection and QA performance
do not establish shipping ARM32 gains. Promotion needs the shared five-cold/
five-warm protocol, external full-frame agreement and complete CPU15 evidence.

Run the device-free inspector tests without Gradle:

```sh
python3 -m unittest discover -s scripts/perf -p 'S36*Test.py' -v
```
