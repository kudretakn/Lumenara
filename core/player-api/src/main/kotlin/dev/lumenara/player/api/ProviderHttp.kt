package dev.lumenara.player.api

import java.io.IOException
import okhttp3.OkHttpClient

/** One identity for provider APIs, artwork and both playback engines. */
object ProviderHttp {
    const val USER_AGENT = "VLC/3.0.21 LibVLC/3.0.21"
    const val ALTERNATIVE_USER_AGENT = "Lavf/61.7.100"

    class TlsDowngrade : IOException("Provider TLS downgrade blocked")
    private class TlsState(var secure: Boolean)

    // Keep in sync with app network_security_config.xml. A provider-supplied URL cannot
    // opt a built-in service into HTTP, even through artwork, playback or a redirect.
    private val builtInDomains = setOf("github.com", "githubusercontent.com", "githubassets.com",
        "themoviedb.org", "tmdb.org", "opensubtitles.com", "subdl.com", "youtube.com")

    fun isBuiltInHost(host: String): Boolean {
        val normalized = host.trimEnd('.').lowercase(java.util.Locale.ROOT)
        return builtInDomains.any { normalized == it || normalized.endsWith(".$it") }
    }

    private fun checkCleartext(url: okhttp3.HttpUrl) {
        if (!url.isHttps && isBuiltInHost(url.host)) throw IOException("Built-in service requires HTTPS")
    }

    /** Explicit HTTP works; a redirect chain may upgrade TLS but can never downgrade it.
     * Use OkHttp's redirect machinery so callers that disable redirects still control them.
     */
    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .followSslRedirects(true)
        .addInterceptor { chain ->
            val request = chain.request()
            checkCleartext(request.url)
            chain.proceed(request.newBuilder()
                .header("User-Agent", request.header("User-Agent") ?: USER_AGENT)
                .tag(TlsState::class.java, TlsState(request.url.isHttps)).build())
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            checkCleartext(request.url)
            val state = request.tag(TlsState::class.java)
            if (state?.secure == true && !request.url.isHttps) throw TlsDowngrade()
            if (request.url.isHttps) state?.secure = true
            chain.proceed(request)
        }
}
