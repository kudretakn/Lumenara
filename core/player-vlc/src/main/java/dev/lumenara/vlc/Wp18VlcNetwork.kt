package dev.lumenara.vlc

import dev.lumenara.player.api.PlaybackNetwork
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Standalone input-reader compatibility. Production playback injects the app's Transport. */
internal object Wp18VlcNetwork : PlaybackNetwork {
    private val base by lazy {
        dev.lumenara.player.api.ProviderHttp.configure(OkHttpClient.Builder())
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    }
    // Kept in the interface for stored-source compatibility; the old flag is inert.
    override fun client(allowHttp: Boolean) = base
}
