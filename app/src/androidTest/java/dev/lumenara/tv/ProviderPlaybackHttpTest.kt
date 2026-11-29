package dev.lumenara.tv

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.player.api.ProviderHttp
import dev.lumenara.player.createPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Uses the actual Media3 factory; engine selection/routing is outside this change. */
@androidx.annotation.OptIn(UnstableApi::class)
class ProviderPlaybackHttpTest {
    @Test fun media3HttpInputUsesPlayerIdentityWithLegacyFalseFlag(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fixture = instrumentation.context.assets.open("lumenara-test.ts").use { it.readBytes() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(fixture)))
            // url() lazily starts the server (including DNS); prepare the fixture on IO.
            server.start()
            val media = MediaItem.fromUri(server.url("/live.ts").toString())
            var player: androidx.media3.exoplayer.ExoPlayer? = null
            try {
                instrumentation.runOnMainSync {
                    player = createPlayer(instrumentation.targetContext, false, automaticRetries = false).apply {
                        setMediaItem(media)
                        prepare()
                    }
                }
                val request = server.takeRequest(10, TimeUnit.SECONDS)
                assertNotNull(request)
                assertEquals(ProviderHttp.USER_AGENT, request!!.getHeader("User-Agent"))
            } finally {
                instrumentation.runOnMainSync { player?.release() }
            }
        }
    }
}
