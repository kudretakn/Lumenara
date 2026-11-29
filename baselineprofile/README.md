# S2 baseline/startup profile candidates

Automatic generation is disabled. AGP **does consume** the existing handwritten
`app/src/main/baseline-prof.txt` and dependency-provided library profiles.
The hand rules are coarse bootstrap inputs, not measured coverage evidence; S2
leaves them intact. `app/src/main/startup-prof.txt` contains only a comment and
`dexLayoutOptimization=false`: startup DEX layout optimization is disabled.
ProfileInstaller remains enabled. An embedded profile, a written ART profile and
compiled code are three different states. Rule counts alone establish none of
the latter two or the useful coverage of the packaged, R8-rewritten result.

## Explicit emulator-only generation

Never generate profiles or run this comparison on a physical device. This package
has no TV operations. Only a disposable **API36 Android TV x86_64 emulator** is
permitted. Ordinary test, lint, debug, QA and release builds exclude the producer
and require no device. `automaticGenerationDuringBuild=false` stays unchanged.

Settings include the producer only with `-Pwp20.generateProfiles=true` or the
restricted, device-free dependency bootstrap described in
[Wp20Build.md](../gradle/Wp20Build.md). The generation flag runs
`Wp20ProfileGate.py` before project configuration. It requires an explicit
`ANDROID_SERIAL`, an exact allowlist entry, an online boot-complete QEMU emulator,
API36, primary ABI x86_64 and Leanback. Every target query specifies `adb -s` and
has a 15-second timeout. There is no USB/IP device, wildcard or API fallback.

The reviewed allowlist is `Wp20EmulatorSerials.txt`, currently **emulator-5580**.
`S2Fixture.requireEmulator` independently requires that same exact serial, QEMU,
API, ABI and TV feature before starting the fixture or either benchmark arm.
Changing the allowed emulator requires reviewing both checks. `S2Run.py` also
rejects any additional attached device, including offline entries, so a connected
Gradle task cannot fan out onto a physical device. Do not launch other devices
while the job runs. Use a new AVD for each collection; never clear/uninstall an
existing installation to prepare it.

## Fixture and journeys

`BaselineProfileGenerator.startupAndBrowse` requires fresh Setup, adds a source
through the real M3U UI, and seeds real history through brief local playback.
`S2Fixture` runs MockWebServer bound to loopback port **18762**, serving 48 live
entries, one movie and a two-episode series. The source uses HTTP compatibility
explicitly; no production HTTP policy changes. Three recent channels cover a PNG
success, HTTP404 terminal fallback and missing-address fallback. A movie and an
unfinished episode populate the movie/series resume shelf. VOD seeding waits for
advancing progress; Live seeding waits for a new first-frame event. Both resume
cards and the recent shelf must be found before collection begins. There is no
direct database or DataStore manipulation, schema change or production test hook.

Assets are synthetic: `S2Artwork.png` is a solid 64x36 RGB image;
`S2Fixture.mp4` is a silent 120-second, 160x90, 5fps H.264 baseline blue video.
The video can be reproduced with FFmpeg:

```sh
ffmpeg -f lavfi -i color=c=blue:s=160x90:r=5 -t 120 -c:v libx264 \
  -profile:v baseline -pix_fmt yuv420p -an -movflags +faststart -map_metadata -1 \
  baselineprofile/src/main/assets/S2Fixture.mp4
```

Collections have separate prefixes:

- `Wp20Startup`: cold launch of the populated source, actual focused Hub Live
  navigation, populated recent shelf and `startup_hub_full_draw`, which waits for
  terminal visible artwork outcomes. Only this collection sets
  `includeInStartupProfile=true`. Fixture import/history playback is outside it.
- `Wp20Browse`: a short Live grid/DPAD journey, Movies grid/details, populated
  Search results and Hub return. `includeInStartupProfile=false` keeps browse-only
  methods out of the startup-layout candidate. Shared cold-path methods can appear
  in both baseline collections.

Both collections require strict stability. Missing controls, history, focus,
artwork outcomes or journeys fail the invocation; none is logged-and-skipped.
The server stays alive throughout each collection/comparison session. The fixed
loopback address survives the optimized APK replacement and both benchmark arms.
A first served success and HTTP error are required during seeding; later launches
retain normal app image caches. The full-draw marker establishes the app's terminal
draw diagnostic, not independently verified display presentation.

## Candidate storage and safe runner

Pinned plugin **1.5.0** requires `saveInSrc=true` when automatic generation is off.
With `mergeIntoMain=true` and the **default** output directory, generated files go
to `app/src/main/generated/baselineProfiles/{baseline-prof,startup-prof}.txt`.
They do not replace the hand-kept `app/src/main/{baseline-prof,startup-prof}.txt`.
A later build can consume both source directories; leaving candidates there
changes ordinary build inputs. No explicit `baselineProfileOutputDir` is set.
Collection intermediates are redirected to
`build/wp20-profile-candidates/<module>/` by the existing opt-in configuration.

Prefer the guarded runner on a fresh disposable emulator/workspace:

```sh
ANDROID_SERIAL=emulator-5580 python3 -B scripts/perf/S2Run.py \
  --output /tmp/s2-profile --source-sha FULL_40_CHARACTER_GIT_SHA \
  --ci-run-url https://github.com/OWNER/REPO/actions/runs/RUN_ID
```

The runner refuses stale candidate/build/output directories, passes the host gate,
logs `:app:tasks --all | grep -i baselineprofile` before collection (using the same
WP20 opt-in flags), collects with `:app:generateBaselineProfile`, copies candidates/raw profiles
and logs to the artifact directory, then builds the optimized comparison APK.
It removes generated source candidates in `finally`, including on failures and
normal timeout termination, and restores/checks the two hand files. Forced host
termination may prevent cleanup: inspect the generated directory after any abrupt
stop before ordinary builds. No runner operation commits, pushes or promotes rules.

For collection alone, after dependency bootstrap, the command is:

```sh
ANDROID_SERIAL=emulator-5580 ./gradlew --no-configuration-cache \
  --dependency-verification=strict -Pwp20.generateProfiles=true \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.lumenara.baselineprofile.BaselineProfileGenerator \
  :app:generateBaselineProfile
```

This direct command leaves source candidates in place: archive and remove only the
generated directory before ordinary builds. Plugin 1.5.0 registers the aggregate
`generateBaselineProfile` when `mergeIntoMain=true`: its consumer task registration
uses an empty variant suffix and the `main` source folder. It does not register
`generateReleaseBaselineProfile` in this configuration. The aggregate merges enabled
producer variants, so its candidates can include QA journeys as well as release.
The full task listing is retained in `baseline-profile-tasks.log`; the filtered
listing is printed to CI output and prepended to `generation.log`.
The non-minified release-derived collection APK retains
emulator native libraries; its performance is not release evidence.

## Opt-in CI and compilation comparison

Manually dispatch **Android CI** with `s2_baseline_profile=true`. Only that event
and boolean enable the new `baseline-profile` job; pull requests and pushes never
enable it. Existing jobs and required checks are unchanged. The job uses the same
API36 TV image, 1080p profile, 3GB RAM, 2GB disk, SwiftShader, animation settings
and 900-second boot timeout as the existing device jobs; the runner's explicit
[`emulator-port`](https://github.com/ReactiveCircus/android-emulator-runner/blob/v2/action.yml)
input selects the allowlisted 5580 port. Collection/comparison has a 30-minute
outer timeout; any crash, hang, missing result or failed compilation check fails.
Artifacts are uploaded even on failure, and no workflow step commits changes.
The existing `scripts/test-results/Wp01ReleaseGate.py` rejects **every skipped CI
job**, so it needs a lead-owned reviewed exception for this optional job before
normal runs can be used for publication. That release-gate change is outside S2
ownership and is deliberately deferred; existing required jobs are unchanged.

The existing catalog, producer locks and verification metadata already include
`androidx.benchmark:benchmark-macro-junit4:1.5.0` (and macro/common/traceprocessor
transitives) and `com.squareup.okhttp3:mockwebserver:4.12.0`. No dependency/version,
lock or checksum changes are needed for S2. Strict locking/verification stays on.
If resolution exposes a missing artifact/configuration, the lead must verify and
bootstrap its real evidence; never disable verification or hand-edit a lock.

`S2StartupComparisonTest` runs separately after collection, using the plugin's
**benchmarkRelease** app and producer APKs. The app inherits release R8 and resource
shrinking, is non-debuggable/profileable, is signed by the plugin's CI debug key
when release has no signing configuration, and retains emulator native libraries.
It is an explicit **x86_64 experiment artifact**, not a shipping ARM release.
The pinned plugin names the release benchmark variant `benchmarkRelease`, so the
assembly tasks remain `:app:assembleBenchmarkRelease` and
`:baselineprofile:assembleBenchmarkRelease`. Its connected instrumentation task is
`:baselineprofile:connectedBenchmarkReleaseAndroidTest` (device + variant +
`AndroidTest`). S2 deliberately invokes that producer APK's instrumentation via
serial-scoped `adb shell am instrument` after installation to preserve the fixture.
The runner requires a nonempty R8 mapping, manifest identity, packaged baseline
and x86_64 ABI, then installs with `-r` to preserve the fixture. It never compares
collection or QA timings. Both arms use the exact same installed APK/DEX, signing,
resources, source/history and ABI selection. Only compilation mode changes:

1. `aColdNone`: `CompilationMode.None`, ten process-cold launches.
2. `bColdRequiredProfile`: `Partial(BaselineProfileMode.Require, warmupIterations=0)`,
   ten process-cold launches. Missing installation/compilation fails Macrobenchmark.

Before **every** measured launch, the test records the app's existing dexopt block
and requires verify/run-from-apk for None or speed-profile for Partial. These statuses
verify the requested compilation mode, not method-level coverage. Only the
`EMULATOR` benchmark warning is suppressed. There are no generic failure suppressions.
The order is fixed and ART resets occur per arm; retained JIT/cache effects within
an arm, image cache and order/thermal noise still need lead review and repeated,
order-reversed experiments. The job does not claim a randomized causal speed result.

`S2StartupComparison.json` retains raw samples, n, nearest-rank p50/p95/max for
Macrobenchmark `timeToInitialDisplayMs` and separately the existing app
full-Hub process-age draw diagnostic. The latter is not independently verified
presentation, and there is no reportFullyDrawn-based full-display claim. JSON also
binds the APK SHA/source/CI URL, compilation evidence and experiment limitations.
`S36ProfileInspect.json` inventories that exact optimized APK's packaged profiles,
manifest, signature, R8 mapping and processing log. Raw benchmark JSON/Perfetto
traces, per-launch compilation text, candidates, raw collection rules, APK and
logs remain artifacts. Missing/duplicate samples/evidence fail reporting.

The merged profile includes hand, library and generated inputs: None versus Require
measures useful **merged-profile compilation**, not the incremental value of just
the generated rules. Startup layout remains disabled in both arms; measure layout
separately in a later controlled experiment. Do not promote merely because a
candidate has many rules or an embedded profile asset.

## Review and validation

No candidate is generated, measured or retained by this implementation change.
Installed/compiled state and exact packaged coverage remain unmeasured until the
lead runs the emulator job or supplies an existing APK for offline inspection.
Inspect R8 rewriting and startup-vs-browse raw candidates before retaining rules.
The job's emulator timing is mechanism evidence; it makes no ARM32 speed claim.
Promotion also needs the lead's same-release frame/CPU/PSS and regression review
under [common.md](../docs/perf/common.md), with startup layout isolated separately.
API28 behavior QA remains the existing lead/CI smoke check. This package performs
no physical-device operation, compilation reset or profile generation.

Device-free checks (no Gradle or device):

```sh
python3 -B -m unittest discover -s scripts/perf -p 'S2*Test.py' -v
python3 -B -m unittest discover -s app/src/test/python -p 'Wp20ProfileGateTest.py' -v
python3 -B -m unittest discover -s scripts/perf -p 'S36*Test.py' -v
```

Lead execution is still required to compile the Kotlin producer and run its gated
collection/comparison. References: [profile configuration](https://developer.android.com/topic/performance/baselineprofiles/configure-baselineprofiles),
[baseline versus startup profiles](https://developer.android.com/topic/performance/baselineprofiles/difference-baseline-startup).
