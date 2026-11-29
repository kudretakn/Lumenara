package dev.lumenara.tv

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.input.key.Key
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import dev.lumenara.data.*
import dev.lumenara.design.LumenaraTheme
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.videolan.libvlc.util.VLCVideoLayout

class Wp04PlaybackDeviceTest {
    private val phase = AtomicReference("setup")
    private val lastPlaybackState = AtomicReference("not sampled")
    // Outside the Compose/activity rule: also bounds a stuck clock, key injection or teardown.
    @get:Rule(order = 0) val deadline = DeviceTestTimeout(120_000) {
        "WP04 phase=${phase.get()}; ${lastPlaybackState.get()}"
    }
    @get:Rule(order = 1) val screen = createAndroidComposeRule<MainActivity>()

    /** Real route + adapters. Playing/Vout/UI presence alone never satisfy this test. */
    @Test fun media3VlcMedia3VlcHandoffRendersWithoutNativeWindowConflict() = fixture { _, model, rows ->
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = Preferences(instrumentation.targetContext)
        val saved = runBlocking { listOf("engine", "fallback").associateWith { prefs.text(it).first() } }
        val marker = "handoff-test-${System.nanoTime()}"
        onMain { android.util.Log.i("LumenaraOutput", marker) }
        fun diagnostics(): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("logcat -d --pid=${android.os.Process.myPid()}"))
            .bufferedReader().use { it.readText() }.substringAfter(marker, "")
        fun frames(engine: String) = diagnostics().lineSequence().count {
            it.contains("LumenaraOutput") && it.contains("rendered_frame engine=$engine")
        }
        fun awaitFrame(engine: String, before: Int) {
            phase.set("handoff: await $engine rendered frame")
            screen.wp21Await("$engine rendered frame; phase=${phase.get()}") { frames(engine) > before }
        }
        try {
            runBlocking { prefs.set("engine", "Media3"); prefs.set("fallback", "Kapalı") }
            val first = frames("media3")
            screen.runOnUiThread {
                screen.activity.setContent {
                    LumenaraTheme { Playback(model, rows[0], rows, {}, {}, {}, initial = 0) }
                }
            }
            awaitFrame("media3", first)
            for ((label, engine) in listOf("Media3/VLC" to "vlc", "VLC/Media3" to "media3", "Media3/VLC" to "vlc")) {
                val before = frames(engine)
                phase.set("handoff: $label")
                screen.wp21AwaitNode(hasContentDescription("Tam ekran oynatıcı") and isFocused())
                screen.wp21AwaitWindowFrames()
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MENU)
                screen.onNodeWithTag("player-options").performScrollToNode(hasText("Motor: $label"))
                val target = hasText("Motor: $label")
                screen.wp21AwaitWindowFrames()
                screen.onNode(target).assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
                screen.wp21AwaitNode(target and isFocused())
                screen.onNode(target and isFocused()).performKeyInput { pressKey(Key.DirectionCenter) }
                // No channel zap/retry between the switch and its frame assertion.
                awaitFrame(engine, before)
            }
            val logs = diagnostics()
            assertTrue("App diagnostics must be readable", logs.contains("LumenaraOutput"))
            assertFalse("Native window conflict in app diagnostics:\n$logs",
                logs.contains("already connected", ignoreCase = true))
        } finally {
            onMain { screen.activity.setContent { } }
            runBlocking { saved.forEach { (key, value) -> prefs.set(key, value) } }
        }
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test fun failedBPreparationCannotSaveReusedAPosition() = fixture { repo, model, rows ->
        val selected = mutableStateOf(rows[0])
        val current = AtomicReference<ExoPlayer?>()
        var failed = false
        screen.runOnUiThread {
            screen.activity.setContent {
                LumenaraTheme {
                    Video(model, selected.value, Modifier.fillMaxSize(),
                        ready = { current.set(it) }, failure = { failed = it })
                }
            }
        }
        awaitPlayer(current)
        screen.runOnIdle {
            current.get()!!.pause()
            current.get()!!.seekTo(40_000)
        }
        screen.waitUntil(10_000) { onMain { current.get()?.currentPosition == 40_000L } }
        screen.runOnIdle {
            // B still exists in Room, but preparation fails before setMediaItem.
            selected.value = rows[1].copy(source = "wp04-missing-source")
        }
        screen.waitUntil(10_000) { onMain { failed } }
        screen.runOnIdle { selected.value = rows[2] }
        screen.waitUntil(10_000) {
            onMain { current.get()?.currentMediaItem?.mediaId != null && !failed && current.get()?.playbackState == Player.STATE_READY }
        }
        screen.runOnIdle { screen.activity.setContent { } }
        // Drain earlier progress writes before checking B; an A write proves cleanup ran.
        screen.waitUntil(10_000) { runBlocking { (repo.library.mark(rows[0].id)?.position ?: 0) >= 40_000 } }
        runBlocking { repo.updateMark(rows[2].id) { it } } // Transaction barrier after queued cleanup writes.
        assertEquals(0L, runBlocking { repo.library.mark(rows[1].id)?.position ?: 0 })
    }

    @Test fun homeReturnUsesLatestPositionInsteadOfOriginalTransfer() = fixture { _, model, rows ->
        lateinit var owner: Owner
        val current = AtomicReference<ExoPlayer?>()
        screen.runOnUiThread {
            owner = Owner().also { it.registry.currentState = Lifecycle.State.RESUMED }
            screen.activity.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    LumenaraTheme {
                        Video(model, rows[0], Modifier.fillMaxSize(), initial = 10_000,
                            ready = { current.set(it) })
                    }
                }
            }
        }
        awaitPlayer(current)
        screen.runOnIdle {
            current.get()!!.pause()
            current.get()!!.seekTo(40_000)
        }
        screen.waitUntil(10_000) { onMain { current.get()?.currentPosition == 40_000L } }
        screen.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        screen.waitUntil(10_000) { current.get() == null }
        screen.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        awaitPlayer(current)
        screen.runOnIdle {
            assertEquals(40_000L, current.get()!!.currentPosition)
            assertFalse("User pause survives engine teardown", current.get()!!.playWhenReady)
        }
    }

    @Test fun vlcTransientFocusUserPauseAndHomeCleanUpScreenFlag() = fixture { _, model, rows ->
        val test = InstrumentationRegistry.getInstrumentation()
        val session = PlaybackOwnership(rows[0].id)
        lateinit var owner: Owner
        lateinit var manager: AudioManager
        lateinit var interruption: AudioFocusRequest
        onMain {
            owner = Owner().also { it.registry.currentState = Lifecycle.State.RESUMED }
            manager = checkNotNull(screen.activity.getSystemService(AudioManager::class.java))
            interruption = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { }.build()
            screen.activity.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    LumenaraTheme {
                        VlcScreen(model, rows[0], 0, {}, {}, rows, null, {}, { _, _ -> }, {},
                            remember { LiveUrlCache(model) }, {}, next = {},
                            sleepTimer = remember { dev.lumenara.catalog.SleepTimer() },
                            sleepTimerVersion = 0, onSleepTimerChanged = {}, episodeEnded = {},
                            delayMs = 0, delayReady = true, changeSubtitleDelay = {}, ownership = session)
                    }
                }
            }
        }
        fun layout(): VLCVideoLayout? = findLayout(screen.activity.window.decorView)
        fun awaitState(reason: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
            phase.set(reason)
            android.util.Log.i("LumenaraWp04", reason)
            try {
                screen.waitUntil(conditionDescription = reason, timeoutMillis = timeoutMs) {
                    onMain {
                        val view = layout()
                        lastPlaybackState.set("lifecycle=${owner.lifecycle.currentState} layout=${view != null} " +
                            "attached=${view?.isAttachedToWindow} windowFocus=${screen.activity.hasWindowFocus()} " +
                            "keepScreenOn=${view?.keepScreenOn} wantsPlay=${session.wantsPlay} bound=${session.hasBoundMedia}")
                        condition()
                    }
                }
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError("WP04 $reason; ${lastPlaybackState.get()}", failure)
            }
        }
        fun awaitAwake(awake: Boolean, reason: String) {
            awaitState("$reason: keepScreenOn=$awake", 30_000) { layout()?.keepScreenOn == awake }
        }
        fun sendRemoteKey(code: Int, reason: String) {
            // Media binding and layout publication precede VlcScreen's post-layout
            // focus requests. A native media key sent in that gap is simply lost.
            val focusedPlayer = hasTestTag("vlc-player") and isFocused()
            screen.wp21AwaitNode(focusedPlayer)
            screen.wp21AwaitWindowFrames()
            screen.wp21AwaitNode(focusedPlayer)
            awaitState("$reason: attached player window has focus") {
                screen.activity.hasWindowFocus() && layout()?.isAttachedToWindow == true
            }
            phase.set(reason)
            test.sendKeyDownUpSync(code)
        }
        try {
            awaitAwake(true, "initial playback")
            lateinit var oldLayout: VLCVideoLayout
            screen.runOnIdle {
                oldLayout = checkNotNull(layout())
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(interruption))
            }
            awaitAwake(false, "transient focus loss")
            assertTrue(onMain { session.wantsPlay })
            screen.runOnIdle { manager.abandonAudioFocusRequest(interruption) }
            awaitAwake(true, "focus regain resumes playback")
            screen.runOnIdle { assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(interruption)) }
            awaitAwake(false, "second transient focus loss")
            sendRemoteKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "send user pause")
            awaitState("user pause clears play intent") { !session.wantsPlay }
            screen.runOnIdle { manager.abandonAudioFocusRequest(interruption) }
            phase.set("focus regain after user pause: await idle")
            screen.waitForIdle() // Also covered by the outer wall-clock deadline.
            onMain { assertFalse("User pause survives focus regain", checkNotNull(layout()).keepScreenOn) }
            // Home while paused: teardown must clear the old view and preserve intent.
            screen.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
            awaitState("Home removes VLC layout") { layout() == null }
            awaitInputRelease(session, "Home input teardown")
            awaitState("Home detaches the old VLC layout") { !oldLayout.isAttachedToWindow }
            assertFalse("Home clears the removed view's screen flag", onMain { oldLayout.keepScreenOn })
            screen.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
            awaitAwake(false, "Home return retains user pause")
            awaitState("Home return binds fresh media", 30_000) { session.hasBoundMedia }
            onMain {
                assertNotSame("Home return creates a fresh layout", oldLayout, checkNotNull(layout()))
                assertFalse("Home return preserves user intent", session.wantsPlay)
                assertFalse("Bound media stays paused after Home return", checkNotNull(layout()).keepScreenOn)
            }
            sendRemoteKey(KeyEvent.KEYCODE_MEDIA_PLAY, "send user play after Home")
            awaitState("user play after Home sets play intent") { session.wantsPlay }
            awaitAwake(true, "user play after Home")
            screen.runOnIdle {
                oldLayout = checkNotNull(layout())
                screen.activity.setContent { }
            }
            awaitState("disposal clears the old view's screen flag") { !oldLayout.keepScreenOn }
            awaitInputRelease(session, "final input teardown")
        } finally {
            onMain { manager.abandonAudioFocusRequest(interruption) }
        }
    }

    private fun awaitInputRelease(session: PlaybackOwnership, reason: String) {
        phase.set(reason)
        // Keep this job outside runBlocking: its timeout must not join a job queued on a dead Main.
        val scope = CoroutineScope(Dispatchers.Main)
        val released = scope.async { session.awaitInputRelease() }
        try {
            runBlocking { withTimeout(10_000) { released.await() } }
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("$reason: input not released within 10000 ms; ${lastPlaybackState.get()}", failure)
        } finally {
            scope.cancel()
        }
    }

    private fun findLayout(view: View): VLCVideoLayout? {
        if (view is VLCVideoLayout) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findLayout(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun awaitPlayer(current: AtomicReference<ExoPlayer?>) {
        screen.waitUntil(30_000) { onMain { current.get()?.playbackState == Player.STATE_READY } }
    }

    private fun <T> onMain(block: () -> T): T {
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) return block()
        val task = FutureTask<T> { block() }
        val handler = Handler(main)
        check(handler.post(task)) { "Main looper rejected WP04 task: ${phase.get()}" }
        try {
            return task.get(5, TimeUnit.SECONDS)
        } catch (failure: TimeoutException) {
            throw AssertionError("Main did not complete WP04 task within 5000 ms: ${phase.get()}; " +
                "${lastPlaybackState.get()}; main=${main.thread.state}\n" +
                main.thread.stackTrace.joinToString("\n"), failure)
        } catch (failure: ExecutionException) {
            throw (failure.cause ?: failure)
        } finally {
            handler.removeCallbacks(task)
            task.cancel(false)
        }
    }

    private fun fixture(block: (Repository, LibraryModel, List<Item>) -> Unit) {
        val test = InstrumentationRegistry.getInstrumentation()
        val repo = Repository.get(test.targetContext)
        val name = "Test · WP04 ${System.nanoTime()}"
        val bytes = test.context.assets.open("audio-subtitle-test.mp4").use { it.readBytes() }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/list") return MockResponse().setBody(buildString {
                        appendLine("#EXTM3U")
                        repeat(3) { index ->
                            appendLine("#EXTINF:-1 group-title=\"Filmler\",WP04 $index")
                            appendLine(server.url("/movie/$index.mp4"))
                        }
                    })
                    val range = request.getHeader("Range")?.substringAfter("bytes=")
                    val start = range?.substringBefore('-')?.toIntOrNull() ?: 0
                    val end = (range?.substringAfter('-')?.toIntOrNull() ?: bytes.lastIndex).coerceAtMost(bytes.lastIndex)
                    if (start >= bytes.size || end < start) return MockResponse().setResponseCode(416)
                    return MockResponse().setResponseCode(if (range != null) 206 else 200)
                        .setHeader("Content-Type", "video/mp4")
                        .setHeader("Accept-Ranges", "bytes")
                        .apply { if (range != null) setHeader("Content-Range", "bytes $start-$end/${bytes.size}") }
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                }
            }
            server.start()
            var sourceId: String? = null
            try {
                val rows = runBlocking {
                    repo.add(name, SourceSpec(server.url("/list").toString(), true))
                    val source = repo.library.snapshot().single { it.name == name }
                    sourceId = source.id
                    repo.browsePage(source.id, "MOVIE", "", "", "", 80, 0).first()
                }
                assertEquals(3, rows.size)
                lateinit var model: LibraryModel
                onMain { model = ViewModelProvider(screen.activity)[LibraryModel::class.java] }
                block(repo, model, rows)
            } finally {
                onMain { screen.activity.setContent { } }
                runBlocking { sourceId?.let { repo.remove(it) } }
            }
        }
    }
}
