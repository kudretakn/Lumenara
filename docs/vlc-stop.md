# VLC stop ownership

libVLC 3's synchronous `MediaPlayer.stop()` joins input/decoder/vout threads.
The native vout owns the EGL window surface and cached ANativeWindow until that
teardown completes. Java `detachViews()` clears AWindow references/callbacks and
disables video; it does not prove that the native producer disconnected. Disabling
video before stop can also start output replacement while teardown is in progress.

The normal sequence is quiesce app commands → cancel reads → native stop → clear
media → close fd → detach views → hand off output. Stop runs on its owned daemon,
never Main. Main removes event listeners, clears pending play, and unpublishes the
UI player before the worker starts; focus, snapshots and late surface callbacks
cannot restart or query the stopping player. Detach happens on Main only after
the worker reports success. Main suspends while awaiting cleanup and never joins
the native worker synchronously.

VLC's engine-switch and Back actions keep the outgoing view tree in composition
until the attempt finishes bounded cleanup. Removing the tree first destroys its
SurfaceHolders while vout may still use them. Disposal only suppresses app play
and ready callbacks; it must not call `detachViews()` ahead of stop. OS-driven
surface destruction can still happen independently of an app handoff.

A successful stop is the reuse barrier even if the input failed or never displayed
a frame. Same-engine changes retain the native player, VLCVideoLayout and inflated
SurfaceViews, then reattach before the next input plays. The 80 ms zap coalescing
is unchanged. Do not allocate a replacement output solely for a playback error,
no-frame attempt, or completed stop. Output callbacks still carry the exact
player/layout, so stale callbacks cannot ready a different output. Native play
waits for `onSurfacesCreated`, including libVLC's waiting-for-surfaces state.

JNI cannot be cancelled with a coroutine timeout. A dedicated daemon owns each
stop and its exact player/input pair; the coroutine waits at most 10 seconds.
If the watchdog expires or stop throws, the adapter retires permanently. Main
must neither detach nor release that player while its native ownership is unknown.
The session publishes a new **route-wide output generation before releasing the
adapter mutex or input-handoff gate**. Both Media3's PlayerView and VLC's
VLCVideoLayout are keyed by that generation, so either next producer gets new
SurfaceViews/output. An already waiting attempt rejects an obsolete generation
after the gate opens. The adapter owner replaces retired adapters under its stable
mutex; a retired player's window must never be passed to a replacement decoder.

The route shares the handoff gate and output generation across engines. In the
current implementation Media3 and VLC construct their own view trees; there is
no explicit exchange of a Surface between PlayerView and VLCVideoLayout. The same
native lifetime rule applies to renderer/surface reuse: a Java detach is not a
producer disconnect. The API 36 Round 2 smoke shows the outgoing queue abandoned
before native stop began, so its generic “already connected” text alone does not
prove two engines held the identical Surface simultaneously.

**Trade-off:** a stop that never returns retains its player, fd, native codec and
daemon until process death. Neither concurrent release nor closing a live native
fd is safe. If stop returns later, its worker clears media, closes the fd, asks Main to
detach that exact old output, and then releases the abandoned player. A throwing stop
retains the pair because native ownership is unknown. Retirement bounds the app's
wait and permits playback on a fresh adapter/output; it does not kill native JNI.

TS uses a blocking pipe. Closing the writer at HTTP EOF preserves buffered bytes;
the read fd stays owned until native stop returns. Pump logs include source/pipe
bytes, EOF and failure state; pending-video logs add decoder counters. UI media
generation increments at binding and `Opening`; this does not reopen input.

Device coverage requires decoded/displayed frames at every step of
Media3 → VLC → Media3 → VLC, plus a same-engine VLC zap retaining player/views.
The adapter test retains its 15-second step and 90-second total bounds; the
subtitle flow retains 30-second waits. Optimized smoke retains its 30-second
no-vout and 60-second decoded-frame bounds and still rejects EGL connection
failures across switches, including teardown. Errors from old inputs between
cleanup and the next play remain teardown evidence, not new-input vout failures.
`DeviceTestTimeout` captures Java stacks for long instrumentation tests; see
[the runner documentation](../scripts/test-results/Wp01README.md).

Native references: [synchronous stop and input join](https://raw.githubusercontent.com/videolan/vlc/3.0.x/lib/media_player.c),
[vout termination](https://raw.githubusercontent.com/videolan/vlc/3.0.x/src/input/resource.c),
[EGL destruction](https://raw.githubusercontent.com/videolan/vlc/3.0.x/modules/video_output/opengl/egl.c).
