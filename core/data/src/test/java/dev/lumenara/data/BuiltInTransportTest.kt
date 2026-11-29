package dev.lumenara.data

import dev.lumenara.player.api.ProviderHttp
import java.io.File
import java.io.IOException
import java.net.InetAddress
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class BuiltInTransportTest {
    private fun loopbackDns(onLookup: () -> Unit = {}) = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            onLookup()
            return listOf(InetAddress.getLoopbackAddress())
        }
    }

    @Test fun serviceClientsRejectInitialHttpBeforeDnsOrRequest() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("must not be read"))
        for (client in listOf(Transport.serviceClient(), Transport.client(false))) {
            var lookedUp = false
            val guarded = client.newBuilder().dns(loopbackDns {
                lookedUp = true
            }).build()
            for (host in listOf("localhost", "api.github.com", "api.themoviedb.org",
                "api.opensubtitles.com", "api.subdl.com", "unknown-download.example")) {
                val url = server.url("/private").newBuilder().host(host).build()
                val error = runCatching {
                    guarded.newCall(Request.Builder().url(url).build()).execute().close()
                }.exceptionOrNull()
                assertTrue("HTTP accepted for $host", error is IOException)
            }
            assertFalse(lookedUp)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun productionApkDownloaderRejectsHttpWithoutWritingBytes() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("untrusted APK"))
        val file = File.createTempFile("built-in-http-", ".apk")
        try {
            assertTrue(runCatching {
                Updates.downloadApk(server.url("/app.apk").toString(), file)
            }.exceptionOrNull() is IOException)
            assertEquals(0, server.requestCount)
            assertEquals(0L, file.length())
        } finally { file.delete() }
    }

    @Test fun serviceClientAcceptsTlsButRejectsDowngradeToUnknownHost() {
        val tls = Wp21TlsFixture()
        MockWebServer().use { http ->
            MockWebServer().use { https ->
                https.useHttps(tls.serverSocketFactory, false)
                http.enqueue(MockResponse().setBody("must not be read"))
                https.enqueue(MockResponse().setBody("secure"))
                val client = tls.client(false)
                client.newCall(Request.Builder().url(https.url("/secure")).build()).execute().use {
                    assertEquals("secure", it.body!!.string())
                }
                https.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next"))
                https.enqueue(MockResponse().setResponseCode(302).setHeader("Location", http.url("/apk")))
                assertTrue(runCatching {
                    client.newCall(Request.Builder().url(https.url("/release")).build()).execute().close()
                }.exceptionOrNull() is IOException)
                assertEquals(3, https.requestCount)
                assertEquals(0, http.requestCount)
            }
        }
    }

    @Test fun providerOverrideCannotChangeBuiltInServicePolicyOrPool() {
        val service = Transport.serviceClient()
        assertNotSame(Transport.providerClient().connectionPool, service.connectionPool)
        assertNotSame(Transport.providerClient().dispatcher, service.dispatcher)
        val provider = OkHttpClient()
        val previous = Transport.replaceClientForTesting(provider)
        try {
            assertSame(provider, Transport.providerClient())
            assertSame(service, Transport.serviceClient())
            assertSame(service, Transport.client(false))
            assertNotSame(provider.connectionPool, service.connectionPool)
            assertNotSame(provider.dispatcher, service.dispatcher)
        } finally { Transport.replaceClientForTesting(previous) }
    }

    @Test fun providerAndImageClientsCannotOptBuiltInHostsIntoHttp() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("must not be read"))
        val hosts = listOf("github.com", "api.github.com", "release-assets.githubusercontent.com",
            "github.githubassets.com", "api.themoviedb.org", "image.tmdb.org",
            "api.opensubtitles.com", "dl.subdl.com", "www.youtube.com", "api.github.com.")
        // The shared policy also constructs Media3 and standalone VLC clients.
        for (client in listOf(Transport.providerClient(), Transport.imageClient(),
            ProviderHttp.configure(OkHttpClient.Builder()).build())) {
            var lookedUp = false
            val guarded = client.newBuilder().dns(loopbackDns {
                lookedUp = true
            }).build()
            for (host in hosts) {
                val url = server.url("/resource").newBuilder().host(host).build()
                val error = runCatching {
                    guarded.newCall(Request.Builder().url(url)
                        .header(Transport.IMAGE_HTTP_HEADER, "true").build()).execute().close()
                }.exceptionOrNull()
                assertTrue("HTTP accepted for $host", error is IOException)
            }
            assertFalse(lookedUp)
        }
        assertEquals(0, server.requestCount)
        assertFalse(ProviderHttp.isBuiltInHost("github.com.provider.example"))
    }

    @Test fun providerHttpRedirectCannotReachBuiltInHttpHost() {
        for (client in listOf(Transport.providerClient(), Transport.imageClient())) {
            MockWebServer().use { server ->
                val target = server.url("/private").newBuilder().host("api.github.com").build()
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target))
                server.enqueue(MockResponse().setBody("must not be read"))
                val guarded = client.newBuilder().dns(loopbackDns()).build()
                assertTrue(runCatching {
                    guarded.newCall(Request.Builder().url(server.url("/source")).build()).execute().close()
                }.exceptionOrNull() is IOException)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun productionSubtitleEndpointsRejectHttpBeforeRequest() = MockWebServer().use { server ->
        val endpoint = SubtitleEndpoint("https://api.opensubtitles.com/api/v1/")
        val request = Request.Builder().url(server.url("/subtitles")).build()
        assertTrue(runCatching { endpoint.execute(request) }.isFailure)
        assertTrue(runCatching { endpoint.file(request.url.toString()) }.isFailure)
        assertEquals(0, server.requestCount)
    }
}
