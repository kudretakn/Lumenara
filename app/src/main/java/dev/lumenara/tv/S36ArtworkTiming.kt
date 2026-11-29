package dev.lumenara.tv

import kotlinx.coroutines.CancellationException

/** Closed labels only: concurrent resolvers never share a Perf.mark or expose content data. */
internal enum class S36ArtworkSurface(val event: String) {
    CHANNEL("s36_artwork_channel_address"),
    RESUME("s36_artwork_resume_address"),
    NAVIGATION("s36_artwork_navigation_address"),
}

/** Call after the caller's draw/demand gate: this measures address resolution, excluding that gate.
 * A ready address says nothing about HTTP, decode, image success, or presentation.
 */
internal suspend fun s36ResolveArtwork(
    surface: S36ArtworkSurface,
    clock: () -> Long,
    emit: (String, Long) -> Unit,
    resolve: suspend () -> Wp05HubImage,
): Wp05HubImage {
    val start = clock()
    val result = try {
        resolve()
    } catch (cancelled: CancellationException) {
        emit("${surface.event}_cancelled", (clock() - start).coerceAtLeast(0))
        throw cancelled
    } catch (error: Exception) {
        emit("${surface.event}_error", (clock() - start).coerceAtLeast(0))
        throw error
    }
    val outcome = if (result.address.isNullOrBlank()) "missing" else "ready"
    emit("${surface.event}_$outcome", (clock() - start).coerceAtLeast(0))
    return result
}
