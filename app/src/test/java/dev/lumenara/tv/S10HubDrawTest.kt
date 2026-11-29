package dev.lumenara.tv

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class S10HubDrawTest {
    @Test fun terminalFallbackIsReadyInItsDrawBeforeAnyDeferredCallback() {
        val hub = Wp05HubDraw().apply { viewport = Rect(0f, 0f, 100f, 100f) }
        val image = Wp05HubDraw.Image().apply { bounds = hub.viewport }
        hub.add(image)
        assertFalse(hub.artworkDrawn())
        assertTrue(hub.imageDrawn(image, true))
        assertTrue(hub.artworkDrawn())
        val events = mutableListOf<String>()
        hub.onDraw(true, true, true, events::add)
        assertTrue(events.contains("startup_hub_full_draw"))
        // A parent that checked in this frame needs no delayed snapshot publication.
        hub.recheckAfterDraw()
        assertFalse(hub.imageDrawn(image, true))
        hub.onDraw(true, true, true, events::add)
        assertEquals(1, events.count { it == "startup_hub_full_draw" })
    }

    @Test fun composedOffscreenAndClippedPrefetchCannotHoldFullDrawOpen() {
        val hub = Wp05HubDraw().apply { viewport = Rect(0f, 0f, 100f, 100f) }
        val visible = Wp05HubDraw.Image().apply { bounds = Rect(10f, 10f, 30f, 30f) }
        val offscreen = Wp05HubDraw.Image().apply { bounds = Rect(120f, 10f, 140f, 30f) }
        val clipped = Wp05HubDraw.Image() // boundsInWindow reports zero for a fully clipped item.
        listOf(visible, offscreen, clipped).forEach(hub::add)
        hub.imageDrawn(visible, true)
        val events = mutableListOf<String>()
        hub.onDraw(true, true, true, events::add)
        assertEquals(1, events.count { it == "startup_hub_full_draw" })
        offscreen.bounds = Rect(40f, 10f, 60f, 30f)
        assertFalse(hub.artworkDrawn())
        hub.remove(offscreen)
        assertTrue(hub.artworkDrawn())
    }

    @Test fun pendingRequestAndRealErrorFallbackMustActuallyDrawBeforeReady() {
        val hub = Wp05HubDraw().apply { viewport = Rect(0f, 0f, 100f, 100f) }
        val image = Wp05HubDraw.Image().apply { bounds = hub.viewport }
        hub.add(image)
        val events = mutableListOf<String>()
        hub.imageDrawn(image, false)
        hub.onDraw(true, true, true, events::add)
        assertFalse(events.contains("startup_hub_full_draw"))
        hub.imageDrawn(image, true)
        hub.onDraw(true, true, true, events::add)
        assertTrue(events.contains("startup_hub_full_draw"))
        // The same slot can be reused; its old success/error must not settle a new request.
        hub.imageDrawn(image, false)
        assertFalse(hub.artworkDrawn())
    }
}
