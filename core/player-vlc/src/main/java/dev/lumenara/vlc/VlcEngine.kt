package dev.lumenara.vlc

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.lumenara.player.api.EngineKind
import dev.lumenara.player.api.EngineSnapshot
import dev.lumenara.player.api.PlaybackEngine
import dev.lumenara.player.api.PlaybackNetwork
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/** Owns native creation and input teardown. The app serializes attempts with [withPlayer]. */
class VlcEngine(private val context: Context, private val network: PlaybackNetwork) : PlaybackEngine {
    override val kind = EngineKind.VLC
    private val mutex = Mutex()
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var input: VlcInput? = null
    @Volatile private var operation = "idle"
    private val stopGuard = VlcStopGuard()
    private var output: VLCVideoLayout? = null
    val outputGeneration: Long get() = stopGuard.outputGeneration
    private val mainHandler = Handler(Looper.getMainLooper())
    private val events = VlcEventDispatcher<Event>(
        postToMain = { check(mainHandler.post(it)) { "Main rejected VLC event" } },
        checkMain = ::checkThread,
    )

    /** Native Event is released after its listener returns; only copied values may be queued. */
    data class Event(val type: Int, val buffering: Float, val voutCount: Int)

    /** Each install/removal invalidates callbacks already queued by an older input. Main only. */
    fun setEventListener(listener: ((Event) -> Unit)?) {
        val deliver = events.replace(listener)
        player?.setEventListener(if (deliver == null) null else MediaPlayer.EventListener { event ->
            deliver(Event(event.type, event.buffering, event.voutCount))
        })
    }

    /** Cached state only: never query JNI or acquire the playback mutex from a watchdog. */
    fun diagnosticState() = "engine=VLC operation=$operation player=${player != null} " +
        "${input?.diagnosticState() ?: "input=none"}"

    private inline fun <T> trace(step: String, block: () -> T): T {
        val began = SystemClock.elapsedRealtime()
        operation = step
        Log.d("LumenaraVlc", "$step begin tid=${android.os.Process.myTid()} ${diagnosticState()}")
        var returned = false
        try {
            return block().also { returned = true }
        } finally {
            operation = "$step:${if (returned) "returned" else "failed"}"
            Log.d("LumenaraVlc", "$step end returned=$returned ms=${SystemClock.elapsedRealtime() - began} ${diagnosticState()}")
        }
    }

    suspend fun <T> withPlayer(block: suspend VlcEngine.() -> T): T = mutex.withLock { block() }

    /** Same Main-thread attachment as before; retain the window if its player must be abandoned. */
    fun attachViews(layout: VLCVideoLayout) {
        checkThread()
        check(layout.isAttachedToWindow && layout.width > 0 && layout.height > 0) {
            "VLC output must be attached and sized before native startup"
        }
        output = layout
        val p = checkNotNull(player)
        val generation = outputGeneration
        p.vlcVout.addCallback(object : org.videolan.libvlc.interfaces.IVLCVout.Callback {
            override fun onSurfacesCreated(vout: org.videolan.libvlc.interfaces.IVLCVout) {
                Log.d("LumenaraVlc", "output surfaces-created generation=$generation width=${layout.width} height=${layout.height}")
            }
            override fun onSurfacesDestroyed(vout: org.videolan.libvlc.interfaces.IVLCVout) {
                Log.d("LumenaraVlc", "output surfaces-destroyed generation=$generation")
            }
        })
        trace("surface-attach") {
            Log.d("LumenaraVlc", "output geometry generation=$outputGeneration attached=${layout.isAttachedToWindow} width=${layout.width} height=${layout.height}")
            // VideoHelper installs its layout-change listener during attachViews. The
            // AndroidView can already have its final bounds, so no later change is owed.
            // Cache geometry before AWindow registers its native handle; otherwise a
            // resumed input can wait for output setup before it ever reports Playing.
            p.vlcVout.setWindowSize(layout.width, layout.height)
            p.attachViews(layout, null, true, false)
            p.updateVideoSurfaces()
        }
    }

    /** Called inside withPlayer; cancellation cannot strand a descriptor or partially installed media. */
    suspend fun open(address: String, allowHttp: Boolean, start: Long, live: Boolean): MediaPlayer =
        withContext(Dispatchers.IO) {
            check(input == null)
            val lib = trace("runtime-get") { VlcRuntime.get(context) }
            ensureActive()
            val p = player ?: trace("player-create") { MediaPlayer(lib).also { player = it } }
            input = trace("input-open") { VlcInput.openCancellable(context, address, allowHttp, network) }
            ensureActive()
            val media = Media(lib, checkNotNull(input).descriptor.fileDescriptor)
            try {
                media.addOption(":demux=" + checkNotNull(input).demux)
                if (start > 0 && !live) media.addOption(":start-time=${start / 1000.0}")
                trace("media-set") { p.media = media }
            } finally { media.release() }
            p
        }

    private fun checkThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "VLC UI events and commands must run on Main" }
    }
    override fun play() { checkThread(); trace("play") { player?.play() } }
    override fun pause() { checkThread(); trace("pause") { player?.pause() } }
    override fun seekTo(position: Long) { checkThread(); trace("seek") { player?.setTime(position.coerceAtLeast(0)) } }
    override fun snapshot(): EngineSnapshot {
        checkThread()
        return player?.let { EngineSnapshot(it.time, it.length, it.isPlaying) } ?: EngineSnapshot(0, 0, false)
    }

    /** Inside withPlayer, after detaching the event listener. Never close an fd before native stop. */
    override suspend fun stop(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        val p = player
        stopGuard.closeInput(
            cancelReads = { trace("input-cancel") { input?.cancel() } },
            stopNative = {
                trace("native-stop") { if (p == null) true else stopGuard.awaitStop { p.stop() } }
            },
            clearMedia = { trace("media-clear") { p?.media = null } },
            closeDescriptor = { trace("fd-close") { try { input?.close() } finally { input = null } } },
            abandon = {
                // Keep strong references for process lifetime: finalizers must not close the fd
                // or release/detach a player/window whose native stop may still be running.
                synchronized(abandonedOutputs) { abandonedOutputs.add(listOf(p, input, output)) }
                player = null
                input = null
                output = null
                Log.w("LumenaraVlc", "native-stop timeout boundMs=10000 abandoned outputGeneration=$outputGeneration")
            },
        )
    }

    /** Serialized after the attempt's stop/fd-close, retaining the surface until then. */
    override suspend fun release(): Unit = withContext(NonCancellable) {
        Log.d("LumenaraVlc", "release waiting for mutex ${diagnosticState()}")
        mutex.withLock {
            Log.d("LumenaraVlc", "release acquired mutex ${diagnosticState()}")
            withContext(Dispatchers.Main.immediate) { setEventListener(null) }
            stop()
            val p = player
            player = null
            withContext(Dispatchers.Main.immediate) {
                trace("surface-detach") { p?.detachViews() }
            }
            withContext(Dispatchers.IO) { trace("player-release") { p?.release() } }
            output = null
        }
    }

    companion object {
        private val abandonedOutputs = mutableListOf<List<Any?>>()
    }
}
