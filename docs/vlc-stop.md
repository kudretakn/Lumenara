# VLC stop ownership

libVLC 3's synchronous `MediaPlayer.stop()` holds its native input lock while
joining input/decoder/vout threads. `VlcEngine.stop()` first removes the listener
and detaches views on Main, before that lock can be taken. This disables
VideoHelper/AWindow layout work and SurfaceHolder callbacks that can otherwise
enter JNI during the join. The app unpublishes its UI player before starting stop;
Main never joins the worker or waits for the playback mutex synchronously.

The normal sequence is detach → cancel reads → native stop → clear media → close
fd. Healthy channel changes retain the native player, VLCVideoLayout and inflated
SurfaceViews, reattaching those same views for the next input. The 80 ms zap
coalescing remains unchanged.

The engine binds each input's layout on Main and checks the exact player's vout
again for every play request (including focus gain). `areViewsAttached()` also
includes libVLC's waiting-for-surfaces state: native play is deferred until
`onSurfacesCreated`, without blocking Main. Stop clears the pending play request
before detaching, so a late surface callback cannot restart a stopping input.
DPAD focus/layout effects do not own video attachment.

JNI cannot be cancelled with a coroutine timeout. A dedicated daemon owns each
stop and its exact player/input pair; the coroutine waits at most 10 seconds. On
timeout, a log contains only the operation budget and cached input state. The
adapter retires permanently and rejects further opens, allowing the session mutex
and input-handoff gate to be released. The session replaces a retired adapter
before its next attempt and publishes a fresh layout; queued attempts with the
old layout generation are discarded. A retired player's surface must never be
given to another decoder. Healthy attempts reuse both adapter and layout.

**Trade-off:** a stop that never returns retains its player, fd, native codec and
daemon until process death. Neither concurrent release nor closing a live native
fd is safe. If stop returns later, that worker clears media, closes the fd and
releases the abandoned player. A throwing stop retains the pair as well, because
its native ownership is unknown. Retirement prevents repeated attempts from
accumulating more stuck players on the same adapter. This bounds the application
wait, not the native thread's lifetime; playback cannot resume on that adapter.

`DeviceTestTimeout` captures all Java stacks before failing long instrumentation
tests, including blocked Main and JNI callers. The device runner retains these in
raw instrumentation output without requiring root; see
[the runner documentation](../scripts/test-results/Wp01README.md).
