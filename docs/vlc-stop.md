# VLC stop ownership

libVLC 3's synchronous `MediaPlayer.stop()` holds its native input lock while
joining input/decoder/vout threads. `VlcEngine.stop()` first removes the listener
and detaches views on Main, before that lock can be taken. This disables
VideoHelper/AWindow layout work and SurfaceHolder callbacks that can otherwise
enter JNI during the join. The app unpublishes its UI player before starting stop;
Main never joins the worker or waits for the playback mutex synchronously.

The normal sequence is detach → cancel reads → native stop → clear media → close
fd. Healthy channel changes that displayed a frame retain the native player,
VLCVideoLayout and inflated SurfaceViews after stop has returned, reattaching
those same views for the next input. The 80 ms zap
coalescing remains unchanged.

The engine binds each input's layout on Main and checks the exact player's vout
again for every play request (including focus gain). `areViewsAttached()` also
includes libVLC's waiting-for-surfaces state: native play is deferred until
`onSurfacesCreated`, without blocking Main. Stop clears the pending play request
before detaching, so a late surface callback cannot restart a stopping input.
Callbacks carry the exact layout as well as the player, so a callback from a
discarded output cannot ready a replacement on the retained player. DPAD
focus/layout effects do not own video attachment.

Detaching AWindow clears its Java Surface references and holder callbacks; it
does not join the native vout or disconnect its producer. libVLC's EGL close
destroys its EGL surface before releasing the cached ANativeWindow. Synchronous
native stop joins the input and terminates its vouts; that return, rather than
`onSurfacesDestroyed` or `areViewsAttached=false`, is the normal reuse barrier.
An attempt with no displayed frame, a playback error, or a disposed layout
invalidates its output generation even when stop returns. Queued attempts holding
the old generation exit before opening; Compose's `key(outputGeneration)` creates
a new VLCVideoLayout and inflated SurfaceViews. The state machine rejects a
discarded layout even if it is passed again. Output invalidation is published
before releasing the adapter mutex or the session's input gate.

AndroidView release detaches the exact VLC output on Main as part of view
disposal, blocking focus play and late ready callbacks until cleanup. Disposal of
an old layout cannot close the replacement's audio focus. Media3's PlayerView and
VLC's VLCVideoLayout are constructed in separate composition branches and never
exchange Surfaces; leaving and returning to an engine constructs a new view tree.
PlayerView release also clears its player binding.

TS uses a blocking pipe: a deferred play backpressures the writer, and closing
the writer at HTTP EOF preserves buffered bytes for a later reader. The read fd
stays owned until native stop returns. Pump completion logs include source bytes,
completed pipe-write bytes, EOF and failure state; pending-video logs add native
read/demux/decoder counters every five seconds. The UI media-generation counter
increments at binding and again on `Opening` to invalidate subtitle work; this
does not reopen the input. Logs include the binding and input ids to distinguish
that counter from a new open.

The optimized smoke fails immediately on native vout errors for an active input
and EGL connection failures across each switch, allows 30 seconds
without a positive Vout or displayed frame, and requires a displayed frame within
60 seconds even when Vout is positive. A successful x86 device trace took about
14.5 seconds from play to its first frame, exceeding the former 10-second cutoff.
The input's video-stat observer covers the same 60-second frame budget. Old
decoder errors between playback cleanup and the next play are teardown evidence,
not errors attributed to the new input. In the captured API 36 failure, the
replacement displayed a frame before the later EGL failure on an abandoned queue;
the generic EGL text alone does not establish a simultaneous producer collision.

JNI cannot be cancelled with a coroutine timeout. A dedicated daemon owns each
stop and its exact player/input pair; the coroutine waits at most 10 seconds. On
timeout, a log contains only the operation budget and cached input state. The
adapter retires permanently and rejects further opens, allowing the session mutex
and input-handoff gate to be released. The session replaces a retired adapter
before its next attempt and publishes a fresh layout; queued attempts with the
old layout generation are discarded. A retired player's surface must never be
given to another decoder. Healthy same-engine attempts reuse both adapter and
layout; failed attempts can retain the adapter while replacing the layout.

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
