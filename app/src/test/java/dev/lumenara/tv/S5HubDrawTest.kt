package dev.lumenara.tv

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class S5HubDrawTest {
    @Test fun shellSignalIsOneShotAndDoesNotMakeLoadingArtworkTerminal() {
        val hub = Wp05HubDraw()
        hub.viewport = Rect(0f, 0f, 100f, 100f)
        val image = Wp05HubDraw.Image().apply { bounds = hub.viewport }
        hub.add(image)
        var shellSignals = 0
        hub.s5ShellDraw = { shellSignals++ }
        val events = mutableListOf<String>()
        hub.onDraw(false, false, false, events::add)
        hub.onDraw(true, true, true, events::add)
        assertEquals(1, shellSignals)
        assertTrue(events.contains("startup_hub_local_draw"))
        assertFalse(events.contains("startup_hub_artwork_draw"))
        assertFalse(events.contains("startup_hub_full_draw"))
        image.terminalDrawn = true
        repeat(2) { hub.onDraw(true, true, true, events::add) }
        assertEquals(1, events.count { it == "startup_hub_full_draw" })
    }
}
