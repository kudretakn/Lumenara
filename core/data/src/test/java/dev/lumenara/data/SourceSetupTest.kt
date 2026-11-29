package dev.lumenara.data

import dev.lumenara.player.api.ProviderHttp
import java.net.UnknownHostException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceSetupTest {
    @get:Rule val cache = TemporaryFolder()

    @Test fun parsesSchemesPortsPrefixesAndEmbeddedCredentials() {
        val address = SourceAddress.parse(" panel.example:8080/prefix/get.php?username=a%20b&password=p%26s&type=m3u_plus ")
        assertEquals("http://panel.example:8080/prefix", address.panel)
        assertEquals("a b", address.user)
        assertEquals("p&s", address.password)
        assertTrue(address.hasCredentials)
        assertTrue(address.playlist.contains("type=m3u_plus"))
        assertEquals("https://panel.example/prefix", SourceAddress.parse("https://panel.example/prefix/player_api.php?username=u&password=p").panel)
        assertEquals("https://panel.example/list.m3u?token=x", SourceAddress.parse("https://panel.example/list.m3u?token=x#fragment").playlist)
        assertEquals("panel.example", SourceAddress.parse("https://u:p@panel.example/").host)
        for (input in listOf("", "ftp://host/list", "not an address", "https://")) {
            val failure = runCatching { SourceAddress.parse(input) }.exceptionOrNull() as SourceFailure
            assertEquals(SourceError.ADDRESS, failure.category)
        }
    }

    @Test fun defaultOkhttpIsRejectedButPlayerIdentitySucceeds() = MockWebServer().use { server ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse()
                .setResponseCode(if (request.getHeader("User-Agent")?.startsWith("okhttp/") == true) 403 else 200)
                .setBody("ok")
        }
        OkHttpClient().newCall(Request.Builder().url(server.url("/list.m3u")).build()).execute().use { assertEquals(403, it.code) }
        assertEquals("ok", Transport.read(server.url("/list.m3u").toString(), false) { input, _ -> input.reader().readText() })
        server.takeRequest()
        assertEquals(ProviderHttp.USER_AGENT, server.takeRequest().getHeader("User-Agent"))
    }

    @Test fun forbiddenRetriesOnceWithAlternativeAndKeepsItForThisImport() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setBody("ok"))
        server.enqueue(MockResponse().setBody("next"))
        val calls = ImportCalls()
        repeat(2) { Transport.read(server.url("/list").toString(), false, calls) { input, _ -> input.readBytes() } }
        assertEquals(ProviderHttp.USER_AGENT, server.takeRequest().getHeader("User-Agent"))
        repeat(2) { assertEquals(ProviderHttp.ALTERNATIVE_USER_AGENT, server.takeRequest().getHeader("User-Agent")) }
    }

    @Test fun persistentForbiddenHasExactActionableMessageAndSafeStatus() = MockWebServer().use { server ->
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
        val failure = runCatching { Transport.read(server.url("/secret?password=hidden").toString(), false) { _, _ -> } }.exceptionOrNull() as SourceFailure
        assertEquals("Sağlayıcı bu cihazın bağlantısını reddetti (403). Hesabınız başka bir cihazda açık olabilir ya da sağlayıcı bu uygulamaya izin vermiyor.", failure.message)
        assertEquals(403, failure.httpStatus)
        assertEquals("SOURCE_UNAVAILABLE|HTTP_403", failure.diagnosticCode)
        assertNull(failure.cause)
        assertEquals(2, server.requestCount)
    }

    @Test fun transientStatusesHonorRetryAfterAndStopAtThreeAttempts() {
        for (code in listOf(503, 429)) MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "1"))
            server.enqueue(MockResponse().setBody("ok"))
            val start = System.nanoTime()
            assertEquals("ok", Transport.read(server.url("/list").toString(), false) { input, _ -> input.reader().readText() })
            assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 900)
            repeat(3) { server.enqueue(MockResponse().setResponseCode(code)) }
            val failure = runCatching { Transport.read(server.url("/list").toString(), false) { _, _ -> } }.exceptionOrNull() as SourceFailure
            assertEquals(code, failure.httpStatus)
            if (code == 503) assertEquals("Sağlayıcı şu an yanıt vermiyor (503), biraz sonra tekrar deneyin.", failure.message)
            assertEquals(5, server.requestCount)
        }
        assertEquals(10_000L, Transport.retryDelayMillis("999999999", 1))
        assertEquals(500L, Transport.retryDelayMillis("nonsense", 1))
        assertEquals(1_000L, Transport.retryDelayMillis(null, 2))
        assertEquals(10_000L, Transport.retryDelayMillis("Wed, 01 Jan 2031 00:00:00 GMT", 1, 0))
    }

    @Test fun apiPlaylistEpgAndArtworkUseSameIdentityAndSequentialAccountIsReused() = MockWebServer().use { server ->
        val calls = ImportCalls()
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1}}"""))
        repeat(6) { server.enqueue(MockResponse().setBody("[]")) }
        val spec = detectSource(SourceSpec(server.url("/get.php?username=u&password=p").toString(), false), calls, null)
        Xtream(spec, calls).prepare(cache.root, FetchState()).close()
        // No root-page request and no second account probe. Every response closes its setup connection.
        repeat(7) { index ->
            val request = server.takeRequest()
            assertEquals(ProviderHttp.USER_AGENT, request.getHeader("User-Agent"))
            assertEquals(0, request.sequenceNumber)
            assertEquals("close", request.getHeader("Connection"))
        }
        for (path in listOf("/list.m3u", "/xmltv.php")) {
            server.enqueue(MockResponse().setBody("body"))
            Transport.download(server.url(path).toString(), false, cache.root).close()
            assertEquals(ProviderHttp.USER_AGENT, server.takeRequest().getHeader("User-Agent"))
        }
        server.enqueue(MockResponse().setBody("image"))
        Transport.imageClient().newCall(Request.Builder().url(server.url("/logo.png")).build()).execute().close()
        assertEquals(ProviderHttp.USER_AGENT, server.takeRequest().getHeader("User-Agent"))
    }

    @Test fun unknownPlaylistIsDownloadedOnlyOnceAndRedirectedGetLinkIsDetected() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXTINF:-1,One\nhttp://stream.example/1.ts"))
        val calls = ImportCalls()
        val spec = detectSource(SourceSpec(server.url("/short").toString(), false), calls, null, cache.root)
        assertEquals("", spec.user)
        calls.takePrefetched()!!.use { assertTrue(it.read { input, _ -> input.reader().readText() }.startsWith("#EXTM3U")) }
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/get.php?username=u&password=p"))
        server.enqueue(MockResponse().setBody("#EXTM3U\n"))
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1}}"""))
        val panel = detectSource(SourceSpec(server.url("/vip").toString(), false), calls, null, cache.root)
        assertEquals("u", panel.user)
        assertNull(calls.prefetched)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun invalidAccountExpiredAccountAndM3uFallbackAreDistinct() = MockWebServer().use { server ->
        val spec = SourceSpec(server.url("/get.php?username=u&password=p").toString(), false)
        for ((json, expected) in listOf(
            """{"user_info":{"auth":0}}""" to SourceError.CREDENTIALS,
            """{"user_info":{"auth":1,"status":"Expired"}}""" to SourceError.EXPIRED)) {
            server.enqueue(MockResponse().setBody(json))
            assertEquals(expected, (runCatching { detectSource(spec, ImportCalls(), null) }.exceptionOrNull() as SourceFailure).category)
        }
        server.enqueue(MockResponse().setResponseCode(404))
        val fallback = detectSource(spec, ImportCalls(), null)
        assertEquals("", fallback.user)
        assertEquals(spec.address, fallback.address)
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":0}}"""))
        assertEquals(SourceError.CREDENTIALS_REQUIRED, (runCatching {
            detectSource(SourceSpec(server.url("/").toString(), false), ImportCalls(), null)
        }.exceptionOrNull() as SourceFailure).category)
    }

    @Test fun missingAccountIsRequestedOnlyAfterTheProbeAndRootM3uStillWorks() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setResponseCode(401))
        val failure = runCatching {
            detectSource(SourceSpec(server.url("/").toString(), false), ImportCalls(), null)
        }.exceptionOrNull() as SourceFailure
        assertEquals(SourceError.CREDENTIALS_REQUIRED, failure.category)
        assertEquals(401, failure.httpStatus)
        server.enqueue(MockResponse().setResponseCode(404))
        val root = detectSource(SourceSpec(server.url("/").toString(), false), ImportCalls(), null)
        assertEquals("", root.user)
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXTINF:-1,One\nhttp://example.test/live.ts"))
        Transport.download(root.address, false, cache.root).use { assertFalse(it.unchanged) }
        assertEquals(3, server.requestCount)
    }

    @Test fun backoffCanBeCancelledWithoutAnotherRequest() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "10"))
            val import = async(Dispatchers.IO) {
                SourceImports(Mutex()).run {
                    Transport.read(server.url("/list").toString(), false,
                        kotlinx.coroutines.currentCoroutineContext()[ImportCalls]) { _, _ -> }
                }
            }
            assertNotNull(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
            import.cancelAndJoin()
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun explicitNoRedirectPolicyIsPreservedForCredentialedNonProviderClients() = MockWebServer().use { server ->
        val tls = Wp21TlsFixture()
        server.useHttps(tls.serverSocketFactory, false)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next"))
        tls.client(false).newBuilder().followRedirects(false).build()
            .newCall(Request.Builder().url(server.url("/first")).build()).execute().use {
                assertEquals(302, it.code)
            }
        assertEquals(1, server.requestCount)
    }

    @Test fun networkFailuresMapToSafeTurkishCategories() {
        for ((error, category) in listOf(
            UnknownHostException("secret") to SourceError.ADDRESS,
            NoRouteToHostException("secret") to SourceError.OFFLINE,
            SocketTimeoutException("secret") to SourceError.TIMEOUT)) {
            val failure = wp16Failure(error, Wp16Stage.TRANSPORT) as SourceFailure
            assertEquals(category, failure.category)
            assertEquals(category.text, failure.message)
            assertNull(failure.cause)
        }
    }
}
