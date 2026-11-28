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
    private var output: O? = null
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
        if (output !== target) {
            ready = false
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
        if (stopping || retired) return
        val p = player ?: return
        wantsPlay = true
        ensureOutput(p)
        // areViewsAttached includes AWindow's WAITING state. Never start native decoding
        // until both video/subtitle Surfaces exist, including on retries and focus gain.
        if (ready) nativePlay(p)
    }

    fun pause() { checkMain(); wantsPlay = false }

    fun surfacesCreated(p: P) {
        checkMain()
        if (p !== player || stopping || output == null) return
        ready = true
        if (wantsPlay && !attaching) nativePlay(p)
    }

    fun surfacesDestroyed(p: P) {
        checkMain()
        if (p === player) ready = false
    }

    fun beginStop() {
        checkMain()
        stopping = true
        wantsPlay = false
        ready = false
        output = null
        player?.let(detachViews)
    }

    fun finishStop(reusable: Boolean) {
        checkMain()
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
