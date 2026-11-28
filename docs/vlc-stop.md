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

JNI cannot be cancelled with a coroutine timeout. A dedicated daemon owns each
stop and its exact player/input pair; the coroutine waits at most 10 seconds. On
timeout, a log contains only the operation budget and cached input state. The
adapter retires permanently and rejects further opens, allowing the session mutex
and input-handoff gate to be released. Re-enter playback to create a fresh adapter
and layout. A retired player's surface must never be given to another decoder.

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
