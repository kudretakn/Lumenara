package dev.lumenara.tv

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.lumenara.data.Repository
import dev.lumenara.data.SourceSpec
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/** Device captures use the same external-files and Download locations as CinemaJourneyTest. */
class SettingsSetupJourneyTest {
    val screen = createAndroidComposeRule<MainActivity>()
    private val sourceName = "Test · Ayarlar · ${java.util.UUID.randomUUID()}"
    private val fixture = TestRule { test, _ ->
        object : Statement() {
            override fun evaluate() {
                val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
                MockWebServer().use { server ->
                    server.start()
                    try {
                        runBlocking {
                            server.enqueue(MockResponse().setBody(
                                "#EXTM3U\n#EXTINF:-1,Örnek Kanal\n${server.url("/live.ts")}\n"
                            ))
                            repo.add(sourceName, SourceSpec(server.url("/list").toString(), true))
                        }
                        test.evaluate()
                    } finally {
                        runBlocking {
                            repo.library.snapshot().filter { it.name == sourceName }.forEach { repo.remove(it.id) }
                        }
                    }
                }
            }
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fixture).around(screen)

    private fun awaitTag(tag: String) {
        screen.waitUntil(30_000) { screen.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun select(matcher: SemanticsMatcher) {
        screen.onNode(matcher).assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        screen.waitUntil(30_000) {
            screen.onAllNodes(matcher and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        screen.ok()
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val readyAt = android.os.SystemClock.uptimeMillis() + 1300
        screen.waitUntil(30_000) { android.os.SystemClock.uptimeMillis() >= readyAt }
        val file = File(context.getExternalFilesDir(null), "screens/$name.png")
        checkNotNull(file.parentFile).mkdirs()
        assertTrue(device.takeScreenshot(file))
        device.executeShellCommand("mkdir -p /sdcard/Download/lumenara-ui")
        device.executeShellCommand("cp ${file.absolutePath} /sdcard/Download/lumenara-ui/${file.name}")
    }

    @Test fun settingsGroupsVersionAndFocusRestore() {
        awaitTag("hub")
        screen.openHubCard("Ayarlar")
        screen.openSettingsGroup("Oynatıcı")
        val choice = hasText("Kare hızını eşle", substring = true)
        screen.onNodeWithTag("settings-list").performScrollToNode(choice)
        screen.onNode(choice).performSemanticsAction(SemanticsActions.RequestFocus)
        capture("settings")
        screen.openSettingsGroup("Hakkında")
        screen.onNodeWithTag("settings-list").performScrollToNode(hasText("Lumenara ${BuildConfig.VERSION_NAME}"))
        screen.onNodeWithText("Lumenara ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
        screen.onNodeWithText("Türkçe   ·   Antrasit tema   ·   Lumenara 0.1").assertDoesNotExist()
        screen.openSettingsGroup("Kaynaklar")
        select(hasText("IPTV Kaynakları"))
        awaitTag("setup-screen")
        screen.back()
        screen.waitUntil(5_000) {
            screen.onAllNodes(hasText("IPTV Kaynakları") and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun welcomeUnifiedFormAndBack() {
        awaitTag("hub")
        screen.openHubCard("Ayarlar")
        screen.openSettingsGroup("Kaynaklar")
        select(hasText("IPTV Kaynakları"))
        awaitTag("setup-screen")
        screen.onNodeWithText("Hoş geldiniz").assertIsDisplayed()
        screen.onNodeWithText("Kaynak ekle").performSemanticsAction(SemanticsActions.RequestFocus)
        capture("setup")
        select(hasText("Kaynak ekle"))
        screen.onNodeWithTag("setup-address").assertIsFocused()
        screen.onNodeWithTag("setup-http-compat").assertDoesNotExist()
        screen.onNodeWithTag("setup-advanced").assertDoesNotExist()
        screen.onNodeWithTag("setup-name").assertExists()
        screen.onNodeWithText("Yöntemi değiştir").assertDoesNotExist()
        screen.back()
        screen.onNodeWithText("Hoş geldiniz").assertIsDisplayed()
        screen.back()
        awaitTag("settings-list")
    }
    @Test fun addressKeyboardCompletionFocusesValidPrimaryActionWithoutAName() {
        awaitTag("hub")
        screen.openHubCard("Ayarlar")
        screen.openSettingsGroup("Kaynaklar")
        select(hasText("IPTV Kaynakları"))
        select(hasTestTag("setup-add-m3u"))
        screen.onNodeWithTag("setup-address").performTextInput("http://provider.example/list.m3u")
        screen.onNodeWithTag("setup-address").performImeAction()
        screen.waitUntil(5_000) {
            screen.onAllNodes(hasTestTag("setup-submit") and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithTag("setup-submit").assertIsEnabled().assertIsFocused()
        screen.onNodeWithTag("setup-http-compat").assertDoesNotExist()
    }

    @Test fun providerRejectionOffersRetryEditAndCancellationWithoutAddingASource() {
        awaitTag("hub")
        val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val before = runBlocking { repo.sourceSnapshot().map { it.id }.toSet() }
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
            screen.openHubCard("Ayarlar")
            screen.openSettingsGroup("Kaynaklar")
            select(hasText("IPTV Kaynakları"))
            select(hasTestTag("setup-add-m3u"))
            val address = server.url("/list.m3u").toString()
            screen.onNodeWithTag("setup-address").performTextInput(address)
            screen.onNodeWithTag("setup-address").performImeAction()
            select(hasTestTag("setup-submit"))
            awaitTag("setup-retry")
            screen.onNodeWithTag("setup-notice").assertTextContains("(403)", substring = true)
            screen.onNodeWithTag("setup-edit").assertIsDisplayed()
            select(hasTestTag("setup-retry"))
            awaitTag("setup-cancel")
            screen.waitUntil(5_000) { server.requestCount >= 3 }
            select(hasTestTag("setup-cancel"))
            screen.waitUntil(5_000) {
                screen.onAllNodesWithText("İşlem iptal edildi.").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(runBlocking { repo.sourceSnapshot().map { it.id }.toSet() } == before)
            screen.onNodeWithTag("source-setup").performScrollToNode(hasTestTag("setup-submit"))
            select(hasTestTag("setup-submit"))
            awaitTag("setup-edit")
            select(hasTestTag("setup-edit"))
            screen.onNodeWithTag("setup-address").assertIsFocused().assertTextEquals(address)
        }
    }

    @Test fun xtreamAccountRequiresConfirmationAndAppearsInSourceDetails() {
        awaitTag("hub")
        val repo = Repository.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val name = "Account confirmation ${java.util.UUID.randomUUID()}"
        val before = runBlocking { repo.sourceSnapshot().map { it.id }.toSet() }
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    check(request.requestUrl!!.encodedPath == "/player_api.php")
                    val body = when (request.requestUrl!!.queryParameter("action")) {
                        null -> """{"user_info":{"auth":1,"status":"Active","exp_date":4102444800,"active_cons":"1","max_connections":"1"}}"""
                        "get_live_streams" -> """[{"stream_id":1,"name":"Bir"}]"""
                        else -> "[]"
                    }
                    return MockResponse().setBody(body)
                }
            }
            try {
                screen.openHubCard("Ayarlar")
                screen.openSettingsGroup("Kaynaklar")
                select(hasText("IPTV Kaynakları"))
                select(hasTestTag("setup-add-m3u"))
                screen.onNodeWithTag("setup-address").performTextInput(server.url("/get.php?username=u&password=p").toString())
                screen.onNodeWithTag("setup-name").performTextInput(name)
                screen.onNodeWithTag("setup-address").performImeAction()
                select(hasTestTag("setup-submit"))
                screen.waitUntil(10_000) {
                    screen.onAllNodesWithText("Onayla ve kaydet").fetchSemanticsNodes().isNotEmpty()
                }
                screen.onNodeWithTag("setup-account").assertTextContains("Hesap: Aktif", substring = true)
                    .assertTextContains("Bağlantı: 1/1", substring = true)
                assertTrue(server.requestCount == 1)
                assertTrue(runBlocking { repo.sourceSnapshot().map { it.id }.toSet() } == before)
                select(hasTestTag("setup-submit"))
                awaitTag("hub")
                val added = runBlocking { repo.sourceSnapshot().single { it.name == name } }
                screen.openHubCard("Ayarlar")
                screen.openSettingsGroup("Kaynaklar")
                select(hasText("IPTV Kaynakları"))
                screen.onNodeWithTag("source-setup").performScrollToNode(hasTestTag("source-account-${added.id}"))
                screen.onNodeWithTag("source-account-${added.id}").assertTextContains("Hesap: Aktif", substring = true)
                    .assertTextContains("Bağlantı: 1/1", substring = true)
            } finally { runBlocking { repo.sourceSnapshot().filter { it.name == name }.forEach { repo.remove(it.id) } } }
        }
    }

}
