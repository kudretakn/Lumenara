package dev.lumenara.data

import java.io.IOException
import java.io.File
import java.io.Closeable
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import dev.lumenara.player.api.ProviderHttp

object Transport {
    /** Internal marker, consumed before any bytes reach the server. */
    const val IMAGE_HTTP_HEADER = "X-Lumenara-Image-Http"

    private data class ImagePermission(val allowHttp: Boolean)

    /** Dedicated, credential-free client; reject URL userinfo on every redirect hop. */
    fun imageClient(): OkHttpClient = providerBase.newBuilder()
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE)
        .proxyAuthenticator(okhttp3.Authenticator.NONE)

        .addInterceptor { chain ->
            val request = chain.request()
            val permission = ImagePermission(request.header(IMAGE_HTTP_HEADER) == "true")
            if (!imageUrlAllowed(request.url, permission.allowHttp)) throw IOException("Image URL blocked")
            chain.proceed(request.newBuilder().removeHeader(IMAGE_HTTP_HEADER)
                .tag(ImagePermission::class.java, permission).build())
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (!imageUrlAllowed(request.url, request.tag(ImagePermission::class.java)?.allowHttp == true))
                throw IOException("Image URL blocked")
            chain.proceed(request.newBuilder().removeHeader("Cookie").removeHeader("Cookie2")
                .removeHeader("Authorization").removeHeader("Proxy-Authorization").build())
        }
        .build()

    internal fun imageUrlAllowed(url: okhttp3.HttpUrl, allowHttp: Boolean): Boolean =
        (url.isHttps || !ProviderHttp.isBuiltInHost(url.host)) &&
            url.username.isEmpty() && url.password.isEmpty()

    private val providerBase =
        ProviderHttp.configure(OkHttpClient.Builder())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()

    // Separate pool, dispatcher and policy: source test trust/HTTP settings never reach services.
    private val serviceBase = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            if (!chain.request().url.isHttps) throw IOException("HTTPS required")
            chain.proceed(chain.request())
        }
        // Check every redirect hop before sending headers or a body, including to unknown CDNs.
        .addNetworkInterceptor { chain ->
            if (!chain.request().url.isHttps) throw ProviderHttp.TlsDowngrade()
            chain.proceed(chain.request())
        }
        .build()

    /** Built-in services, including release metadata and APKs, are always HTTPS-only. */
    fun serviceClient(): OkHttpClient = serviceBase

    /** Only user-provided IPTV APIs, playlists, guides and streams use automatic HTTP. */
    fun providerClient(): OkHttpClient = testClient ?: providerBase

    @Volatile private var testClient: OkHttpClient? = null

    /** Instrumentation supplies an ephemeral local CA; production always uses system trust. */
    @androidx.annotation.VisibleForTesting
    @JvmName("replaceClientForTesting")
    internal fun replaceClientForTesting(client: OkHttpClient?): OkHttpClient? =
        testClient.also { testClient = client }

    // Retain the strict contract for existing callers. Provider paths use providerClient explicitly,
    // so a legacy source flag of false does not disable automatic HTTP for that source.
    fun client(allowHttp: Boolean): OkHttpClient = if (allowHttp) providerClient() else serviceClient()

    fun <T> read(url: String, allowHttp: Boolean, parse: (java.io.InputStream, String) -> T): T {
        return read(url, allowHttp, null, parse)
    }

    internal fun <T> read(url: String, allowHttp: Boolean, calls: ImportCalls?,
        parse: (java.io.InputStream, String) -> T): T = wp16Operation(Wp16Stage.TRANSPORT) {
        val request = Request.Builder().url(url).get().build()
        execute(request, allowHttp, calls) { response ->
            validate(response, allowHttp)
            parse(
                bounded(checkNotNull(response.body).byteStream()),
                response.request.url.toString(),
            )
        }
    }

    internal fun probe(url: String, calls: ImportCalls?): org.json.JSONObject? =
        execute(Request.Builder().url(url).header("Connection", "close").build(), true, calls, timeoutMillis = 8_000L) { response ->
            if (response.code in listOf(400, 404, 405)) null
            else {
                // Account evidence can also accompany a 401/403 response.
                val account = responseAccount(response)
                account?.let {
                    calls?.account(XtreamAccount.parse(it))
                    XtreamAccount.parse(it)?.failure(response.code.takeUnless { response.isSuccessful },
                        it.optJSONObject("user_info")?.optInt("auth") != 1)?.let { failure -> throw failure }
                }
                validate(response, true)
                account
            }
        }

    internal fun resolveBase(address: String, allowHttp: Boolean, calls: ImportCalls? = null): String {
        try {
            val url = address.trim().toHttpUrl()
            if (url.username.isNotEmpty() || url.password.isNotEmpty())
                throw SourceFailure("Sunucu adresindeki kullanıcı bilgilerini kaldırın; kullanıcı adı ve şifre alanlarını kullanın.")
            return execute(Request.Builder().url(url).build(), allowHttp, calls) { response ->
                // Many Xtream hosts have no web page at their root (401/403/404).
                // Resolve the URL here; the account endpoint validates the provider next.
                if (response.code in 300..399 || response.code == 429 || response.code >= 500) validate(response, allowHttp)
                val resolved = response.request.url.newBuilder()
                    .username("").password("").query(null).fragment(null)
                val segments = response.request.url.pathSegments
                if (segments.last().contains('.')) resolved.removePathSegment(segments.lastIndex)
                resolved.build().toString().trimEnd('/')
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: SourceFailure) {
            throw error
        } catch (error: Exception) {
            throw wp16Failure(error, Wp16Stage.RESOLVE)
        }
    }

    private fun <T> execute(request: Request, allowHttp: Boolean, calls: ImportCalls?,
        timeoutMillis: Long? = 180_000L, read: (Response) -> T): T {
        var userAgent = calls?.userAgent ?: ProviderHttp.USER_AGENT
        var alternativeTried = userAgent == ProviderHttp.ALTERNATIVE_USER_AGENT
        var transientAttempts = 0
        while (true) {
            calls?.checkActive()
            val pool = calls?.connectionPool ?: if (request.header("Connection") == "close")
                okhttp3.ConnectionPool(0, 1, TimeUnit.NANOSECONDS) else null
            val http = providerClient().let { if (pool != null) it.newBuilder().connectionPool(pool).build() else it }
            val call = http.newCall(request.newBuilder().header("User-Agent", userAgent)
                .apply { if (calls != null) header("Connection", "close") }.build())
            if (timeoutMillis != null) call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
            calls?.track(call)
            var waitMillis = 0L
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        // Fixed category + status only. No URL, request, exception or credentials.
                        runCatching { android.util.Log.i("LumenaraSource", "SOURCE_HTTP|HTTP_${response.code}") }
                    }
                    if (response.code == 401 || response.code == 403) {
                        val evidence = responseAccount(response)
                        val account = evidence?.let(XtreamAccount::parse) ?: cachedAccount(request.url, calls)
                        if (evidence != null) calls?.account(account)
                        account?.failure(response.code)?.let { throw it }
                    }
                    if (response.code == 403 && !alternativeTried) {
                        alternativeTried = true
                        userAgent = ProviderHttp.ALTERNATIVE_USER_AGENT
                        calls?.userAgent = userAgent
                    } else if (response.code in listOf(429, 503) && ++transientAttempts < 3) {
                        waitMillis = retryDelayMillis(response.header("Retry-After"), transientAttempts)
                    } else return read(response)
                }
            } catch (error: Exception) {
                throw wp16Failure(error, Wp16Stage.TRANSPORT)
            } finally { calls?.release(call) }
            // Slice the delay so cancellation remains responsive even between HTTP calls.
            while (waitMillis > 0) {
                calls?.checkActive()
                val slice = minOf(100L, waitMillis)
                Thread.sleep(slice)
                waitMillis -= slice
            }
        }
    }

    internal fun retryDelayMillis(value: String?, attempt: Int, now: Long = System.currentTimeMillis()): Long {
        val seconds = value?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val dateDelay = if (seconds == null && value != null) runCatching {
            java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli() - now
        }.getOrNull() else null
        val requested = seconds?.coerceAtMost(10)?.times(1000) ?: dateDelay ?: 0L
        return maxOf(500L * (1L shl (attempt - 1).coerceIn(0, 4)), requested).coerceAtMost(10_000L)
    }

    // Keep large bodies on disk: equality must be known before parsing or opening a DB transaction.
    internal fun download(url: String, allowHttp: Boolean, cache: File, previous: FetchState = FetchState(),
        limit: Long = 64L * 1024 * 1024, checkActive: () -> Unit = {}, calls: ImportCalls? = null,
        progress: (Long) -> Unit = {}, stallWindowMillis: Long = 60_000L,
        stallMinimumBytes: Long = 64L * 1024, spool: EncryptedSpool = EncryptedSpool.ephemeral()): Download =
        wp16Operation(Wp16Stage.TRANSPORT) {
        require(stallWindowMillis > 0 && stallMinimumBytes > 0)
        checkActive()
        val request = Request.Builder().url(url).apply {
            if (previous.etag.isNotEmpty()) header("If-None-Match", previous.etag)
            if (previous.modified.isNotEmpty()) header("If-Modified-Since", previous.modified)
        }.build()
        execute(request, allowHttp, calls, timeoutMillis = null) { response ->
            checkActive()
            if (response.code == 304) {
                if (previous.digest.isEmpty() || (previous.etag.isEmpty() && previous.modified.isEmpty()))
                    throw SourceFailure("Sağlayıcı beklenmeyen HTTP 304 yanıtını verdi.")
                // A redirect can change the base of relative playlist entries. A 304 alone
                // cannot establish that those entries still describe the imported catalog.
                if (previous.finalUrl != response.request.url.toString()) {
                    response.close()
                    return@execute download(url, allowHttp, cache, limit = limit, checkActive = checkActive,
                        calls = calls, progress = progress, stallWindowMillis = stallWindowMillis,
                        stallMinimumBytes = stallMinimumBytes, spool = spool)
                }
                return@execute Download(null, response.request.url.toString(), previous.copy(
                    etag = response.header("ETag") ?: previous.etag,
                    modified = response.header("Last-Modified") ?: previous.modified,
                ), true)
            }
            validate(response, allowHttp)
            val file = spool.create(cache)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(bounded(checkNotNull(response.body).byteStream(), limit), digest).use { input ->
                    file.write { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        var reported = 0L
                        val stall = DownloadStall(stallWindowMillis, stallMinimumBytes)
                        progress(0)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            stall.received(count.coerceAtLeast(0))
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            total += count
                            if (total - reported >= 256 * 1024) {
                                progress(total)
                                reported = total
                            }
                        }
                        progress(total)
                    }
                }
                checkActive()
                val state = FetchState(response.header("ETag").orEmpty(), response.header("Last-Modified").orEmpty(),
                    digest.digest().joinToString("") { "%02x".format(it) })
                // Relative M3U entries depend on the final URL as well as the body.
                Download(file, response.request.url.toString(), state,
                    state.digest == previous.digest && previous.finalUrl == response.request.url.toString())
            } catch (error: Throwable) {
                file.close()
                throw error
            }
        }
    }

    /** Check a rolling window, so an early burst cannot hide a later trickle. */
    internal class DownloadStall(
        windowMillis: Long,
        private val minimumBytes: Long,
        private val now: () -> Long = System::nanoTime,
    ) {
        private val windowNanos = TimeUnit.MILLISECONDS.toNanos(windowMillis)
        private val started = now()
        private val arrivals = ArrayDeque<Pair<Long, Int>>()
        private var bytes = 0L

        fun received(count: Int) {
            val currentTime = now()
            while (arrivals.isNotEmpty() && currentTime - arrivals.first.first >= windowNanos) {
                bytes -= arrivals.removeFirst().second
            }
            if (count > 0) {
                arrivals.addLast(currentTime to count)
                bytes += count
            }
            // Retain only enough recent arrivals to establish the minimum throughput.
            while (arrivals.isNotEmpty() && bytes - arrivals.first.second >= minimumBytes) {
                bytes -= arrivals.removeFirst().second
            }
            if (currentTime - started >= windowNanos && bytes < minimumBytes)
                throw java.io.InterruptedIOException("Download stalled")
        }
    }

    private fun responseAccount(response: Response): org.json.JSONObject? {
        if (!response.request.url.encodedPath.endsWith("/player_api.php") ||
            response.request.url.queryParameter("action") != null) return null
        return runCatching { org.json.JSONObject(response.peekBody(256 * 1024L).string()) }
            .getOrNull()?.takeIf { it.optJSONObject("user_info") != null }
    }

    private fun cachedAccount(url: okhttp3.HttpUrl, calls: ImportCalls?): XtreamAccount? {
        // Scope account evidence to this exact provider and credentials, never another source.
        val key = url.newBuilder().query(null)
            .addQueryParameter("username", url.queryParameter("username"))
            .addQueryParameter("password", url.queryParameter("password")).build().toString()
        return calls?.accounts?.get(key)?.let(XtreamAccount::parse)
    }

    private fun validate(response: Response, allowHttp: Boolean) {
        if (response.code in listOf(300, 301, 302, 303, 307, 308)) {
            val target = response.header("Location")?.let { response.request.url.resolve(it) }
            if (response.request.url.isHttps && target != null && !target.isHttps)
                throw SourceFailure(
                    "Sağlayıcı güvenli bağlantıyı HTTP’ye yönlendiriyor. Sağlayıcınızdan doğru adresi isteyin."
                )
            throw SourceFailure(
                "Sağlayıcı geçerli bir yönlendirme adresi vermedi (HTTP ${response.code}). Liste adresini kontrol edin."
            )
        }
        if (!response.isSuccessful)
            throw providerFailure(response.code)
    }
}

internal data class FetchState(val etag: String = "", val modified: String = "", val digest: String = "", val finalUrl: String = "") {
    fun encode(): String = org.json.JSONObject().put("etag", etag).put("modified", modified)
        .put("digest", digest).put("url", finalUrl).toString()

    companion object {
        fun decode(value: String): FetchState = runCatching {
            org.json.JSONObject(value).let {
                FetchState(it.optString("etag"), it.optString("modified"), it.optString("digest"), it.optString("url"))
            }
        }.getOrDefault(FetchState())
    }
}

internal class Download(private val file: EncryptedSpool.Blob?, val finalUrl: String, state: FetchState, val unchanged: Boolean) : Closeable {
    val state = state.copy(finalUrl = finalUrl)
    suspend fun importIfChanged(applyImport: suspend () -> Unit): Boolean {
        if (unchanged) return false
        applyImport()
        return true
    }
    fun <T> read(parse: (java.io.InputStream, String) -> T): T = wp16Operation(Wp16Stage.CATALOG_PARSE) {
        checkNotNull(file).input().use { input ->
            // Parsers may close early or stop at the JSON/XML end marker. Authenticate all
            // remaining records and the EOF tag before publishing any parsed catalogue.
            val borrowed = object : java.io.FilterInputStream(input) { override fun close() = Unit }
            val result = parse(borrowed, finalUrl)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (input.read(buffer) != -1) { /* bounded drain; never accumulate plaintext */ }
            result
        }
    }
    override fun close() { file?.close() }
}

class SourceFailure(message: String) : Exception(message) {
    internal var diagnostic: String = "DATA_FAILED|IMPORT|SourceFailure"
    var category: SourceError? = null
        internal set
    var httpStatus: Int? = null
        internal set
    val diagnosticCode: String get() = diagnostic
}
