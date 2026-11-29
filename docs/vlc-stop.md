# VLC stop ownership

The detach-before-stop experiment in PR #74 and the output-readiness and adapter
retirement compensation in PR #78 were reverted. The reported API 36 emulator
engine-switch failures included libEGL `native_window_api_connect ... already
connected`: libVLC's vout keeps the shared native window connected until
`MediaPlayer.stop()` returns. Detaching Java views first does not establish that
the window is available to the next decoder. The restored lifecycle follows the
ordering used before #74, when repeated Media3 ↔ VLC smoke and device runs passed.

Attempts are serialized by `VlcEngine.withPlayer`. Cleanup removes the event
listener on Main, saves progress and unbinds the session, then performs
**cancel reads → native stop → clear media → close descriptor** on IO in a
non-cancellable context. The input-handoff gate is released only after this
cleanup completes, or after the stop-only timeout described below. There is no
detach-before-stop or surface-created readiness gate. Cross-engine output ownership is
now handled separately from this input gate (see below).

Channel changes and retries retain the native player and its attached output.
The app attaches views on Main when publishing a different player, then requests
play through the audio-focus owner. It uses libVLC's normal surface-created
callback rather than adding a separate readiness gate. Final release waits for
the engine mutex and stop/descriptor cleanup, detaches views on Main, then
releases the native player on IO. Stop must return before final view detachment;
an abandoned player is never detached or released by the app.
The 80 ms zap coalescing remains unchanged.

VLC events are copied and marshalled to Main, and `VLCVideoLayout` is inflated in
`AndroidView.factory` on Main. View publication remains deferred through
`rememberDeferredUiCallback` so it cannot re-enter Compose measurement. The later
Main-confined UI collection and non-forcing scroll requests are retained.

The `LumenaraVlc` lifecycle traces remain. TS pump diagnostics report source and
completed pipe-write bytes, EOF and failures; they do not change descriptor
ownership. A bounded, attempt-owned video-stat observer reports each input's
first displayed frame, including engine switches without a zap performance
token, and logs native counters every five seconds while waiting. The optimized
smoke still requires a displayed frame after each engine switch and channel
change, with a 60-second frame budget and a 30-second missing-vout bound. These
observation budgets do not limit native stop or transfer its ownership.

Only `MediaPlayer.stop()` runs on a dedicated daemon thread. The existing
non-cancellable IO cleanup awaits its result for **10 seconds**, measured at the
existing native-stop call site, after read cancellation (including worker
startup). Main never waits synchronously for that thread. On a normal return,
media clear and descriptor close still run on IO, followed by handoff; channel
changes retain the same player, renderer and output. Final detach remains on
Main and native release on IO. The 80 ms zap and normal surface-created callback
are unchanged. Native exceptions still propagate through descriptor cleanup.

If the stop wait expires, `LumenaraVlc` logs only the timeout bound and output
generation. The app abandons that player, descriptor and attached layout:
**no media clear, fd close, detach or release**, even if the native call later
returns or throws. Strong references retain these objects for process lifetime
so GC/finalizers cannot reclaim them while native code may still own the fd or
window. The worker only completes a private result; it never performs follow-up
cleanup, updates engine state or touches a replacement player.

The IO coroutine stops waiting, allowing the existing finally blocks to release
the input-handoff gate and engine mutex. On Main the controller clears its
published player and advances the output generation. `VlcScreen` keys its
`AndroidView` and deferred layout publication by that generation, creating a new
`VLCVideoLayout` and new libVLC `SurfaceView`s for the next fresh player. An
attempt queued with an older layout is rejected inside the engine mutex before
opening an input; it restarts when the new layout is published. Thus the new
decoder never connects to the potentially still-connected abandoned window.
Cross-engine routing also creates a new output generation on timeout; it never
passes an abandoned window to another adapter.

**Limit:** this bounds waiting for JNI stop, not native teardown itself. Each
timeout intentionally retains a daemon thread and native/input/output resources
until process exit; repeated hangs can exhaust resources. There is no attempt
to interrupt JNI or reclaim an abandoned generation. Other JNI calls and input
cleanup are unchanged and are outside this guard's bound.

`VlcStopGuardTest` uses a fake engine with the real guard, session barrier and
mutex to cover normal cleanup order and output reuse, IO-thread cleanup, daemon
stop execution, timeout handoff, stale-layout rejection, fresh player/output,
late native success/failure isolation, and normal native-exception cleanup.

`DeviceTestTimeout` and the host runner's thread-dump capture are retained as
test infrastructure. The rule captures all Java stacks before failing long
instrumentation tests, including blocked Main and JNI callers. The runner
retains streamed stacks in raw instrumentation output without requiring root;
see [the runner documentation](../scripts/test-results/Wp01README.md).

## Cross-engine output handoff

Mi Box 4 / Android 9 / release v0.7.1 evidence reproduced VLC → Media3 failure
in 2/2 switches: `AMediaCodec.dequeueInputBuffer failed`, then about 65 ms later
`native_window_api_connect ... already connected`, `EGL_BAD_ALLOC`, and VLC's
failure to create an EGL window surface. `LumenaraVlc: playback cleanup` appeared
4–90 ms after the errors. The reverse switch and VLC Home/return did not show the
error on that TV; emulator history included intermittent failures both ways.
These observations are consistent with competing producer lifetimes, not proof
that Java view detachment has released the native window.

Previously `requestedEngine` immediately changed the Compose branch. VLC's input
gate covered stop/descriptor cleanup but not `release()`'s later view detach,
and Media3 had no corresponding output gate. The route now keeps the outgoing
view composed while `PlaybackSession.output` retires its controller. Retirement
cancels and joins the playback attempt before tearing down the adapter. VLC keeps
the normal stop → clear media → close fd order, then detaches views and releases.
Media3 enqueues stop and clear-video-surface on its application thread, then
suspends until an untimed `PlayerMessage` acknowledges those operations on the
playback looper. Only after this acknowledgement does it call final release.
Media3 1.10.1's nonblocking output delivery (`detachSurfaceTimeoutMs = TIME_UNSET`)
is used for adapter players so a native surface detach does not synchronously
wait on Main. See the pinned implementation's
[output delivery](https://github.com/androidx/media/blob/1.10.1/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/ExoPlayerImplInternal.java)
and [application-thread routing](https://github.com/androidx/media/blob/1.10.1/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/ExoPlayerImpl.java).

The session suspends for at most the same 10-second bound as the stop watchdog.
Cleanup has an independent job: cancelling or timing out a waiter cannot cancel
JNI cleanup. A timeout or native-stop abandonment revokes the old input/output
ownership token. Routing keys a fresh controller and AndroidView generation,
creating a new native output rather than attaching to the abandoned one. Late
cleanup can complete only its old input token and cannot clear the replacement's
output owner or parent player controls. Each engine transition receives a new
view key even if rapid requests coalesce back to the original engine before a
frame is composed. Requests are serialized while a handoff is in flight.

The Kotlin UI constructs a `PlayerView` for Media3 and `VLCVideoLayout` for VLC;
the supplied TV logs do not identify individual Surface/ANativeWindow pointers.
The fix enforces exclusive output ownership regardless of those widget wrappers,
without changing the shared-output design or same-engine renderer/view reuse.
The 80 ms zap controller is unchanged.

`Wp18OutputHandoffTest` covers ordering in both directions, same-engine reuse,
cancelled waiters, watchdog abandonment, timeout generations and late input/output
completion. `Wp04PlaybackDeviceTest.media3VlcMedia3VlcHandoffRendersWithoutNativeWindowConflict`
exercises the real route with a fixture through Media3 → VLC → Media3 → VLC,
requiring `onRenderedFirstFrame` (Media3) or `displayedPictures > 0` (VLC) after
each switch without an intervening zap. It rejects `already connected` in the
app process's diagnostics, including native EGL/libVLC logs. `LumenaraOutput`
logs frame and handoff events without media URLs or credentials.

### API 36 follow-up: incoming VLC geometry

The Q5 CI subtitle failure did not wait for a missing Media3 acknowledgement:
the original run logged the switch at 08:55:54.073 and successful handoff at
08:55:54.109; the retry took 41 ms. Both reached VLC `Opening`, then the
15-second preparation watchdog, without `Playing` or an EGL conflict in those
attempts. The separate four-stage regression never logged its switch callback:
its touch click did not activate the TV control. It now focuses the row and
presses D-pad Center, and retains the same frame/conflict requirements.

Factory publication of `VLCVideoLayout` does not establish window attachment or
nonzero layout bounds. Also, pinned libVLC 3.7.7's `VideoHelper.attachViews()`
installs a layout-change listener without initially calling
`updateVideoSurfaces()`. Attaching after the final bounds were set can miss the
initial window-size publication. The logs did not record surface readiness or
geometry, so this incoming-output race is a code finding, not a proven native
stack diagnosis of the CI stall.

VLC now waits for an attached, laid-out output with positive dimensions before
opening an input. This wait suspends, is cancellable, and has a 10-second bound
inside the unchanged preparation watchdog. It posts continuation beyond view
callbacks to avoid layout reentrancy. Attachment explicitly sets window size
before native AWindow registration, then updates VideoHelper's surfaces. Normal
same-engine reuse and VLC stop → media-clear → fd-close → detach remain intact;
the cross-engine barrier and its timeout isolation are unchanged.

`LumenaraOutput` now logs handoff start and Media3 retirement phases (join,
stop/clear acknowledgement, release, completion). `LumenaraVlc` logs layout wait,
attachment dimensions and generation, and surfaces-created/destroyed callbacks.
These distinguish a pending retirement from an incoming view/surface failure on
the next device run. `LayoutReentrancyTest` covers initial detached-view waiting,
callback-safe resumption and an already-sized output with no future layout
change. API 36 instrumentation and the Mi Box regression still need rerunning.
