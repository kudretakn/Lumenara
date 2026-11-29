package dev.lumenara.tv

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lumenara.data.Item
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers

internal class S5HubArtworkSession {
    val shell = CompletableDeferred<Unit>()
    val addresses = S5ArtworkAddresses()
}

private val LocalS5HubArtwork = staticCompositionLocalOf<S5HubArtworkSession?> { null }
internal val LocalS5ArtworkPermissions = staticCompositionLocalOf<Map<String, Boolean>?> { null }

/** One permission collector and address cache per Home. No image setup runs in the shell draw. */
@Composable
internal fun S5HubArtworkScope(model: LibraryModel, hub: Wp05HubDraw, content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext as? LumenaraApp
    val session = remember(model, hub) { S5HubArtworkSession() }
    val sources by model.sources.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val permissions = remember(sources) { sources.orEmpty().associate { it.id to it.allowHttp } }
    val publishShell = rememberDeferredUiCallback<Unit>(session) {
        // Post out of traversal before resuming any UI effect. Loader construction stays on IO.
        app?.prepareHubArtwork()
        session.shell.complete(Unit)
    }
    DisposableEffect(hub, session) {
        hub.s5ShellDraw = { publishShell(Unit) }
        onDispose { hub.s5ShellDraw = null }
    }
    CompositionLocalProvider(LocalWp05HubDraw provides hub,
        LocalS5HubArtwork provides session, LocalS5ArtworkPermissions provides permissions,
        content = content)
}

/** Layout visibility is published out of traversal; prefetched navigation cards do no image work. */
internal class S5ArtworkDemand {
    var visible by mutableStateOf(false)
    var size by mutableStateOf(IntSize.Zero)
}

@Composable
internal fun rememberS5ArtworkDemand(enabled: Boolean = true): Pair<S5ArtworkDemand, Modifier> {
    val hub = LocalWp05HubDraw.current
    val demand = remember(hub) { S5ArtworkDemand() }
    if (!enabled) return demand to Modifier
    val publish = rememberDeferredUiCallback<Pair<Boolean, IntSize>>(demand) { (visible, size) ->
        demand.visible = visible
        demand.size = size
    }
    val modifier = Modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        publish((bounds.width > 0 && bounds.height > 0 &&
            (hub == null || hub.viewport.width <= 0 || bounds.overlaps(hub.viewport))) to it.size)
    }
    return demand to modifier
}

/** Address work can overlap shelf composition/loader setup; HTTP and decode retain their draw gate. */
@Composable
internal fun s5HubImage(model: LibraryModel, item: Item?, surface: S36ArtworkSurface,
    visibleDemand: Boolean): Wp05HubImage? {
    val session = LocalS5HubArtwork.current
    return key(session, item?.id, item?.source, item?.logo, item?.backdrop, surface, visibleDemand) {
        produceUiState<Wp05HubImage?>(null) {
            if (!visibleDemand) return@produceUiState
            if (session != null) session.shell.await() else model.awaitFirstDraw()
            value = s36ResolveArtwork(surface, android.os.SystemClock::elapsedRealtime, Perf::duration) {
                suspend fun poster(): String? = item?.let { row ->
                    if (session == null) model.repo.poster(row)
                    else session.addresses.resolve(row.logo) { model.repo.poster(row) }
                }
                suspend fun backdrop(): String? = item?.let { row ->
                    if (session == null) model.repo.backdrop(row)
                    else session.addresses.resolve(row.backdrop) { model.repo.backdrop(row) }
                }
                when (surface) {
                    S36ArtworkSurface.CHANNEL -> Wp05HubImage(poster()?.takeIf(String::isNotBlank))
                    S36ArtworkSurface.RESUME -> wp05ResolveHubImage({ backdrop() }, { poster() })
                    S36ArtworkSurface.NAVIGATION -> Wp05HubImage(backdrop()?.takeIf(String::isNotBlank), "backdrop")
                }
            }.also { if (it.address.isNullOrBlank()) s10MissingArtwork() }
        }.value
    }
}
