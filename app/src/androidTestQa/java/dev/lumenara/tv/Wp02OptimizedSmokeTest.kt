package dev.lumenara.tv

import android.app.Activity
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith

/**
 * QA-only, emulator-only black-box smoke. No app/Room/Hilt/player implementation
 * references are linked from the test APK or added to production keep rules.
 * Accessibility sets text/focus; every activation and player action uses real DPAD keys.
 */
@RunWith(AndroidJUnit4::class)
class Wp02OptimizedSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @get:Rule
    val failureEvidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            // The runner pulls external files even when instrumentation fails.
            runCatching {
                val directory = java.io.File(context.getExternalFilesDir(null), "wp02-failure")
                check(directory.mkdirs() || directory.isDirectory)
                device.dumpWindowHierarchy(java.io.File(directory, "window.xml"))
                freshRoot()
                device.dumpWindowHierarchy(java.io.File(directory, "window-fresh.xml"))
                device.takeScreenshot(java.io.File(directory, "screen.png"))
            }.onFailure { android.util.Log.w("Wp02Smoke", "Failure evidence unavailable", it) }
        }
    }

    @Test
    fun optimizedAppImportsEncryptedCatalogSchedulesWorkerAndSwitchesBothEngines() {
        assertTrue("Use the isolated optimized QA APK", context.packageName.endsWith(".qa"))
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        assertTrue("Run only on an x86 emulator, never on the owner's TV",
            Build.SUPPORTED_ABIS.any { it == "x86" || it == "x86_64" } &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))

        // WorkManager persists this name and reflectively invokes this exact constructor.
        val parameters = context.classLoader.loadClass("androidx.work.WorkerParameters")
        val worker = context.classLoader.loadClass("dev.lumenara.data.RefreshWorker")
        assertNotNull(worker.getConstructor(android.content.Context::class.java, parameters))

        val suffix = UUID.randomUUID().toString()
        val name = "Wp02 $suffix"
        val first = "Wp02 One $suffix"
        val second = "Wp02 Two $suffix"
        val bytes = instrumentation.context.assets.open("lumenara-test.ts").use { it.readBytes() }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath == "/list") return MockResponse().setBody(
                        "#EXTM3U\n#EXTINF:-1 group-title=\"Wp02\",$first\n" +
                            "${server.url("/one.ts?wp02-token=fixture")}\n" +
                            "#EXTINF:-1 group-title=\"Wp02\",$second\n" +
                            "${server.url("/two.ts?wp02-token=fixture")}\n")
                    return MockResponse().setHeader("Content-Type", "video/mp2t")
                        .setBody(Buffer().write(bytes))
                }
            }
            server.start()
            launch()
            await("setup or Hub") { nodeWithTag("setup-screen") != null || nodeWithTag("hub") != null }
            if (nodeWithTag("setup-screen") == null) openSources()
            activate("add M3U") { nodeWithTag("setup-add-m3u") }
            setText("setup-name", name)
            setText("setup-address", server.url("/list?wp02-token=fixture").toString())
            activate("advanced setup") { nodeWithTag("setup-advanced") }
            activate("HTTP compatibility") { nodeWithTag("setup-http-compat") }
            activate("submit source") { nodeWithTag("setup-submit") }
            await("populated Hub") { nodeWithTag("hub") != null }

            // Real Room-generated implementation and Vault write path, through the real UI.
            val sourceId = scalar("SELECT id FROM sources WHERE name = ?", name)!!
            assertEquals("16", scalar("PRAGMA user_version"))
            val endpoint = scalar("SELECT endpoint FROM sources WHERE id = ?", sourceId)!!
            assertFalse(endpoint.contains("wp02-token"))
            assertFalse(endpoint.startsWith("http"))
            val encryptedUrl = scalar("SELECT encryptedUrl FROM items WHERE source = ? LIMIT 1", sourceId)!!
            assertFalse(encryptedUrl.contains("wp02-token"))
            assertFalse(encryptedUrl.startsWith("http"))
            val wrapped = context.getSharedPreferences("vault", 0).getString("data-key", null)
            assertFalse("Vault must retain a wrapped data key", wrapped.isNullOrEmpty())

            // Finish the old Activity before starting a fresh Activity/ViewModel so this
            // launch exercises startup scheduling with the aged fixture.
            finishActivity()
            // Age only our fixture. The real startup path queues a stale-source check.
            // Foreground refresh hands off to one durable deferred-refresh request with
            // wp07Pending=true and zero initial delay. That request runs immediately, then
            // retries with 30-second linear backoff while busy, without expiring the intent.
            // Require both startup success and a persisted retry to prove WorkerFactory + doWork.
            SQLiteDatabase.openDatabase(context.getDatabasePath("lumenara.db").path, null,
                SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.compileStatement("UPDATE sources SET refreshed = 0 WHERE id = ?").use { statement ->
                    statement.bindString(1, sourceId)
                    assertEquals(1, statement.executeUpdateDelete())
                }
            }
            assertEquals("Fixture must be stale by the app's elapsed-time rule", "0",
                scalar("SELECT refreshed FROM sources WHERE id = ?", sourceId))
            // Loopback imports do not prove that Android considers the emulator connected.
            // Keep the real CONNECTED constraint; wait for the boot-time network to validate.
            await("validated network for CONNECTED worker", 90_000,
                onTimeout = { workerDiagnostics(sourceId, "<not scheduled>", null) }) {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            val workDatabase = java.io.File(context.noBackupFilesDir, "androidx.work.workdb")
            val scheduledAfter = System.currentTimeMillis().toString()
            // WorkManager 2.11.1 Data v1: the single Boolean entry {"wp07Pending": true}.
            // Match the value as well as the key, without linking optimized WorkManager APIs.
            val pendingInputHex = "ABEF0001000000010101000B7770303750656E64696E67"
            var lastWorkQueryError: Throwable? = null
            val diagnostics = { workerDiagnostics(sourceId, scheduledAfter, lastWorkQueryError) }
            launch()
            await("recreated Hub", onTimeout = diagnostics) { nodeWithTag("hub") != null }
            await("successful worker and deferred follow-up", 90_000, onTimeout = diagnostics) {
                // WorkManager 2.11.1 opens its database in no_backup, not databases/.
                workDatabase.exists() && runCatching { readScalar(workDatabase.path,
                    """SELECT w.id FROM WorkSpec w JOIN WorkName n ON n.work_spec_id = w.id
                        WHERE n.name = 'startup-refresh' AND w.worker_class_name = ?
                        AND w.state = 2 AND w.last_enqueue_time >= CAST(? AS INTEGER)
                        AND EXISTS (SELECT 1 FROM WorkSpec d JOIN WorkName dn ON dn.work_spec_id = d.id
                            WHERE dn.name = 'deferred-refresh' AND d.worker_class_name = ?
                            AND d.state = 0 AND d.interval_duration = 0 AND d.initial_delay = 0
                            AND hex(d.input) = ? AND d.run_attempt_count > 0
                            AND d.backoff_policy = 1 AND d.backoff_delay_duration = 30000
                            AND d.last_enqueue_time >= CAST(? AS INTEGER))
                        AND (SELECT COUNT(*) FROM WorkSpec d JOIN WorkName dn ON dn.work_spec_id = d.id
                            WHERE dn.name = 'deferred-refresh' AND d.state IN (0, 1, 4)) = 1
                        LIMIT 1""",
                    "dev.lumenara.data.RefreshWorker", scheduledAfter,
                    "dev.lumenara.data.RefreshWorker", pendingInputHex, scheduledAfter) }
                    .onFailure { lastWorkQueryError = it }.getOrNull() != null
            }

            val beforeMedia3 = frameCount("media3")
            // Exported voice-search flow resolves the fixture via Room, then decrypts its URL.
            context.startActivity(Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH")
                .setClassName(context.packageName, "dev.lumenara.tv.MainActivity")
                .putExtra(SearchManager.QUERY, first)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            awaitFrame("media3", beforeMedia3)
            device.pressDPadLeft()
            await("Media3 mini-guide") { nodeWithTag("mini-guide") != null }
            closeGuide("Media3")

            val firstVlc = vlcCheckpoint()
            activatePlayerOption("switch Media3 to VLC", "Motor: Media3/VLC")
            await("VLC surface") { nodeWithTag("vlc-player") != null }
            await("VLC options dismissed") { nodeWithTag("player-options") == null }
            awaitVlcFrame("Media3 -> VLC", firstVlc)
            settleUi()
            val beforeVlc = frameCount("vlc")
            val reusedVlc = vlcCheckpoint()
            // Also require a frame after stop/detach/reattach on the retained native player.
            device.pressDPadDown()
            awaitVlcFrame("VLC channel change", reusedVlc)
            awaitFrame("vlc", beforeVlc)
            device.pressDPadLeft()
            await("VLC mini-guide") { nodeWithTag("mini-guide") != null }
            closeGuide("VLC")

            val beforeMedia3Return = media3FrameCount()
            activatePlayerOption("switch VLC to Media3", "Motor: VLC/Media3")
            await("Media3 surface return") {
                nodeWithTag("vlc-player") == null && nodeWithTag("player-options") == null
            }
            await("Media3 decoded frame after VLC", 60_000) { media3FrameCount() > beforeMedia3Return }
            settleUi()
            val beforeReturn = frameCount("media3")
            device.pressDPadUp()
            awaitFrame("media3", beforeReturn)
            assertNoEglConnectionFailure("VLC -> Media3", reusedVlc)

            val returnedVlc = vlcCheckpoint()
            activatePlayerOption("switch Media3 back to VLC", "Motor: Media3/VLC")
            await("VLC surface after round trip") { nodeWithTag("vlc-player") != null }
            await("VLC round-trip options dismissed") { nodeWithTag("player-options") == null }
            awaitVlcFrame("Media3 -> VLC -> Media3 -> VLC", returnedVlc)
            assertEquals("Vault must reuse the existing wrapped key", wrapped,
                context.getSharedPreferences("vault", 0).getString("data-key", null))
            assertEquals(endpoint, scalar("SELECT endpoint FROM sources WHERE id = ?", sourceId))

            // Best-effort cleanup of this test's source via the UI. The isolated .qa package
            // runs on a disposable CI emulator, so cleanup is not part of the acceptance.
            runCatching {
                openSources()
                activate("delete fixture") { sourceButton(sourceId, "Sil") }
                activate("confirm fixture deletion") { sourceButton(sourceId, "Silmeyi onayla") }
                await("fixture removal") { scalar("SELECT id FROM sources WHERE id = ?", sourceId) == null }
            }.onFailure { android.util.Log.w("Wp02Smoke", "Fixture cleanup skipped", it) }
        }
    }

    private fun finishActivity() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        lateinit var previous: Activity
        instrumentation.runOnMainSync {
            previous = monitor.getActivitiesInStage(Stage.RESUMED).single {
                it.componentName.className == "dev.lumenara.tv.MainActivity"
            }
            previous.finish()
        }
        await("old Activity destruction") {
            var destroyed = false
            instrumentation.runOnMainSync {
                destroyed = monitor.getLifecycleStageOf(previous) == Stage.DESTROYED
            }
            destroyed
        }
    }

    private fun launch() {
        context.startActivity(Intent(Intent.ACTION_MAIN)
            .setClassName(context.packageName, "dev.lumenara.tv.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun openSources() {
        for (attempt in 0 until 4) {
            if (nodeWithTag("hub") != null) break
            device.pressBack()
            device.waitForIdle()
        }
        // The voice-search player has no Hub behind it; Back may leave the app.
        if (nodeWithTag("hub") == null) launch()
        await("Hub return") { nodeWithTag("hub") != null }
        activate("Hub settings") { nodeWithTag("hub-Ayarlar") }
        activate("source settings") { nodeWithTag("settings-group-Kaynaklar") }
        activate("IPTV sources") { nodeWithText("IPTV Kaynakları") }
        await("source setup") { nodeWithTag("setup-screen") != null }
    }

    private fun sourceButton(id: String, text: String): AccessibilityNodeInfo? {
        var ancestor = nodeWithTag("source-edit-$id")?.parent
        while (ancestor != null) {
            find(ancestor) { it.text?.toString() == text }?.let { return it }
            ancestor = ancestor.parent
        }
        return null
    }

    private fun setText(tag: String, value: String) {
        await("field $tag") { nodeWithTag(tag) != null }
        assertTrue(nodeWithTag(tag)!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
    }

    private fun closeGuide(engine: String) {
        device.pressBack()
        await("$engine mini-guide dismissed") { nodeWithTag("mini-guide") == null }
        settleUi() // Let the player's frame-delayed focus restoration finish before MENU.
    }

    private fun activatePlayerOption(label: String, text: String) {
        // A player error may already have opened the sheet; send MENU only if needed.
        if (nodeWithTag("player-options") == null) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MENU)
        }
        await("player options") { nodeWithTag("player-options") != null }
        settleUi() // The panel requests its initial focus after its first frame.
        activate(label, scroll = {
            // Scroll only this sheet, without relying on row numbers or sending DOWN
            // to the playback surface while a LazyColumn is still composing.
            nodeWithTag("player-options")
                ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        }) { optionWithText(text) }
    }

    private fun optionWithText(text: String): AccessibilityNodeInfo? {
        val sheet = nodeWithTag("player-options") ?: return null
        var node = find(sheet) { it.isVisibleToUser && it.text?.toString() == text }
        // The text's immediate parent is decorative. Locate its owning DPAD row,
        // and never escape the options sheet to a focusable player ancestor.
        while (node != null && node != sheet) {
            if (!node.refresh()) return null
            if (node.isFocusable && node.isClickable) return node
            node = node.parent
        }
        return null
    }

    private fun focusable(target: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var node = target() ?: return null
        // Text can be accessibility-focusable without owning the button's DPAD action.
        while (true) {
            // Reacquiring rootInActiveWindow alone still returns cached descendants.
            // In API36 failure evidence the engine row is visibly focused, but every
            // hierarchy node says focused=false. refresh() asks the provider directly
            // and is also available on API28, which lacks UiAutomation.clearCache().
            if (!node.refresh()) return null
            if (node.isFocusable && node.isClickable) {
                return node.takeIf { it.isEnabled && it.isVisibleToUser }
            }
            node = node.parent ?: return null
        }
    }

    private fun activate(
        label: String,
        scroll: () -> Boolean = { device.pressDPadDown() },
        target: () -> AccessibilityNodeInfo?,
    ) {
        settleUi()
        var lastFocusRequest: Boolean? = null
        val diagnostics = {
            "last ACTION_FOCUS=$lastFocusRequest\n" + focusDiagnostics(target)
        }
        // API28's waitForIdle can return immediately with an old accessibility tree.
        // Pace real DPAD scrolling so lazy composition can catch up; never select a
        // prefetched/offscreen row or keep a node from before a recomposition.
        var scrolls = 0
        await("visible control: $label", 45_000, onTimeout = diagnostics) {
            if (focusable(target) != null) true else {
                if (scrolls++ < 50) {
                    scroll()
                    settleUi()
                    SystemClock.sleep(250)
                }
                false
            }
        }
        var focusedPolls = 0
        var previous: AccessibilityNodeInfo? = null
        await("stable DPAD focus: $label", onTimeout = diagnostics) {
            val current = focusable(target)
            if (current?.isFocused == true) {
                focusedPolls = if (current == previous) focusedPolls + 1 else 1
            } else {
                focusedPolls = 0
                // This requests input/DPAD focus, never accessibility focus or CLICK.
                lastFocusRequest = current?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (current != null) settleUi()
            }
            previous = current
            focusedPolls >= 3
        }
        if (focusable(target)?.isFocused != true) {
            fail("DPAD focus changed before OK: $label\n${diagnostics()}")
        }
        android.util.Log.i("Wp02Smoke", "Verified DPAD focus: $label ACTION_FOCUS=$lastFocusRequest")
        device.pressDPadCenter()
        settleUi()
    }

    private fun focusDiagnostics(target: () -> AccessibilityNodeInfo?): String {
        fun describe(node: AccessibilityNodeInfo?): String {
            if (node == null) return "<absent>"
            val refreshed = node.refresh()
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            return "id=${node.viewIdResourceName} text=${node.text} refreshed=$refreshed " +
                "visible=${node.isVisibleToUser} enabled=${node.isEnabled} " +
                "focusable=${node.isFocusable} focused=${node.isFocused} " +
                "clickable=${node.isClickable} bounds=$bounds"
        }
        return "target=${describe(focusable(target))}\n" +
            "inputFocus=${describe(instrumentation.uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))}\n" +
            "sheet=${describe(nodeWithTag("player-options"))}\n" +
            "vlc=${describe(nodeWithTag("vlc-player"))}"
    }

    private fun settleUi() {
        instrumentation.waitForIdleSync()
        val drawn = CountDownLatch(1)
        instrumentation.runOnMainSync {
            android.view.Choreographer.getInstance().postFrameCallback {
                android.view.Choreographer.getInstance().postFrameCallback { drawn.countDown() }
            }
        }
        assertTrue("UI must draw after remote input", drawn.await(10, TimeUnit.SECONDS))
    }

    private fun freshRoot(): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        // Clear before lookup so a cached virtual child cannot win the search.
        // The public UiAutomation cache API was added in API34.
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
        return automation.rootInActiveWindow?.takeIf { it.refresh() }
    }

    private fun nodeWithTag(tag: String) = find(freshRoot()) {
        it.isVisibleToUser && it.viewIdResourceName == tag
    }

    private fun nodeWithText(text: String) = find(freshRoot()) {
        it.isVisibleToUser && it.text?.toString() == text
    }

    private fun find(root: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (predicate(root)) return root
        for (index in 0 until root.childCount) find(root.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun scalar(sql: String, vararg args: String) =
        readScalar(context.getDatabasePath("lumenara.db").path, sql, *args)

    private fun readScalar(path: String, sql: String, vararg args: String): String? =
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery(sql, arrayOf(*args)).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }

    private fun workerDiagnostics(sourceId: String, scheduledAfter: String, queryError: Throwable?): String =
        buildString {
            appendLine("scheduledAfter=$scheduledAfter now=${System.currentTimeMillis()}")
            appendLine("source.refreshed=" + runCatching {
                scalar("SELECT refreshed FROM sources WHERE id = ?", sourceId) ?: "<source missing>"
            }.getOrElse { "<read failed: $it>" })
            appendLine("last WorkSpec polling error=${queryError ?: "<none>"}")
            appendLine("network=" + runCatching {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                "active=${manager.activeNetwork} capabilities=${manager.getNetworkCapabilities(manager.activeNetwork)}"
            }.getOrElse { "<read failed: $it>" })
            val file = java.io.File(context.noBackupFilesDir, "androidx.work.workdb")
            appendLine("WorkManager database=${file.path} exists=${file.exists()}")
            if (file.exists()) append(runCatching {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
                    // Dump every persisted column, including all embedded Constraints fields
                    // and network/content-trigger blobs. Read the live database with its WAL.
                    database.rawQuery("""SELECT w.*,
                        (SELECT GROUP_CONCAT(n.name, ',') FROM WorkName n WHERE n.work_spec_id = w.id) AS unique_names
                        FROM WorkSpec w WHERE w.worker_class_name = ? OR w.id IN
                        (SELECT work_spec_id FROM WorkName WHERE name IN ('iptv', 'startup-refresh', 'deferred-refresh'))
                        ORDER BY w.last_enqueue_time, w.id""", arrayOf("dev.lumenara.data.RefreshWorker")).use { cursor ->
                        buildString {
                            appendLine("Relevant WorkSpec rows=${cursor.count} (state: 0=ENQUEUED, 1=RUNNING, 2=SUCCEEDED, 3=FAILED, 4=BLOCKED, 5=CANCELLED)")
                            while (cursor.moveToNext()) {
                                appendLine((0 until cursor.columnCount).joinToString(prefix = "{", postfix = "}") { column ->
                                    val value = when (cursor.getType(column)) {
                                        android.database.Cursor.FIELD_TYPE_NULL -> "NULL"
                                        android.database.Cursor.FIELD_TYPE_BLOB -> "0x" + cursor.getBlob(column)
                                            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                                        else -> cursor.getString(column)
                                    }
                                    "${cursor.getColumnName(column)}=$value"
                                })
                            }
                        }
                    }
                }
            }.getOrElse { "<WorkSpec dump failed: $it>" })
        }

    private fun media3FrameCount() = device.executeShellCommand(
        "logcat -d --pid=${Process.myPid()} -s LumenaraPlayback:I '*:S'"
    ).lineSequence().count { it.contains("playback first-frame ") }

    private fun frameCount(engine: String) = device.executeShellCommand(
        "logcat -d --pid=${Process.myPid()} -s LumenaraPerf:I '*:S'"
    ).lineSequence().count { it.contains("zap_first_frame ") && it.contains("engine=$engine") }

    private fun awaitFrame(engine: String, before: Int) =
        await("$engine decoded frame", 60_000) { frameCount(engine) > before }

    private data class VlcCheckpoint(val frames: Int, val lines: Int)

    private fun vlcLog() = device.executeShellCommand(
        "logcat -d --pid=${Process.myPid()} -s LumenaraVlc:D VLC:E libEGL:E '*:S'"
    ).lineSequence().filter { it.isNotBlank() }.toList()

    private fun vlcCheckpoint(): VlcCheckpoint {
        val log = vlcLog()
        return VlcCheckpoint(log.count { it.contains("playback first-frame ") }, log.size)
    }

    private fun awaitVlcFrame(journey: String, before: VlcCheckpoint) {
        val began = SystemClock.uptimeMillis()
        var recent = emptyList<String>()
        val diagnostics = { recent.takeLast(50).joinToString("\n") }
        // A successful x86 device trace took 14.5s from play() to its first frame.
        // Allow 30s for output creation and retain the original 60s displayed-frame budget.
        // Stop may emit vout errors while it drains an old decoder. Attribute
        // those to cleanup, while checking every new play and every EGL connection failure.
        await("VLC decoded frame: $journey", 60_000, onTimeout = diagnostics) {
            val log = vlcLog()
            recent = log.drop(before.lines)
            assertNoEglConnectionFailure(journey, recent)
            var checkingInput = false
            var inputLog = emptyList<String>()
            recent.forEachIndexed { index, line ->
                if (line.contains("play begin tid=")) {
                    checkingInput = true
                    inputLog = recent.drop(index)
                }
                if (line.contains("playback cleanup ") || line.contains("native-stop begin")) checkingInput = false
                if (checkingInput && (line.contains("failed to create video output") ||
                        line.contains("video output creation failed") || line.contains("buffer deadlock prevented"))) {
                    fail("VLC video output failed before a decoded frame: $journey\n${diagnostics()}")
                }
            }
            // This per-input signal comes from displayedPictures > 0, independently of zap tokens.
            if (log.count { it.contains("playback first-frame ") } > before.frames) true else {
                if (SystemClock.uptimeMillis() - began >= 30_000 &&
                    inputLog.none { it.contains("playback vout count=") && !it.contains("vout count=0 ") }) {
                    fail("VLC video output missing after 30s: $journey; no Vout>0 or decoded frame\n${diagnostics()}")
                }
                false
            }
        }
    }

    private fun assertNoEglConnectionFailure(journey: String, before: VlcCheckpoint) =
        assertNoEglConnectionFailure(journey, vlcLog().drop(before.lines))

    private fun assertNoEglConnectionFailure(journey: String, log: List<String>) {
        val collision = log.firstOrNull {
            it.contains("already connected to another API") || it.contains("cannot create EGL window surface") ||
                it.contains("native_window_api_connect") && it.contains("failed")
        }
        assertNull("EGL output connection failed: $journey\n${log.takeLast(50).joinToString("\n")}", collision)
    }

    private fun await(label: String, timeout: Long = 30_000, onTimeout: () -> String = { "" }, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(100)
        }
        fail("Timed out waiting for $label (active package=${device.currentPackageName})\n${onTimeout()}")
    }
}
