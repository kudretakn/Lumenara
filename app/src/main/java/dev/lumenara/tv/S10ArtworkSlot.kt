package dev.lumenara.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage

/** Missing addresses never even invoke the request builder; unknown sizes remain pending. */
internal fun <T> s10ArtworkRequestOrNull(address: String?, width: Int, height: Int,
    create: (String) -> T): T? = address?.takeIf { it.isNotBlank() && width > 0 && height > 0 }?.let(create)

/** This restart scope owns all result reads. A completion cannot invalidate its card or shelf. */
@Composable
internal fun S10ArtworkSlot(identity: Any?, address: String?, permitted: Boolean, width: Int, height: Int,
    modifier: Modifier = Modifier, role: String = "poster", imageFraction: Float = 1f,
    contentScale: ContentScale = ContentScale.Fit, alignment: Alignment = Alignment.Center,
    fallback: @Composable BoxScope.(loaded: Boolean) -> Unit) {
    val context = LocalContext.current
    val request = remember(context, identity, address, permitted, width, height, role) {
        s10ArtworkRequestOrNull(address, width, height) {
            val trace = S10ArtworkTrace()
            artworkRequest(context, it, permitted, width, height, role).newBuilder()
                .tag(S10ArtworkTrace::class.java, trace).listener(trace).build()
        }
    }
    val missing = address.isNullOrBlank()
    var loaded by remember(identity, address, request) { mutableStateOf(false) }
    var settled by remember(identity, address, request) { mutableStateOf(missing) }
    DisposableEffect(identity, address) {
        if (missing) s10MissingArtwork()
        onDispose { }
    }
    Box(modifier.wp05HubImageDraw(identity to (address to request), settled),
        contentAlignment = Alignment.Center) {
        fallback(loaded)
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
            if (request != null) key(request) {
                AsyncImage(request, null, Modifier.fillMaxSize(imageFraction),
                    contentScale = contentScale, alignment = alignment,
                    onSuccess = { loaded = true; settled = true },
                    onError = { loaded = false; settled = true })
            }
        }
    }
}
