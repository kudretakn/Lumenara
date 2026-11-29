# WP05 — Hub drawing and repeatable release measurement

Target: Mi Box 4, Android 9/API28, 2 GB RAM, 39,682 catalog items. This package changes measurement meaning and artwork correctness; it makes no measured speed claim. The binding protocol is the re-architecture plan, sections 3–5.

Use only CI-signed release APKs, the existing application ID/certificate and increasing versionCode. Install upgrades with `install -r` through the lead's normal release process. Never uninstall, clear data/cache, downgrade, generate profiles, run instrumentation or inject process interruption on the owner's TV. Fixtures and instrumentation run on emulators only. Keep source credentials, URLs and content titles out of capture notes/logs. Do not refresh sources during playback measurements.

## Draw contract

All `startup_hub_*_draw` events carry `process_ms` (process birth to draw), `uptime_ms`, `draw_ns` and `frame_vsync_ns`. `draw_ns` and vsync use the monotonic clock, not host wall time. These events execute after content drawing and are **draw recording**, not compositor presentation timestamps. Correlate the actual-vsync timestamp with external release frame evidence; do not subtract unrelated clocks.

`frame_vsync_ns` comes from the main-thread `Choreographer.FrameCallback.doFrame` timestamp, captured before traversal. The callback runs each vsync while foreground frame observation is active and is removed on stop; include its overhead in comparisons. A draw before the first callback has timestamp zero and leaves frame agreement unmeasured. No hidden Choreographer getter or JankStats dependency is used.

| Event | Meaning |
|---|---|
| `startup_hub_shell_first_draw` | Navigation shell; counts/shelves/images may still load. |
| `startup_hub_first_draw`, `startup_hub_shelves_draw` | Source-scoped recent/resume results, including empty results, composed and drawn. The legacy name releases the existing first-draw gate. |
| `startup_hub_counts_draw` | Source-scoped LIVE/MOVIE/SERIES counts drawn (zero is a result, null is loading). |
| `startup_hub_local_draw` | Shelves + counts drawn, with actual focus inside the Hub. |
| `startup_hub_artwork_draw` | All currently visible image surfaces have drawn success or a real missing/error fallback. Address resolution, loader setup, HTTP/decode and loading text are pending. Offscreen lazy-prefetch tiles do not block. |
| `startup_hub_full_draw` | Both local and artwork conditions in the same draw. This is the full-Hub marker. |

The shell/shelf gate stays independent of counts and artwork so the loader can initialize without a readiness deadlock. Image outcomes reset on request changes. The outer paging slot remains stable; its poster resolver/painter subtree resets for a new item or logo. Hub poster fallback uses the poster role (`w342` and the ordinary poster cache keys); real backdrops retain `w780`/`w1280`. Request permission remains part of both cache keys.

`ui_frames` is enabled in release and includes `FIRST_DRAW_FRAME`. It reports count, mean, maximum, bounded 1 ms upper-bound p50/p95 (10,000 ms overflow bucket), >32/>50 ms counts, first-draw count/maximum, frame budget and dropped callbacks. It emits when the foreground session stops. Dropped callbacks or missing first-frame evidence require external measurement; this summary alone does not prove presentation or startup acceptance. External gfxinfo keeps first-draw-flagged frames as well. The collector samples its bounded ring every 0.5 seconds and deduplicates frame timestamps, so a final dump does not silently discard initial frames. If the first-draw frame is still absent, its status remains unmeasured. Periodic adb/gfxinfo sampling has overhead: use identical capture conditions for comparisons and validate against the external trace.

## Capture one run

Python 3.9+ and adb are sufficient; no third-party Python packages. The tools do not install or alter app data. They verify that the supplied APK SHA-256 equals the installed base APK, capture fixed perf logs without clearing global logcat, collect external gfxinfo and bracket readable process counters using device uptime. Supply the certificate SHA-256 from CI/apksigner. `label` must identify the full source Git SHA and CI run URL; the artifact's own SHA is calculated automatically.

```sh
python3 scripts/perf/wp05_capture.py \
  --serial DEVICE --apk /path/to/ci-release.apk --output /tmp/wp05-B-cold-01 \
  --mode cold --label 'FULL_GIT_SHA CI_RUN_URL' \
  --certificate-sha256 CERT_SHA256 --catalog-items 39682 \
  --conditions 'same source/filter; display 60Hz; LAN; existing warm disk cache; thermal state noted'
```

Cold means force-stop/relaunch with retained data/cache. Warm means an already running process, HOME, then Activity foreground; use `--mode warm`. The capture ends with HOME to flush the release frame summary. An existing warm Home composition can retain one-shot stage markers; use the independent foreground event/presentation evidence for warm latency and do not report process age as warm latency. Warm counters report sample-to-sample CPU with its actual window; they are never startup CPU15.

Capture the old baseline before upgrading, then the new release; never reinstall the old APK over the upgrade. Obtain at least five process-cold and five warm runs per revision, fixed catalog, filters, display/network/cache conditions. Record the first post-upgrade run separately. Record ABI, certificate, versionCode, Android version, thermal state, counts, user-data checks and source Git SHA. Capture output contains APK bytes, decimal MB (10^6), binary MiB (2^20), SHA-256, external frames and actual CPU windows. Missing process-counter permissions remain `unmeasured`. If `getconf CLK_TCK` is absent, pass only a separately verified `--clock-ticks`; never guess it.

## External validation and CPU15

Use an Android9-compatible external sched/atrace capture spanning **before process birth through at least birth+15 s**, plus gfx/view/frame presentation evidence or an independently annotated display recording. Check trace buffer overflow/lost events. Retain the first heavy frame. Identify the first frame where shelves, counts, focus and visible success/error artwork are all presented; loading placeholders do not qualify. An image delayed past 1.5 s is a target failure, not a reason to rename full Hub. The marker must differ from that independently identified frame by at most one refresh interval. A gfxinfo histogram without visual/trace attribution cannot establish this check.

Save independent frame annotation as JSON (timestamps below are illustrative only):

```json
{"full_frame_vsync_ns":9000000000,"frame_interval_ns":16666667,"full_process_ms":1600,"evidence":"release-trace-and-annotated-frame artifact path"}
```

Use the **actual-vsync timestamp of the presented frame** (`FrameMetrics.VSYNC_TIMESTAMP`, or gfxinfo's `Vsync` column), from the same monotonic clock as the app, for marker comparison. This is the timestamp supplied to Choreographer frame callbacks; `IntendedVsync` can differ when Main is delayed. The external duration histogram still uses `IntendedVsync` through `FrameCompleted`, retaining that delay. `full_process_ms` must use presentation time relative to externally identified process birth; do not substitute the draw marker. If video is used, establish and retain its clock/frame alignment evidence.

The application `startup_cpu_diagnostic` begins at entry to Application.onCreate, emits `cpu_ms`, actual `window_ms`, `start_elapsed_ms`, and `origin=application_on_create`. It intentionally has no CPU15 label: super.onCreate is included but pre-Application CPU is absent, and coroutine delay may resume late.

For readable `/proc/PID/stat`, the cold collector uses **cumulative process user+system CPU**, including early startup and all threads, from process birth through its observed endpoint. It records endpoint uptime bounds and tick quantization. That observed window is not silently equated with exact CPU15. A denied or missing counter remains unmeasured. Use scheduler evidence for exact process-birth [0,15 s] acceptance. Export attributed running slices for **all app threads**, including short-lived startup threads, from the external trace:

```json
{"process_birth_ns":1000000000,"capture_start_ns":0,"capture_end_ns":17000000000,"lost_events":0,"all_app_threads":true,"app_tids":[42,43],"running_slices_ns":[[42,1000000000,1100000000],[43,1200000000,1500000000]],"evidence":"external scheduler trace + thread-attribution artifact path"}
```

Each slice is `[tid, start_ns, end_ns]`, and `app_tids` contains the independently attributed process threads. These slices must be complete, nonduplicated running intervals attributed by process/thread lifecycle, not thread-name guesses or wall-time percentages. The analyzer clips each slice to birth+15 s and sums concurrent threads separately. Insufficient coverage, lost events or incomplete thread attribution leaves acceptance unmeasured. Obtaining this trace and verifying attribution is a lead/device measurement step; the tool does not fabricate slices from delayed in-app samples.

```sh
python3 scripts/perf/wp05_report.py /tmp/wp05-B-cold-01 \
  --presentation /tmp/independent-frame.json --cpu-sched /tmp/attributed-sched.json
python3 -m unittest discover -s scripts/perf -p 'Wp05*Test.py' -v
```

Review raw evidence and compare p50/p95/max across paired runs. Targets: full Hub p95 <1,500 ms, CPU15 <5 CPU-seconds, each local screen p95 <1,000 ms. Retain >32/>50 ms frames and the first heavy frame. Report unrelated p95/CPU/PSS regressions >5% and repeat paired measurements when noisy. Run Hub/DPAD return, search result 60 return, player engine transitions/Home/resume, subtitles, 30-minute playback and 50-transition PSS drift through the lead's protocol; this harness's launch capture does not automate or certify those journeys. Verify sources/credentials, resume positions, favorites/Listem and settings before/after upgrade. No TV acceptance is complete until actual evidence is reviewed.

## S1 startup attribution (diagnostics, no direct speed claim)

The shell-first shelf gate is unchanged: even cached shelves require a later composition/traversal. A traversal dependency does not establish a one-second cost. For a stable source/filter cold run, use the same run's data-result timestamps, shell/shelves actual Vsync, lazy measurement and Main scheduling to explain the gap. Do not subtract subscription durations from process-age draw timestamps or sum overlapping spans. A result from an earlier source scope is not proof that the drawn scope was ready; retain the timeline when sources change.

Existing application/data readiness logs now include `process_ms`, `uptime_ms`, `mono_ns` and `tid`; their `ms` field remains an elapsed duration, including waits. The offline `startup_diagnostics.timeline` retains fixed startup labels and first-result/subscription records (including empty history). Repository diagnostics cover Room builder, Repository construction, cleanup, actual open, recovery, source snapshot and first recent/resume/count results. Construction includes eager reader/observer setup, which can open Room before the explicit open span. Query-result spans include upstream filtering/queueing; they are not isolated SQL execution times.

Suspendable operations use paired `span`/`edge=start|end` records with `status=complete|failed`. They never hold a thread-local Trace section across a suspension. Synchronous constructor/focus/loader sections can appear in app-enabled traces. `startup_focus_effect` records effect starts and completion/cancellation within the startup observation window; `startup_focus_request` records invocation and return, `startup_focus_event` records actual Hub `has_focus`, and `startup_window_focus` records window-focus changes. A returned request does not substitute for actual focus or its draw. If the pinned no-argument focus API returns Unit, `accepted=unmeasured`; Boolean returns are recorded directly. Browse changes are single-line observation hooks only.

`startup_cpu_phase` is process-once for each fixed `phase=shell|shelves|local|full|15s`. At the four draw markers it synchronously reads `/proc/self/stat` after recording the draw event; the 15s request runs on IO at the first scheduled callback at/after process-age 15 seconds and can run late. It reports cumulative `user_ticks` + `system_ticks`, `birth_ticks`, verified `Os.sysconf(_SC_CLK_TCK)`, and read bounds in both uptime and elapsed-realtime milliseconds. The stat birth clock includes suspend: use **elapsed-realtime**, not uptime, to derive its observed age. The reporter retains tick quantization and the actual read bounds. Failure emits one `status=unmeasured` sample without retry/fallback. Absent phases remain absent; navigation returns do not manufacture fresh process-start samples. These are coarse phase CPU diagnostics, never exact CPU15 or per-thread attribution. Sampling itself adds four small file reads/log writes to Main; compare identical instrumentation and measure its overhead on the emulator and TV.

`startup_artwork_summary` emits once at the observed 15s callback. It aggregates the shared loader's memory-cache/memory/disk/network successes, errors, cancellations, outstanding requests, decode starts/ends, successful decode results, summed/max **wall** decode duration and maximum decoded intrinsic dimensions. It includes prefetch and any other requests in this startup window, not just visible Hub tiles. Late callbacks after the summary are excluded; `pending`/unfinished decode counts remain explicit. There are no per-item logs, addresses, request keys, titles, exception messages or content IDs. Surface visibility and terminal drawing retain the existing full-Hub contract; loader success alone cannot establish full draw. Decode wall totals can overlap across requests and are not CPU totals.

For owner-run Android 9 diagnostics, opt in independently with `--atrace` and/or `--dexopt` on the existing capture command:

```sh
python3 scripts/perf/wp05_capture.py \
  --serial TV_SERIAL --apk /path/to/ci-signed-release.apk \
  --output /tmp/wp05-B-cold-01 --mode cold \
  --label 'FULL_GIT_SHA CI_RUN_URL' --certificate-sha256 CERT_SHA256 \
  --catalog-items 39719 --conditions 'same source/filter; display mode; LAN; retained disk cache; thermal and dexopt state recorded' \
  --atrace --dexopt
```

Neither flag is enabled by default. `--atrace` runs `atrace --async_start -b 16384 -c gfx view am dalvik sched freq idle` before launch, `--async_dump` after the observation window and before HOME, then `--async_stop` to avoid leaving tracing active (also attempted on launch/capture failure). It stores `atrace.txt` next to the run. This controls only diagnostic tracing; it never installs, clears app data/cache or changes compilation/profile state. Use it only when the owner can dedicate the device's global tracing buffer to this run; `-c` clears that trace buffer. `--dexopt` runs read-only `dumpsys package dexopt` before launch and writes only the exact `dev.lumenara.tv` block to `dexopt.txt`. Missing tools, denied/failed commands or absent package evidence remain `unmeasured`. Do not run dexopt/compile commands, profile generation or compilation resets on the TV. Raw system traces contain scheduling/process metadata: keep these owner artifacts local and review before sharing.

A saved trace has status `captured`, with overflow, app sections and thread attribution still `unmeasured`. The selected categories do not guarantee app sections on a release Android 9 device. Inspect trace coverage through birth+15s, lost/overwritten events, process/thread birth and exit (including short-lived threads), and Main/RenderThread running versus runnable intervals. A 16 MiB buffer may overflow; file existence is not evidence of completeness. If app sections are unavailable, use scheduler/gfx evidence and reproduce detailed lazy-layout/class/font attribution on the emulator. Mark unavailable TV attribution explicitly. Do not assume FrameTimeline or release app-method tracing exists.

The report retains the complete slowest frame and slowest FIRST_DRAW frame rows, including actual `Vsync` and traversal/draw/render timestamps when supplied by gfxinfo. Retain and inspect the measured ~1712 ms frame even if another frame is slower. Compare its Main/RenderThread slices, waits, class/font/ART work and Hub-stage actual Vsync before assigning causality. `draw_stage_gaps` contains per-run draw-marker wall gaps only; `attribution` remains unmeasured until external review. Capture flags, phase counters and dexopt state never grant full-Hub, marker-agreement or CPU15 acceptance.

Mechanism/correctness fixtures and observer-overhead review belong to the lead's API28/API36 emulator runs: 39,719 synthetic rows, empty/populated history, large series, delayed images, ready-derived counts and forward-upgrade fixtures. Keep the existing HubFirstDrawTest and Hub/artwork readiness tests, including delayed counts/images and actual focus, as regression checks. New S1 JVM tests cover first-result timing on empty/update/cancel/failure paths and CPU/artwork aggregation; Python tests cover capture permission/cleanup/privacy and report semantics. Ordinary builds remain device-free; generation is explicitly emulator-gated. Optimized x86/x86_64 QA validates behavior, not A53 speed. Profile speed claims require the same release/R8/resource/ABI configuration with only the profile varied, or an explicitly identified experiment artifact.

```sh
python3 -m unittest discover -s scripts/perf -p '*Test.py' -v
```

Lead/TV validation remains five cold and five warm trials per revision, with first post-upgrade/migration separate; independent presented-frame agreement within one refresh interval; complete exact scheduler CPU15; and the local-screen/remote-event, engine, Home/resume, subtitle, 30-minute playback, 50-transition PSS and user-data checks above. Include live/category, movie/series, search/result-60 return, detail/season, guide, settings/setup and player controls. Network media first-frame time is separate. Report paired p50/p95/max and >32/>50 ms counts; investigate/repeat unrelated p95/CPU/PSS regressions over 5%. These diagnostics do not certify those journeys or predict reaching full <1.5s / CPU15 <5 CPU-s.
