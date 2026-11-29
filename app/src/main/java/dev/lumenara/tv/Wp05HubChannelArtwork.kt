package dev.lumenara.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.tv.material3.Text
import dev.lumenara.data.Item
import dev.lumenara.design.*
import kotlin.math.roundToInt

/** Hub-local equivalent of ChannelLogo, with terminal draw tracking (ChannelCard is another WP). */
@Composable
internal fun Wp05HubChannelArtwork(item: Item, address: String?, width: Int, height: Int) {
    val permitted = LocalS5ArtworkPermissions.current?.get(item.source) == true
    val tones = listOf(0xFF1E2430, 0xFF2A1F24, 0xFF1F2A24, 0xFF2B2619, 0xFF24202E, 0xFF1C2A2B)
    val tone = Color(tones[Math.floorMod(item.title.hashCode(), tones.size)])
    S10ArtworkSlot(item.id, address, permitted, (width * .7f).roundToInt(), (height * .7f).roundToInt(),
        Modifier.fillMaxSize().clip(RoundedCornerShape(Radii.channelLogo)), imageFraction = .7f,
        contentScale = ContentScale.Fit) { loaded ->
        Box(Modifier.matchParentSize().background(if (loaded) LumenColors.surface3 else tone))
        if (!loaded) Text(item.title.trim().split(Regex("\\s+")).take(2).joinToString(" "),
            Modifier.align(Alignment.Center).fillMaxWidth(.85f), style = LumenType.label,
            maxLines = 2, textAlign = TextAlign.Center)
    }
}
