package dev.lumenara.design

import android.content.Context
import android.graphics.Typeface
import android.os.Trace
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Typography
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object LumenType {
    // Compose 1.11.1 starts async font loads UNDISPATCHED. Its resource loader can
    // construct raw OTFs before suspending, so Async alone does not keep that off Main.
    private val regular = S4InterFont(R.font.inter_regular, FontWeight.Normal)
    private val medium = S4InterFont(R.font.inter_medium, FontWeight.Medium)
    private val semibold = S4InterFont(R.font.inter_semibold, FontWeight.SemiBold)
    private val bold = S4InterFont(R.font.inter_bold, FontWeight.Bold)

    val inter = FontFamily(regular, medium, semibold, bold)

    /** Shared descriptors let an app preload only Hub weights into Compose's font cache. */
    val s4StartupFonts: List<Font> = listOf(regular, medium, semibold)

    private fun style(size: Int, weight: FontWeight) = TextStyle(
        fontFamily = inter,
        fontSize = size.sp,
        fontWeight = weight,
        lineHeight = (size * 1.25f).sp,
    )

    val display = style(48, FontWeight.Bold).copy(letterSpacing = (-.5).sp)
    val headline = style(32, FontWeight.SemiBold)
    val title = style(22, FontWeight.SemiBold)
    val cardTitle = style(18, FontWeight.Medium)
    val body = style(18, FontWeight.Normal)
    val label = style(16, FontWeight.SemiBold)
    val meta = style(15, FontWeight.Normal).copy(color = LumenColors.textSecondary)
    /** Use uppercase section text with this style (for example, DEVAM ET). */
    val caption = style(14, FontWeight.Medium).copy(letterSpacing = .8.sp)

    val typography = Typography(
        displayLarge = display,
        displayMedium = display,
        displaySmall = display,
        headlineLarge = headline,
        headlineMedium = headline,
        headlineSmall = headline,
        titleLarge = title,
        titleMedium = cardTitle,
        titleSmall = cardTitle,
        bodyLarge = body,
        bodyMedium = body,
        bodySmall = meta,
        labelLarge = label,
        labelMedium = label,
        labelSmall = caption,
    )
}

/** Only these four static, unqualified Inter OTF resources use this loader. */
private class S4InterFont(val resId: Int, override val weight: FontWeight) : AndroidFont(
    loadingStrategy = FontLoadingStrategy.Async,
    typefaceLoader = S4InterTypefaceLoader,
    // Match the previous resource Font factory: these faces have no variation settings.
    variationSettings = FontVariation.Settings(),
) {
    override val style = FontStyle.Normal
    val load = S4FontLoad<Typeface>(Dispatchers.IO, S4InterTypefaceLoader.gate)
}

private object S4InterTypefaceLoader : AndroidFont.TypefaceLoader {
    // A53/2 GB: at most one raw font construction at a time, including preload races.
    val gate = Mutex()

    override fun loadBlocking(context: Context, font: AndroidFont): Typeface? = null

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface {
        val face = font as S4InterFont
        return face.load.get {
            Trace.beginSection("s4_inter_${face.weight.weight}")
            try {
                // minSdk 26; synchronous resource work is inside the dispatched block.
                // Keep the bundled face and Android's ordinary glyph fallback behavior.
                context.resources.getFont(face.resId)
            } finally {
                Trace.endSection()
            }
        }
    }
}

/** Dispatch the actual read, then serialize and cache success, not just its callback. */
internal class S4FontLoad<T : Any>(
    private val dispatcher: CoroutineDispatcher,
    private val gate: Mutex,
) {
    // Access only under gate. Keep at most one native Typeface per bundled face;
    // no Context/Activity or unbounded resource-key map is retained.
    private var cached: T? = null

    suspend fun get(read: () -> T): T = withContext(dispatcher) {
        gate.withLock { cached ?: read().also { cached = it } }
    }
}
