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
detach-before-stop or output-readiness gate.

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
Leaving VLC for Media3 likewise uses that engine's separate output view.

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
