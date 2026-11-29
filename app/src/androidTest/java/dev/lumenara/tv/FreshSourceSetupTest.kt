package dev.lumenara.tv

import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import dev.lumenara.player.api.ProviderHttp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

/** Owns fresh storage and a test-only Vault alias even when the suite shares an install. */
class FreshSourceSetupTest {
    @Test fun freshVaultSchema17AndSourceSetupMatrix(): Unit = runBlocking(Dispatchers.IO) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        RepositoryTestIsolation.run(base, "fresh-source") { context, repo, schemaVersion ->
            assertEquals(17, schemaVersion)
            assertTrue(repo.sourceSnapshot().isEmpty())
            assertNull(context.getSharedPreferences("vault", 0).getString("data-key", null))
            val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()
            MockWebServer().use { http ->
                MockWebServer().use { https ->
                    val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
                    val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
                    val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
                    https.useHttps(serverTls.sslSocketFactory(), false)
                    val fixture = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            requests += request
                            if (request.requestUrl!!.encodedPath.endsWith("player_api.php")) {
                                if (request.requestUrl!!.queryParameter("password") == "wrong")
                                    return MockResponse().setBody("""{"user_info":{"auth":0}}""")
                                val body = when (request.requestUrl!!.queryParameter("action")) {
                                    null -> """{"user_info":{"auth":1,"status":"Active","max_connections":1}}"""
                                    "get_live_streams" -> """[{"stream_id":1,"name":"Bir"}]"""
                                    else -> "[]"
                                }
                                return MockResponse().setBody(body)
                            }
                            return MockResponse().setBody("#EXTM3U\n#EXTINF:-1,Bir\nhttp://streams.example/live.ts\n")
                        }
                    }
                    http.dispatcher = fixture
                    https.dispatcher = fixture
                    http.start(); https.start()
                    val trusted = Transport.providerClient().newBuilder()
                        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
                    val replace = Transport::class.java.getDeclaredMethod("replaceClientForTesting", OkHttpClient::class.java)
                    val previous = replace.invoke(Transport, trusted)
                    try {
                        // Actual repository imports: automatic type/name, legacy false flag, real Vault and Room.
                        for (spec in listOf(
                            SourceSpec(http.url("/").toString(), false, "u", "p"),
                            SourceSpec(http.url("/get.php?username=u&password=p&type=m3u_plus").toString(), false),
                            SourceSpec(http.url("/list.m3u").toString(), false),
                            SourceSpec(https.url("/list.m3u").toString(), false),
                            SourceSpec(https.url("/player_api.php?username=u&password=p").toString(), false),
                        )) {
                            repo.add("", spec)
                            val source = repo.sourceSnapshot().single()
                            assertEquals(1, source.count)
                            assertTrue(source.name in listOf("localhost", "127.0.0.1"))
                            assertNotNull(context.getSharedPreferences("vault", 0).getString("data-key", null))
                            val item = repo.browse(source.id, "LIVE", "", "", "", 10).first().single()
                            // The first schema-17 identity must own marks; this caught the historical FK failure.
                            repo.updateMark(item.id) { it.copy(favorite = true) }
                            assertTrue(repo.library.mark(item.id)!!.favorite)
                            assertEquals(spec.address.startsWith("https://"), repo.sourceSpec(source.id).address.startsWith("https://"))
                            repo.remove(source.id)
                            assertTrue(repo.sourceSnapshot().isEmpty())
                        }
                        val wrong = runCatching { repo.add("", SourceSpec(http.url("/").toString(), false, "u", "wrong")) }.exceptionOrNull() as SourceFailure
                        assertEquals(SourceError.CREDENTIALS, wrong.category)
                        val missing = runCatching { repo.add("", SourceSpec("http://unreachable.invalid/list.m3u", false)) }.exceptionOrNull() as SourceFailure
                        assertEquals(SourceError.ADDRESS, missing.category)
                        assertTrue(repo.sourceSnapshot().isEmpty())
                        assertTrue(requests.all { it.getHeader("User-Agent") == ProviderHttp.USER_AGENT })
                    } finally {
                        replace.invoke(Transport, previous)
                        repo.sourceSnapshot().forEach { repo.remove(it.id) }
                    }
                }
            }
            // Cancel while a real socket is blocked. No source, encrypted spool or private stage survives.
            MockWebServer().use { slow ->
                slow.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val importing = async(Dispatchers.IO) { repo.add("Cancelled", SourceSpec(slow.url("/list.m3u").toString(), false)) }
                try {
                    assertNotNull(slow.takeRequest(5, TimeUnit.SECONDS))
                } finally {
                    importing.cancelAndJoin()
                }
                assertTrue(repo.sourceSnapshot().isEmpty())
                assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("wp16-spool-") })
                assertTrue(java.io.File(context.cacheDir, "wp23-catalog-stages").listFiles().orEmpty().isEmpty())
            }
        }
    }
}
