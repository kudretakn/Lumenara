package dev.lumenara.data

import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class XtreamAccountTest {
    @get:Rule val cache = TemporaryFolder()
    private fun account(info: String) = XtreamAccount.parse(JSONObject("""{"user_info":$info}"""))!!

    @Test fun parsesStringsAndNumbersAndRoundTripsOnlyNormalizedFields() {
        for (quoted in listOf(true, false)) {
            fun number(value: Long) = if (quoted) "\"$value\"" else "$value"
            val value = account("""{"status":" Active ","exp_date":${number(1804809600)},"is_trial":${number(1)},"active_cons":${number(1)},"max_connections":${number(2)},"created_at":${number(1700000000)},"username":"private-user","password":"private-password"}""")
            assertEquals(XtreamAccount.Status.ACTIVE, value.status)
            assertEquals(1804809600L, value.expiresAt)
            assertEquals(true, value.isTrial)
            assertEquals(1, value.activeConnections)
            assertEquals(2, value.maxConnections)
            assertEquals(1700000000L, value.createdAt)
            assertEquals("Deneme: Evet · Oluşturulma: 14.11.2023", value.details(ZoneId.of("UTC")))
            assertFalse(value.encode().contains("private"))
            val restored = XtreamAccount.decode(value.encode())!!
            assertEquals(value.summary(), restored.summary())
            assertEquals(value.isTrial, restored.isTrial)
            assertEquals(value.createdAt, restored.createdAt)
        }
    }

    @Test fun missingMalformedNullAndUnlimitedValuesRemainUnknown() {
        assertNull(XtreamAccount.parse(JSONObject("{}")))
        for (json in listOf("{}", """{"status":null,"exp_date":null,"is_trial":null,"active_cons":null,"max_connections":null,"created_at":null}""",
            """{"status":"secret-status","exp_date":"bad","is_trial":"maybe","active_cons":-1,"max_connections":9999999999,"created_at":0}""")) {
            val value = account(json)
            assertEquals(XtreamAccount.Status.UNKNOWN, value.status)
            assertNull(value.expiresAt); assertNull(value.createdAt); assertNull(value.isTrial)
            assertNull(value.activeConnections); assertNull(value.maxConnections)
            assertEquals("Hesap: Bilinmiyor", value.summary())
            assertNull(value.failure(403))
        }
        assertNull(account("""{"exp_date":0,"active_cons":1,"max_connections":0}""").failure(403))
        assertNull(account("""{"exp_date":1804809600000,"created_at":-2}""").expiresAt)
        assertEquals(false, account("""{"is_trial":false}""").isTrial)
        assertEquals(true, account("""{"is_trial":"true"}""").isTrial)
        assertNull(XtreamAccount.decode("garbage"))
        val decimals = account("""{"exp_date":1804809600.0,"active_cons":1.0,"max_connections":"2.0"}""")
        assertEquals(1804809600L, decimals.expiresAt)
        assertEquals(1, decimals.activeConnections)
        assertEquals(2, decimals.maxConnections)
    }

    @Test fun formatsUnixSecondsWithTurkishDateInLocalTime() {
        val epoch = Instant.parse("2027-03-11T22:30:00Z").epochSecond
        val value = account("""{"status":"Active","exp_date":$epoch,"active_cons":1,"max_connections":1}""")
        assertEquals("Hesap: Aktif · Bitiş: 12.03.2027 · Bağlantı: 1/1", value.summary(ZoneId.of("Europe/Istanbul")))
        assertEquals("11.03.2027", value.expiryDate(ZoneId.of("UTC")))
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Istanbul"))
            assertEquals("12.03.2027", value.expiryDate())
            assertEquals("Hesabın süresi dolmuş (12.03.2027).", value.failure(nowSeconds = epoch + 1)!!.message)
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun mapsAuthenticationAndHttpFailuresWithAccountEvidenceAndFixedDiagnostics() {
        val full = account("""{"status":"Active","active_cons":"1","max_connections":"1"}""")
        assertNull(full.failure(nowSeconds = 0))
        for (failure in listOf(full.failure(403), full.failure(401), full.failure(authFailed = true))) {
            assertEquals(SourceError.CONNECTION_LIMIT, failure!!.category)
            assertEquals("Hesabınız başka bir cihazda açık (1/1 bağlantı). O cihazdaki oynatmayı kapatıp tekrar deneyin.", failure.message)
            assertTrue(failure.diagnosticCode.matches(Regex("SOURCE_CONNECTION_LIMIT(\\|HTTP_(401|403))?")))
            assertNull(failure.cause)
        }
        assertNull(account("""{"active_cons":0,"max_connections":1}""").failure(403))
        for (status in listOf("Banned", "Disabled", "bAnNeD")) {
            val failure = account("""{"status":"$status","exp_date":1,"active_cons":1,"max_connections":1}""").failure(403)!!
            assertEquals("Sağlayıcı hesabı devre dışı bırakmış.", failure.message)
            assertEquals(SourceError.DISABLED, failure.category)
        }
        assertEquals("Hesabın süresi dolmuş.", account("""{"status":"Expired"}""").failure()!!.message)
        assertEquals(SourceError.EXPIRED, account("""{"status":"Active","exp_date":1}""").failure(nowSeconds = 2)!!.category)
    }

    @Test fun accountApi403AndAuthFailuresUseBodyBeforeAnyIdentityRetry() {
        for (status in listOf(200, 401, 403)) {
            for ((info, expected) in listOf(
                """{"auth":0,"status":"Active","active_cons":"1","max_connections":1}""" to SourceError.CONNECTION_LIMIT,
                """{"auth":0,"status":"Expired","exp_date":"1"}""" to SourceError.EXPIRED,
                """{"auth":0,"status":"Banned"}""" to SourceError.DISABLED,
                """{"auth":0,"status":"Disabled"}""" to SourceError.DISABLED)) MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status).setBody("""{"user_info":$info}"""))
                val progress = ImportProgress()
                val failure = runCatching {
                    probeSourceAccount(SourceSpec(server.url("/get.php?username=private-user&password=private-password").toString(), true), ImportCalls(progress))
                }.exceptionOrNull() as SourceFailure
                assertEquals(expected, failure.category)
                assertNotNull(progress.account.value)
                assertEquals(1, server.requestCount)
                val request = server.takeRequest()
                assertEquals("/player_api.php", request.requestUrl!!.encodedPath)
                assertNull(request.requestUrl!!.queryParameter("action"))
                assertEquals("close", request.getHeader("Connection"))
                assertFalse(failure.diagnosticCode.contains("private"))
                assertFalse(failure.diagnosticCode.contains("1970"))
                assertFalse(failure.diagnosticCode.contains("1/1"))
            }
        }
    }

    @Test fun catalog403UsesCachedAccountWithoutOpeningStreamsOrProbingTwice() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active","active_cons":1,"max_connections":1}}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        val calls = ImportCalls()
        val spec = detectSource(SourceSpec(server.url("/get.php?username=u&password=p").toString(), true), calls, null)
        val failure = runCatching { Xtream(spec, calls).prepare(cache.root, FetchState()) }.exceptionOrNull() as SourceFailure
        assertEquals(SourceError.CONNECTION_LIMIT, failure.category)
        assertEquals(403, failure.httpStatus)
        assertEquals(2, server.requestCount)
        repeat(2) {
            val request = server.takeRequest()
            assertEquals("/player_api.php", request.requestUrl!!.encodedPath)
            assertEquals("close", request.getHeader("Connection"))
            assertEquals(0, request.sequenceNumber)
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun confirmationOnlyCallsAccountApiAndReusesItsResultWithinAnImport() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active","active_cons":1,"max_connections":1}}"""))
        val spec = SourceSpec(server.url("/get.php?username=u&password=p").toString(), true)
        val calls = ImportCalls()
        repeat(2) { assertEquals(1, probeSourceAccount(spec, calls)!!.activeConnections) }
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("/player_api.php", request.requestUrl!!.encodedPath)
        assertNull(request.requestUrl!!.queryParameter("action"))
        assertEquals("close", request.getHeader("Connection"))
        assertNull(probeSourceAccount(SourceSpec(server.url("/list.m3u").toString(), true), calls))
        assertEquals(1, server.requestCount)
    }
    @Test fun cachedEvidenceNeverLeaksAcrossCredentialsOrProviderPaths() = MockWebServer().use { server ->
        val calls = ImportCalls()
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"active_cons":1,"max_connections":1}}"""))
        probeSourceAccount(SourceSpec(server.url("/player_api.php?username=first&password=p").toString(), true), calls)
        for (path in listOf("/player_api.php?username=second&password=p&action=get_live_streams",
            "/other/player_api.php?username=first&password=p&action=get_live_streams")) {
            repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
            calls.userAgent = dev.lumenara.player.api.ProviderHttp.USER_AGENT
            val failure = runCatching { Transport.read(server.url(path).toString(), true, calls) { _, _ -> } }
                .exceptionOrNull() as SourceFailure
            assertEquals(SourceError.UNAVAILABLE, failure.category)
            assertTrue(failure.message!!.contains("başka bir cihazda açık olabilir"))
        }
        assertEquals(5, server.requestCount)
    }

    @Test fun accountProbeRetainsNoIdleSocketsEvenOverHttp2() = MockWebServer().use { server ->
        val tls = Wp21TlsFixture()
        server.useHttps(tls.serverSocketFactory, false)
        val protocols = mutableListOf<okhttp3.Protocol>()
        val trusted = tls.client(true).newBuilder().addNetworkInterceptor { chain ->
            protocols += chain.connection()!!.protocol()
            chain.proceed(chain.request())
        }.build()
        val previous = Transport.replaceClientForTesting(trusted)
        try {
            repeat(2) {
                server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}"""))
                val calls = ImportCalls()
                assertNotNull(probeSourceAccount(SourceSpec(server.url("/player_api.php?username=u&password=p").toString(), true), calls))
                assertEquals(0, calls.connectionPool.connectionCount())
                assertEquals(0, server.takeRequest().sequenceNumber)
            }
            assertEquals(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_2), protocols)
        } finally { Transport.replaceClientForTesting(previous) }
    }

}
