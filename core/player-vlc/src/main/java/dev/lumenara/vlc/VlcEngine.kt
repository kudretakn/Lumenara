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
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.libvlc.util.VLCVideoLayout

/** Owns native creation and input teardown. Attempts must be serialized through [withPlayer] or [VlcAdapterOwner]. */
class VlcEngine(private val context: Context, private val network: PlaybackNetwork) : PlaybackEngine {
    override val kind = EngineKind.VLC
    private val mutex = Mutex()
    private val lifecycle = VlcPlayerState<MediaPlayer, VLCVideoLayout>(
        checkMain = ::checkThread,
        areViewsAttached = { it.vlcVout.areViewsAttached() },
        attachViews = ::attachNativeOutput,
        detachViews = ::detachNativeOutput,
        nativePlay = { p -> trace("play") { p.play() } },
    )
    private val player get() = lifecycle.player
    val isRetired get() = lifecycle.retired
    val outputGeneration get() = lifecycle.outputGeneration // Main only.
    @Volatile private var input: VlcInput? = null
    @Volatile private var operation = "idle"
    private val stopping get() = lifecycle.stopping
    private var outputCallback: Pair<MediaPlayer, IVLCVout.Callback>? = null // Main only.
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
    fun diagnosticState() = "engine=VLC operation=$operation player=${player != null} retired=$isRetired " +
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

    /** Called inside the owner's mutex; cancellation cannot strand a descriptor or partially installed media. */
    suspend fun open(address: String, allowHttp: Boolean, start: Long, live: Boolean): MediaPlayer =
        withContext(Dispatchers.IO) {
            // A stuck decoder may still own the old Surface. Never attach another native
            // player to it. The session replaces the retired adapter and its layout.
            if (isRetired) throw java.io.IOException("VLC engine retired after incomplete stop")
            check(input == null)
            val lib = trace("runtime-get") { VlcRuntime.get(context) }
            ensureActive()
            val p = lifecycle.acquire { trace("player-create") { MediaPlayer(lib) } }
            trace("input-open") {
                VlcInput.openCancellable(context, address, allowHttp, network).also { input = it }
            }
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
    /** Bind the exact input's output on Main before requesting play, independently of Compose focus/layout effects. */
    fun attachOutput(p: MediaPlayer, layout: VLCVideoLayout) = lifecycle.bindOutput(p, layout)
    fun suspendOutput(layout: VLCVideoLayout) = lifecycle.suspendOutput(layout)

    private fun attachNativeOutput(p: MediaPlayer, layout: VLCVideoLayout) {
        checkThread()
        // AWindow can detach itself on Surface destruction while retaining its VideoHelper.
        detachNativeOutput(p)
        val callback = object : IVLCVout.Callback {
            override fun onSurfacesCreated(vout: IVLCVout) {
                Log.d("LumenaraVlc", "surface-ready layoutId=${System.identityHashCode(layout)} ${diagnosticState()}")
                lifecycle.surfacesCreated(p, layout)
            }
            override fun onSurfacesDestroyed(vout: IVLCVout) { lifecycle.surfacesDestroyed(p, layout) }
        }
        outputCallback = p to callback
        p.vlcVout.addCallback(callback)
        trace("surface-attach") { p.attachViews(layout, null, true, false) }
        Log.d("LumenaraVlc", "output-bound generation=$outputGeneration " +
            "layoutId=${System.identityHashCode(layout)} playerId=${System.identityHashCode(p)}")
    }

    private fun detachNativeOutput(p: MediaPlayer) {
        checkThread()
        outputCallback?.takeIf { it.first === p }?.let {
            p.vlcVout.removeCallback(it.second)
            outputCallback = null
        }
        p.detachViews()
    }

    override fun play() = lifecycle.play()
    override fun pause() {
        lifecycle.pause()
        if (!stopping) trace("pause") { player?.pause() }
    }
    override fun seekTo(position: Long) { checkThread(); if (!stopping) trace("seek") { player?.setTime(position.coerceAtLeast(0)) } }
    override fun snapshot(): EngineSnapshot {
        checkThread()
        if (stopping) return EngineSnapshot(0, 0, false)
        return player?.let { EngineSnapshot(it.time, it.length, it.isPlaying) } ?: EngineSnapshot(0, 0, false)
    }

    /** Inside the owner's mutex. Keep the output attached until the owned stop returns. */
    override suspend fun stop(): Unit = withContext(NonCancellable) {
        val ownedPlayer = player
        val ownedInput = input
        withContext(Dispatchers.Main.immediate) {
            setEventListener(null)
            // Reject app commands and queued ready callbacks without changing the vout.
            lifecycle.beginStop()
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
                runCatching {
                    // Stop has now returned. Detach only the abandoned pair, on Main,
                    // before this same daemon releases it; never touch a replacement.
                    ownedPlayer?.let { p ->
                        runBlocking(Dispatchers.Main.immediate) { detachNativeOutput(p) }
                    }
                    ownedTrace("abandoned-player-release") { ownedPlayer?.release() }
                }
                    .onFailure { Log.w("LumenaraVlc", "abandoned release failed: ${it.javaClass.simpleName}") }
            },
        )
        input = null
        if (result?.isSuccess != true) {
            operation = "native-stop:abandoned"
            // No addresses, headers, media titles, JNI queries or playback-mutex acquisition.
            Log.e("LumenaraVlc", "native-stop abandoned budgetMs=10000 " +
                "reason=${if (result == null) "timeout" else result.exceptionOrNull()?.javaClass?.simpleName} " +
                "surfaceDetached=false freshOutputRequired=true fdCloseOwner=worker ${ownedInput?.diagnosticState() ?: "input=none"}")
        } else operation = "native-stop:returned"
        withContext(Dispatchers.Main.immediate) {
            trace(if (result?.isSuccess == true) "surface-detach" else "output-retire") {
                lifecycle.finishStop(result?.isSuccess == true)
            }
        }
    }

    /** Serialized after the attempt; only a returned stop permits surface detach/reuse. */
    override suspend fun release(): Unit = withContext(NonCancellable) {
        Log.d("LumenaraVlc", "release waiting for mutex ${diagnosticState()}")
        mutex.withLock {
            Log.d("LumenaraVlc", "release acquired mutex ${diagnosticState()}")
            withContext(Dispatchers.Main.immediate) { setEventListener(null) }
            stop()
            val p = withContext(Dispatchers.Main.immediate) { lifecycle.takePlayer() }
            withContext(Dispatchers.IO) { trace("player-release") { p?.release() } }
        }
    }
}
