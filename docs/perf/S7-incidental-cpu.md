# S7 incidental startup CPU and dependency review

This is an implementation candidate and an experiment plan, not measured A53 improvement.
No Gradle, compiler, emulator or TV command was run for this package. The binding capture
contract remains [common.md](common.md); its draw markers, CPU windows and external
acceptance requirements are unchanged.

## Frame observer

Previously `Perf.observeFrames` supplied Main's Handler to Window. FrameMetrics delivery,
histogram updates and summary formatting therefore competed with UI callbacks. The
candidate supplies a dedicated `S7FrameMetrics` HandlerThread for each foreground
observation. It consumes the reused metrics object synchronously in that callback, without
copying/retaining it or posting one more task per frame. The existing WP05 bounded histogram,
invalid-duration handling, strict thresholds, first-draw inclusion and log fields are retained.
Thread priority is the HandlerThread default; no polling or periodic worker wakeup is added.

Window registration/removal, window-focus evidence and Choreographer stay on Main.
Choreographer still runs every foreground vsync, captures its actual timestamp before
traversal, and stops on foreground exit. FrameMetrics timestamps must not replace that
draw-time clock. S1 CPU samples and all other diagnostics stay enabled.

Stopping removes the listener before posting the summary to its worker, behind callbacks
already queued there. Summary formatting/logging and worker shutdown do not join/block
Main. Stop is idempotent. Each session has independent state; an immediate foreground
return cannot reset the departing session's histogram. The summary is now asynchronous:
lead captures must verify `ui_frames` is present after HOME using the unchanged collector.
There is no claim that removing a Window listener flushes every in-flight renderer frame.
Android 9's native removal itself posts to RenderThread; public APIs offer no flush
acknowledgment. First/slow-frame and stop-boundary completeness still require external
gfxinfo/trace evidence. Missing summaries/first frames or dropped reports remain unmeasured.

This moves a small known Main operation; it does not establish meaningful interference.
Thread creation and waiting for its looper during registration can cost startup time and
memory. Measure that cost too. Keep the candidate only if paired measurements justify it.
Do not attribute unrelated packages' improvements to this collector change.

## Pinned dependency findings

Versions below come from `gradle/wp20-locks/app.lockfile`, not a new dependency resolution.
Source inspection used the audit's extracted exact-version sources in
`/tmp/lu-startup-evidence`; the linked Maven source archives make the review reproducible.

| Dependency | Verified behavior | S7 decision |
| --- | --- | --- |
| [emoji2 1.4.0 sources](https://dl.google.com/dl/android/maven2/androidx/emoji2/emoji2/1.4.0/emoji2-1.4.0-sources.jar) | `EmojiCompatInitializer` configures manual metadata loading, observes first process resume, then posts `load()` after 500 ms. Provider lookup/load uses its background-priority executor. It depends on ProcessLifecycleInitializer. No provider reports failure through EmojiCompat. | Retain default initializer and emoji support. Timing overlap alone is not CPU attribution. |
| [foundation 1.11.1 sources](https://dl.google.com/dl/android/maven2/androidx/compose/foundation/foundation/1.11.1/foundation-1.11.1-sources.jar) | `LazyListPrefetchStrategy` has a nested-count argument defaulting to 2. Actual scheduling depends on scroll/visible-item/nested-prefetch callbacks. Prefetch can precompose, apply effects and premeasure. | Hub uses default remembered lazy states. That is not evidence that all shelf items prefetch during startup. Leave Browse unchanged. |
| [profileinstaller 1.4.1 sources](https://dl.google.com/dl/android/maven2/androidx/profileinstaller/profileinstaller/1.4.1/profileinstaller-1.4.1-sources.jar) | Initializer schedules installation 5,000–5,999 ms after a first-frame callback, then writes/verifies on a worker. Writing a profile does not compile the already rendered Hub. | Preserve explicit manifest initializer for sideloaded profiles. |
| lifecycle-process 2.10.0 | Emoji initializer declares ProcessLifecycleInitializer as a dependency; process lifecycle is also normal app infrastructure. | Preserve Startup provider and lifecycle initialization. |

The [Window API](https://developer.android.com/reference/android/view/Window#addOnFrameMetricsAvailableListener(android.view.Window.OnFrameMetricsAvailableListener,%20android.os.Handler))
supports selecting the delivery Handler (API24, below the app's minSdk26).
[Android 9 FrameMetricsObserver](https://android.googlesource.com/platform/frameworks/base/+/android-9.0.0_r1/core/java/android/view/FrameMetricsObserver.java)
uses that looper and reuses one FrameMetrics instance. Native delivery/removal can be
reviewed in [ThreadedRenderer JNI](https://android.googlesource.com/platform/frameworks/base/+/android-9.0.0_r1/core/jni/android_view_ThreadedRenderer.cpp)
and [RenderProxy](https://android.googlesource.com/platform/frameworks/base/+/android-9.0.0_r1/libs/hwui/renderthread/RenderProxy.cpp).

## Lead validation and deferred experiments

1. Run `S7FrameSummaryTest` on the JVM. It fixes the exact existing summary format and
   retains a 1712 ms first frame, strict threshold boundaries, invalid durations, dropped
   reports, multiple first frames and the percentile overflow cap. Keep existing
   `Wp05FrameStatsTest` and Hub readiness tests unchanged.
2. Run the short `S7FrameMetricsSessionTest` in the existing emulator-gated API36 suite.
   It checks queued synthetic delivery, off-Main emission, one-shot stop, empty sessions
   and worker termination. It does not prove actual Window delivery. On API28/API36 trace
   real cold/return/stop sessions and verify FrameMetrics callbacks on S7FrameMetrics,
   actual-vsync capture on Main, retained first-heavy-frame evidence, summary presence
   after HOME and external frame-summary parity. Test rapid Home/return as well.
3. Compare foreground idle (including the existing per-vsync callback), then background
   idle, thread count, wakeups, CPU and PSS over a long idle period. The worker should
   sleep between metrics and exit after stop. Do not disable Choreographer or collectors
   to create a favorable number. Synthetic lifecycle tests do not prove idle CPU savings.
4. For emoji, trace `EmojiCompat.EmojiCompatInitializer.run` and provider/worker activity
   against Hub stages and sched CPU. Exercise Turkish, surrogate-pair, ZWJ and variation
   selector titles with a provider present and absent, before/after metadata completion.
   Only a demonstrated material cost warrants scheduling changes. A future manifest-owned
   custom initializer could retain early configuration and schedule metadata loading at
   appropriate content readiness, with a non-Hub/setup fallback. Do not remove the entire
   Startup provider, profile installation or lifecycle infrastructure. No Application call
   or initializer change is needed by this candidate.
5. For actual prefetch, use the pinned trace labels `compose:lazy:schedule_prefetch:index`,
   `compose:lazy:prefetch:compose`, `compose:lazy:prefetch:apply`,
   `compose:lazy:prefetch:measure` and `compose:lazy:prefetch:nested`. Correlate executed work
   and caused image/caption effects with visible Hub demand. Missing app sections on a
   release Android9 trace are unavailable attribution, not zero prefetch. Reproduce on the
   emulator. If meaningful, the Browse owner can compare **Hub-only** default versus
   `LazyListPrefetchStrategy(nestedPrefetchItemCount = 0)` through the pinned experimental
   `rememberLazyListState(prefetchStrategy = ...)` overload. This only changes nested
   prefetch; it does not disable scroll prefetch. Measure cold and horizontal/vertical DPAD,
   restored positions and rapid scroll jank. Keep collectors identical. No unused tuning
   helper or global prefetch change is shipped without that evidence.
6. TV acceptance needs the existing wp05 capture/report settings, five cold and five warm
   trials per revision, separate first-upgrade trial, identical forward CI-signed upgrades,
   and the shared artifact/device/catalog/cache/dexopt conditions. Include external
   birth→15s all-thread scheduler evidence, actual-vsync/presentation agreement within
   one refresh interval, every first/slow frame (including 1712 ms), and local-screen remote
   input→populated/focusable presentation, playback/DPAD and PSS checks. Exact CPU15 and
   full-Hub targets remain unmeasured until those inputs exist. QA x86 timing validates
   mechanisms, never an A53 speed prediction. Any unrelated >5% regression needs review.
