package dev.lumenara.vlc

/** Copy native event values before posting; only Main reads or changes the listener generation. */
internal class VlcEventDispatcher<T>(
    private val postToMain: (() -> Unit) -> Unit,
    private val checkMain: () -> Unit,
) {
    private var generation = 0L

    fun replace(consume: ((T) -> Unit)?): ((T) -> Unit)? {
        checkMain()
        val installed = ++generation
        if (consume == null) return null
        return { event ->
            // Always enqueue, including callbacks made synchronously during view attachment.
            postToMain {
                checkMain()
                if (installed == generation) consume(event)
            }
        }
    }
}
