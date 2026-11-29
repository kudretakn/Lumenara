package dev.lumenara.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Pure parsing: no network access and no credentials in error messages. */
data class SourceAddress(
    val playlist: String,
    val panel: String,
    val host: String,
    val user: String,
    val password: String,
    val panelHint: Boolean,
    val playlistHint: Boolean,
) {
    val hasCredentials: Boolean get() = user.isNotEmpty() && password.isNotEmpty()

    companion object {
        fun parse(value: String, user: String = "", password: String = ""): SourceAddress {
            val text = value.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) throw sourceFailure(SourceError.ADDRESS)
            // Scheme-less IPTV addresses conventionally mean HTTP. Explicit HTTPS is never changed.
            val normalized = if (text.contains("://")) text else "http://$text"
            val url = normalized.toHttpUrlOrNull() ?: throw sourceFailure(SourceError.ADDRESS)
            val leaf = url.pathSegments.last().lowercase(java.util.Locale.ROOT)
            val endpoint = leaf in setOf("get.php", "player_api.php", "panel_api.php", "xmltv.php")
            val panel = url.newBuilder().username("").password("").query(null).fragment(null).apply {
                if (leaf.contains('.')) removePathSegment(url.pathSegments.lastIndex)
            }.build().toString().trimEnd('/')
            return SourceAddress(
                url.newBuilder().username("").password("").fragment(null).build().toString(), panel, url.host,
                user.ifEmpty { url.queryParameter("username") ?: url.username },
                password.ifEmpty { url.queryParameter("password") ?: url.password },
                endpoint || url.encodedPath.endsWith("/"),
                leaf.endsWith(".m3u") || leaf.endsWith(".m3u8") || leaf == "get.php",
            )
        }
    }
}

internal fun probeSourceAccount(spec: SourceSpec, calls: ImportCalls?): XtreamAccount? {
    if (spec.address.startsWith("content://")) return null
    val parsed = SourceAddress.parse(spec.address, spec.user, spec.password)
    if (!parsed.panelHint && !parsed.hasCredentials) return null
    return Xtream(SourceSpec(parsed.panel, true, parsed.user, parsed.password), calls)
        .probeAccount()?.let(XtreamAccount::parse)
}

/** Runs under SourceImports' mutex. Probe results are reused by Xtream.prepare, never raced. */
internal fun detectSource(spec: SourceSpec, calls: ImportCalls?, progress: ImportProgress?,
    cache: java.io.File? = null, spool: EncryptedSpool = EncryptedSpool.ephemeral()): SourceSpec {
    if (spec.address.startsWith("content://")) return spec.copy(allowHttp = true)
    progress?.report("Adres çözülüyor…")
    val parsed = SourceAddress.parse(spec.address, spec.user, spec.password)
    var target = parsed
    progress?.report("Bağlanılıyor…")
    // Unknown/short links are fetched once, then reused as the playlist if applicable.
    // Do not send a speculative account request to every ordinary M3U endpoint.
    if (!parsed.hasCredentials && !parsed.panelHint && !parsed.playlistHint && calls != null && cache != null) {
        val body = Transport.download(parsed.playlist, true, cache, calls = calls, spool = spool,
            checkActive = calls::checkActive,
            progress = { progress?.report("Liste indiriliyor · ${it / (1024 * 1024)} MB") })
        calls.prefetched = body
        target = SourceAddress.parse(body.finalUrl)
        val playlist = body.read { input, _ ->
            val prefix = ByteArray(1024)
            val size = input.read(prefix)
            size > 0 && String(prefix, 0, size, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")
        }
        if (playlist && !target.hasCredentials) return SourceSpec(parsed.playlist, true)
    }
    val shouldProbe = target.panelHint || !target.playlistHint || target.hasCredentials
    if (shouldProbe) {
        val candidate = SourceSpec(target.panel, true, target.user, target.password)
        progress?.report("Bağlanılıyor…")
        val account = Xtream(candidate, calls).probeAccount()
        if (account != null) {
            if (!target.hasCredentials) throw sourceFailure(SourceError.CREDENTIALS_REQUIRED)
            calls?.closePrefetched()
            return candidate
        }
    }
    // A non-Xtream URL keeps its full query (signed/token-based M3U links included).
    return SourceSpec(parsed.playlist, true)
}
