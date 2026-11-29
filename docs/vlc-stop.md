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
cleanup completes. There is no stop watchdog, abandoned worker or adapter
retirement/replacement path.

Channel changes and retries retain the native player and its attached output.
The app attaches views on Main when publishing a different player, then requests
play through the audio-focus owner. It uses libVLC's normal surface-created
callback rather than adding a separate readiness gate. Final release waits for
the engine mutex and stop/descriptor cleanup, detaches views on Main, then
releases the native player on IO. Stop must return before final view detachment.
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

**Risk:** synchronous JNI stop cannot be interrupted by a coroutine timeout. As
before #74, a stop that never returns can hold the engine mutex and input-handoff
gate indefinitely. This restoration deliberately removes the ten-second
retirement workaround; it does not claim to bound native teardown.

`DeviceTestTimeout` and the host runner's thread-dump capture are retained as
test infrastructure. The rule captures all Java stacks before failing long
instrumentation tests, including blocked Main and JNI callers. The runner
retains streamed stacks in raw instrumentation output without requiring root;
see [the runner documentation](../scripts/test-results/Wp01README.md).
