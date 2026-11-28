package dev.lumenara.tv

import android.content.Context
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import dev.lumenara.design.LumenType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Optional early preload for Application's startup scope. Never await it before setContent.
 * The descriptors are the same ones used by LumenType.inter, and Compose resolvers share
 * the async typeface cache. The custom loader also deduplicates a racing UI cache miss.
 * Bold stays demand-loaded; preload neither waits for nor changes Hub readiness.
 */
internal suspend fun s4PreloadStartupFonts(context: Context) = withContext(Dispatchers.IO) {
    val resolver = createFontFamilyResolver(context.applicationContext)
    s4PreloadStartupFonts(resolver::preload)
}

/** Sequential and bounded even though Resolver.preload can fan out within a family. */
internal suspend fun s4PreloadStartupFonts(preload: suspend (FontFamily) -> Unit) {
    for (font in LumenType.s4StartupFonts) {
        try {
            preload(FontFamily(font))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            // Preload failure must not cancel the app's startup scope. Compose keeps
            // its normal fallback; a failed weight must not prevent the other weights.
        }
    }
}
