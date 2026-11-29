package dev.lumenara.tv

import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Real repository/Android transport checks; no provider streams or account values in logs. */
class SourceAccountSetupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun forbiddenAccountsExplainFullExpiredAndBannedWithoutPublishingSources() = runBlocking(Dispatchers.IO) {
        val repo = Repository.awaitReady(context)
        val before = repo.sourceSnapshot().map { it.id }.toSet()
        for ((info, category, message) in listOf(
            Triple("""{"auth":0,"status":"Active","active_cons":"1","max_connections":1}""", SourceError.CONNECTION_LIMIT,
                "Hesabınız başka bir cihazda açık (1/1 bağlantı). O cihazdaki oynatmayı kapatıp tekrar deneyin."),
            Triple("""{"auth":0,"status":"Expired","exp_date":1700000000}""", SourceError.EXPIRED,
                "Hesabın süresi dolmuş (${XtreamAccount.parse(org.json.JSONObject("""{"user_info":{"exp_date":1700000000}}"""))!!.expiryDate()})."),
            Triple("""{"auth":0,"status":"Banned"}""", SourceError.DISABLED,
                "Sağlayıcı hesabı devre dışı bırakmış."))) MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"user_info":$info}"""))
            val progress = ImportProgress()
            val failure = runCatching {
                repo.add("Account error fixture", SourceSpec(server.url("/get.php?username=u&password=p").toString(), true), progress)
            }.exceptionOrNull() as SourceFailure
            assertEquals(category, failure.category)
            assertEquals(message, failure.message)
            assertEquals(403, failure.httpStatus)
            assertNotNull(progress.account.value)
            assertEquals(before, repo.sourceSnapshot().map { it.id }.toSet())
            assertEquals(1, server.requestCount)
            val request = server.takeRequest()
            assertEquals("/player_api.php", request.requestUrl!!.encodedPath)
            assertNull(request.requestUrl!!.queryParameter("action"))
            assertEquals("close", request.getHeader("Connection"))
            assertFalse(failure.diagnosticCode.contains("1/1"))
            assertFalse(failure.diagnosticCode.contains("2023"))
        }
    }

    @Test fun successfulConfirmationAndSavedSourceDetailsShareNormalizedAccount() = runBlocking(Dispatchers.IO) {
        val repo = Repository.awaitReady(context)
        val prefs = Preferences(context)
        val name = "Account fixture ${java.util.UUID.randomUUID()}"
        MockWebServer().use { server ->
            val account = """{"user_info":{"auth":1,"status":"Active","exp_date":"4102444800","is_trial":"0","active_cons":"1","max_connections":"1","created_at":1700000000}}"""
            val spec = SourceSpec(server.url("/get.php?username=u&password=p").toString(), true)
            server.enqueue(MockResponse().setBody(account))
            val checked = repo.probeSourceAccount(spec)!!
            assertEquals("Hesap: Aktif · Bitiş: ${checked.expiryDate()} · Bağlantı: 1/1", checked.summary())
            assertEquals(1, server.requestCount)
            assertNull(server.takeRequest().requestUrl!!.queryParameter("action"))
            // Save rechecks the account; it never assumes confirmation evidence is still current.
            server.enqueue(MockResponse().setBody(account))
            repeat(6) { index -> server.enqueue(MockResponse().setBody(
                if (index == 1) """[{"stream_id":1,"name":"Bir"}]""" else "[]")) }
            try {
                repo.add(name, spec)
                val source = repo.sourceSnapshot().single { it.name == name }
                val stored = XtreamAccount.decode(prefs.text("account_${source.id}").first())!!
                assertEquals(checked.summary(), stored.summary())
                assertEquals(false, stored.isTrial)
                assertEquals(1700000000L, stored.createdAt)
                repeat(7) {
                    val request = server.takeRequest()
                    assertEquals("/player_api.php", request.requestUrl!!.encodedPath)
                    assertEquals("close", request.getHeader("Connection"))
                    assertEquals(0, request.sequenceNumber)
                }
                server.enqueue(MockResponse().setResponseCode(403).setBody(
                    """{"user_info":{"auth":0,"status":"Banned","active_cons":1,"max_connections":1}}"""))
                val rejected = runCatching { repo.refresh(source.id) }.exceptionOrNull() as SourceFailure
                assertEquals(SourceError.DISABLED, rejected.category)
                assertEquals(XtreamAccount.Status.BANNED,
                    XtreamAccount.decode(prefs.text("account_${source.id}").first())!!.status)
                assertTrue(repo.sourceSnapshot().any { it.id == source.id })
                repo.remove(source.id)
                assertEquals("", prefs.text("account_${source.id}").first())
            } finally { repo.sourceSnapshot().filter { it.name == name }.forEach { repo.remove(it.id) } }
        }
    }
}
