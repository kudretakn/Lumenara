package dev.lumenara.vlc

/** Native-independent lifecycle. Output commands/callbacks run on Main; acquire runs under the input mutex. */
internal class VlcPlayerState<P : Any, O : Any>(
    private val checkMain: () -> Unit,
    private val areViewsAttached: (P) -> Boolean,
    private val attachViews: (P, O) -> Unit,
    private val detachViews: (P) -> Unit,
    private val nativePlay: (P) -> Unit,
) {
    @Volatile var player: P? = null
        private set
    @Volatile var retired = false
        private set
    var stopping = false
        private set
    var outputGeneration = 0
        private set
    private var output: O? = null
    private var detachedOutput: O? = null
    private var discardedOutput: O? = null
    private var displayedFrame = false
    private var outputLost = false
    private var ready = false
    private var wantsPlay = false
    private var attaching = false

    fun acquire(create: () -> P): P {
        if (retired) throw java.io.IOException("VLC engine retired after incomplete stop")
        return player ?: create().also { player = it }
    }

    fun bindOutput(p: P, target: O) {
        checkMain()
        check(p === player && !stopping && !retired)
        check(target !== discardedOutput) { "VLC output was discarded; bind a fresh layout" }
        if (output !== target) {
            ready = false
            displayedFrame = false
            outputLost = false
            if (areViewsAttached(p)) detachViews(p)
        }
        output = target
        ensureOutput(p)
    }

    private fun ensureOutput(p: P) {
        val target = checkNotNull(output) { "VLC output must be bound before play" }
        if (!areViewsAttached(p)) {
            ready = false
            attaching = true
            try { attachViews(p, target) } finally { attaching = false }
            check(areViewsAttached(p)) { "VLC video output views failed to attach" }
        }
    }

    fun play() {
        checkMain()
        if (stopping || retired || outputLost) return
        val p = player ?: return
        wantsPlay = true
        ensureOutput(p)
        // areViewsAttached includes AWindow's WAITING state. Never start native decoding
        // until both video/subtitle Surfaces exist, including on retries and focus gain.
        if (ready) nativePlay(p)
    }

    fun pause() { checkMain(); wantsPlay = false }

    fun surfacesCreated(p: P, target: O) {
        checkMain()
        if (p !== player || stopping || output !== target || outputLost) return
        ready = true
        if (wantsPlay && !attaching) nativePlay(p)
    }

    fun surfacesDestroyed(p: P, target: O) {
        checkMain()
        if (p === player && output === target) ready = false
    }

    fun firstFrame(p: P) {
        checkMain()
        if (p === player && !stopping && !outputLost && output != null) displayedFrame = true
    }

    fun invalidateOutput() { checkMain(); outputLost = true }

    /** View disposal can precede coroutine cleanup. Quiesce AWindow without awaiting native stop. */
    fun suspendOutput(target: O) {
        checkMain()
        if (output !== target || stopping) return
        outputLost = true
        wantsPlay = false
        ready = false
        player?.let(detachViews)
    }

    fun beginStop() {
        checkMain()
        stopping = true
        wantsPlay = false
        ready = false
        detachedOutput = output
        output = null
        player?.let(detachViews)
    }

    fun finishStop(reusable: Boolean) {
        checkMain()
        // detachViews clears Java references/callbacks, not the native producer. A failed
        // startup or disposed holder must not be reattached to another vout, even when
        // stop eventually returns. A rendered, intact output is reusable after the join.
        if (!reusable || detachedOutput != null && (!displayedFrame || outputLost)) {
            discardedOutput = detachedOutput
            outputGeneration++
        }
        detachedOutput = null
        displayedFrame = false
        outputLost = false
        if (!reusable) {
            retired = true
            player = null
        }
        stopping = false
    }

    fun takePlayer(): P? {
        checkMain()
        return player.also { player = null }
    }
}
