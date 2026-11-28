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

/** Owns native creation and input teardown. The app serializes attempts with [withPlayer]. */
class VlcEngine(private val context: Context, private val network: PlaybackNetwork) : PlaybackEngine {
    override val kind = EngineKind.VLC
    private val mutex = Mutex()
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var input: VlcInput? = null
    @Volatile private var operation = "idle"
    @Volatile private var retired = false
    private var stopping = false // Main only; UI commands must not enter the retiring native input.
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
    fun diagnosticState() = "engine=VLC operation=$operation player=${player != null} retired=$retired " +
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

    /** Called inside withPlayer; cancellation cannot strand a descriptor or partially installed media. */
    suspend fun open(address: String, allowHttp: Boolean, start: Long, live: Boolean): MediaPlayer =
        withContext(Dispatchers.IO) {
            // A stuck decoder may still own the old Surface. Never attach another native
            // player to it. Re-entering playback creates a new adapter and layout.
            if (retired) throw java.io.IOException("VLC engine retired after incomplete stop")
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
    override fun play() { checkThread(); if (!stopping) trace("play") { player?.play() } }
    override fun pause() { checkThread(); if (!stopping) trace("pause") { player?.pause() } }
    override fun seekTo(position: Long) { checkThread(); if (!stopping) trace("seek") { player?.setTime(position.coerceAtLeast(0)) } }
    override fun snapshot(): EngineSnapshot {
        checkThread()
        if (stopping) return EngineSnapshot(0, 0, false)
        return player?.let { EngineSnapshot(it.time, it.length, it.isPlaying) } ?: EngineSnapshot(0, 0, false)
    }

    /** Inside withPlayer. Detach on Main BEFORE stop can hold libVLC's input lock. */
    override suspend fun stop(): Unit = withContext(NonCancellable) {
        val ownedPlayer = player
        val ownedInput = input
        withContext(Dispatchers.Main.immediate) {
            stopping = true
            setEventListener(null)
            // Cancels AWindow/VideoHelper layout work and SurfaceHolder callbacks. Keep the
            // VLCVideoLayout and its inflated SurfaceViews; the next input reattaches them.
            trace("surface-detach") { ownedPlayer?.detachViews() }
        }
        withContext(Dispatchers.IO) {
            runCatching { trace("input-cancel") { ownedInput?.cancel() } }
                .onFailure { Log.w("LumenaraVlc", "input cancel failed: ${it.javaClass.simpleName}") }
        }
        operation = "native-stop"
        // Never use engine fields from this worker: it may outlive this attempt and a new player.
        fun ownedTrace(step: String, action: () -> Unit) {
            val began = SystemClock.elapsedRealtime()
            Log.d("LumenaraVlc", "$step begin tid=${android.os.Process.myTid()}")
            action()
            Log.d("LumenaraVlc", "$step end ms=${SystemClock.elapsedRealtime() - began}")
        }
        val result = VlcStopWatchdog.stop(
            timeoutMs = 10_000,
            stopAndClose = {
                ownedTrace("native-stop") { ownedPlayer?.stop() }
                ownedTrace("media-clear") { ownedPlayer?.media = null }
                // Even on timeout, ONLY this worker closes the descriptor after stop returns.
                ownedTrace("fd-close") { ownedInput?.close() }
            },
            releaseAbandoned = {
                runCatching { ownedTrace("abandoned-player-release") { ownedPlayer?.release() } }
                    .onFailure { Log.w("LumenaraVlc", "abandoned release failed: ${it.javaClass.simpleName}") }
            },
        )
        input = null
        if (result?.isSuccess != true) {
            retired = true
            player = null
            operation = "native-stop:abandoned"
            // No addresses, headers, media titles, JNI queries or playback-mutex acquisition.
            Log.e("LumenaraVlc", "native-stop abandoned budgetMs=10000 " +
                "reason=${if (result == null) "timeout" else result.exceptionOrNull()?.javaClass?.simpleName} " +
                "surfaceDetached=true fdCloseOwner=worker ${ownedInput?.diagnosticState() ?: "input=none"}")
        } else operation = "native-stop:returned"
        withContext(Dispatchers.Main.immediate) { stopping = false }
    }

    /** Serialized after the attempt; stop detaches the surface before joining native threads. */
    override suspend fun release(): Unit = withContext(NonCancellable) {
        Log.d("LumenaraVlc", "release waiting for mutex ${diagnosticState()}")
        mutex.withLock {
            Log.d("LumenaraVlc", "release acquired mutex ${diagnosticState()}")
            withContext(Dispatchers.Main.immediate) { setEventListener(null) }
            stop()
            val p = player
            player = null
            withContext(Dispatchers.IO) { trace("player-release") { p?.release() } }
        }
    }
}
