package dev.lumenara.baselineprofile

import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

/** Test-APK-only fixture; no app hook, direct DB write, remote provider or data reset. */
internal class S2Fixture : Closeable {
    val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val server = MockWebServer()
    private val requested = ConcurrentHashMap.newKeySet<String>()

    init {
        requireEmulator(device)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val video = assets.open("S2Fixture.mp4").use { it.readBytes() }
        val artwork = assets.open("S2Artwork.png").use { it.readBytes() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                requested.add(path)
                return when {
                    path == "/list" -> MockResponse().setBody(playlist())
                    path == "/art/success.png" -> MockResponse().setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(artwork))
                    path.startsWith("/art/") -> MockResponse().setResponseCode(404)
                    path.startsWith("/live/") || path.startsWith("/movie/") || path.startsWith("/series/") -> {
                        // Media3 can request a suffix after reading the MP4 index.
                        val range = request.getHeader("Range")
                        val start = range?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        if (start !in video.indices) MockResponse().setResponseCode(416)
                        else MockResponse().setResponseCode(if (range == null) 200 else 206)
                            .setHeader("Content-Type", "video/mp4").setHeader("Accept-Ranges", "bytes")
                            .apply { if (range != null) setHeader("Content-Range", "bytes $start-${video.lastIndex}/${video.size}") }
                            .setBody(Buffer().write(video, start, video.size - start))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        // Fixed loopback port survives the collection -> optimized APK upgrade and both arms.
        server.start(InetAddress.getByName("127.0.0.1"), 18762)
    }

    private fun playlist() = buildString {
        append("#EXTM3U\n")
        repeat(48) { index ->
            val logo = if (index == 2) "" else "tvg-logo=\"${server.url(if (index % 2 == 0) "/art/success.png" else "/art/error.png")}\""
            append("#EXTINF:-1 $logo group-title=\"Wp20 Spor\",Wp20 Kanal ${index.toString().padStart(2, '0')}\n")
            append("${server.url("/live/$index")}\n")
        }
        append("#EXTINF:-1 tvg-logo=\"${server.url("/art/success.png")}\" group-title=\"Wp20 Filmler\",Wp20 Gece Treni\n")
        append("${server.url("/movie/1.mp4")}\n")
        repeat(2) { episode ->
            append("#EXTINF:-1 tvg-logo=\"${server.url("/art/error.png")}\" group-title=\"Wp20 Diziler\",Wp20 Yolculuk S01E0${episode + 1}\n")
            append("${server.url("/series/${episode + 1}.mp4")}\n")
        }
    }

    fun seedFresh() = journey("Fresh fixture import and history") {
        device.executeShellCommand("am force-stop $PACKAGE")
        device.executeShellCommand("am start -W -n $PACKAGE/.MainActivity")
        required(By.res(Pattern.compile("hub|setup-screen")), "Hub/setup")
        requireJourney(device.hasObject(By.res("setup-screen")),
            "Fresh disposable AVD required; existing catalogs are rejected")
        activate(By.res("setup-add-m3u"), "Single-address source setup")
        // Setup.kt focuses the unified address field after the form is laid out.
        required(By.res("setup-address").focused(true), "Source form transition")
        val form = By.res("source-setup")
        enterText(By.res("setup-address"), server.url("/list").toString(), "Fixture playlist URL", form)
        // No method, HTTP toggle or name is required. Complete the address action
        // before activation, following the same focus transition as a remote keyboard.
        required(By.res("setup-name").text(""), "Optional source name remains blank")
        requireJourney(device.pressEnter(), "Complete source address")
        required(By.res("setup-submit").enabled(true).focused(true), "Address completion save focus")
        activate(By.res("setup-submit"), "Import fixture source", form)
        required(By.res("hub"), "Imported Hub")

        // Seed three recent channels: served image, HTTP-error fallback, missing-logo fallback.
        repeat(3) { index ->
            val previousFrames = currentLogs().split("channel_first_frame_media3").size
            activate(By.res("hub-Canlı TV"), "Live navigation")
            openCategory("Wp20 Spor")
            required(By.res("live-channels"), "Live grid")
            activate(By.res(Pattern.compile("live-channel-.+")).desc("Wp20 Kanal ${index.toString().padStart(2, '0')}"), "Live seed")
            required(By.desc("Tam ekran oynatıcı"), "Local live player")
            waitFor("Local live first frame") { currentLogs().split("channel_first_frame_media3").size > previousFrames }
            returnToHub()
        }
        activate(By.res("hub-Filmler"), "Movies navigation")
        openCategory("Wp20 Filmler")
        required(By.res("poster-grid"), "Movie grid")
        activate(By.res(Pattern.compile("poster-slot-.+")).desc("Wp20 Gece Treni"), "Movie seed")
        activate(By.res("details-play"), "Movie play")
        saveResume()
        activate(By.res("hub-Diziler"), "Series navigation")
        openCategory("Wp20 Diziler")
        required(By.res("poster-grid"), "Series grid")
        activate(By.res(Pattern.compile("poster-slot-.+")).desc("Wp20 Yolculuk"), "Series seed")
        // SeriesDetails loads the episodes asynchronously; wait for a playable episode.
        required(By.res("series-play").text("Oynat · 1. Bölüm"), "Loaded first episode")
        activate(By.res("series-play"), "Episode play")
        saveResume()
        assertPopulatedHub()
        requireJourney(requested.containsAll(listOf("/art/success.png", "/art/error.png")),
            "Fixture served artwork and HTTP-error fallback")
    }

    private fun saveResume() {
        required(By.desc("Tam ekran oynatıcı"), "Local VOD player")
        // Verify advancing playback, not a wall-clock sleep or merely a player container.
        val timeline = By.res("vod-timeline")
        val progress = By.text(Pattern.compile("0:0[2-9]")).hasAncestor(timeline)
        waitFor("Advancing local VOD progress; selector=$progress") {
            if (device.wait(Until.hasObject(progress), TRANSITION_TIMEOUT)) true
            else {
                // The banner expires after four seconds, even if emulator decoding
                // is still starting. LEFT reopens it and rewinds; require progress
                // again after that seek before accepting the resume fixture.
                if (!device.hasObject(timeline)) requireJourney(device.pressDPadLeft(), "Reveal VOD timeline")
                false
            }
        }
        returnToHub()
    }

    fun assertPopulatedHub() = journey("Populated Hub") {
        required(By.res("hub"), "Populated Hub")
        required(By.res("channel-shelf-Son kanal"), "Recent shelf")
        required(By.res(Pattern.compile("live-channel-.+")).desc("Wp20 Kanal 00"), "Recent channel")
        // The lower shelf may be below the initial viewport on a 1080p TV.
        reveal(By.res("shelf-Kaldığın yerden devam et"), By.res("hub"), "Resume shelf")
        required(By.clickable(true).desc("Wp20 Gece Treni"), "Movie resume")
        required(By.clickable(true).desc("Wp20 Yolculuk"), "Series resume")
    }

    fun awaitColdHub() = journey("Cold populated Hub") {
        required(By.res("hub-Canlı TV").focused(true), "Actual cold Hub navigation focus")
        required(By.res("channel-shelf-Son kanal"), "Cold populated recent shelf")
        waitFor("Terminal visible artwork and full Hub draw") { currentLogs().contains("startup_hub_full_draw") }
    }

    fun currentLogs(): String {
        val pid = device.executeShellCommand("pidof $PACKAGE").trim()
        requireJourney(pid.matches(Regex("[0-9]+")), "App process missing or ambiguous")
        return device.executeShellCommand("logcat -d -t 2000 --pid=$pid -s LumenaraPerf:I")
    }

    // MainActivity.kt exports test tags as *unqualified* resource IDs in src/main,
    // including nonMinifiedRelease and benchmarkRelease. Do not use By.res(PACKAGE, tag).
    fun required(selector: BySelector, description: String): UiObject2 = journey(description) {
        device.wait(Until.findObject(selector), TIMEOUT)
            ?: fail("$description; selector=$selector; waited ${TIMEOUT}ms")
    }

    fun activate(selector: BySelector, description: String, container: BySelector? = null) = journey(description) {
        if (container != null) reveal(selector, container, description)
        val enabled = By.copy(selector).enabled(true).focusable(true)
        val target = required(enabled, "$description enabled")
        // TV Material Surface handles DPAD, not injected touchscreen taps. Request
        // input focus through Compose's public accessibility bridge, then use the remote.
        if (!target.isFocused) accessibilityAction(enabled, AccessibilityNodeInfo.ACTION_FOCUS, description)
        required(By.copy(enabled).focused(true), "$description input focus")
        requireJourney(device.pressDPadCenter(), "$description DPAD Center")
    }

    fun enterText(selector: BySelector, value: String, description: String, container: BySelector? = null) = journey(description) {
        val field = if (container == null) required(selector, description) else reveal(selector, container, description)
        field.text = value
        required(By.copy(selector).text(value), "$description text applied")
    }

    private fun accessibilityAction(selector: BySelector, action: Int, description: String) {
        val target = required(selector, description)
        val id = target.resourceName ?: fail("$description has no exported resource ID; selector=$selector")
        val desc = target.contentDescription
        fun perform(node: AccessibilityNodeInfo): Boolean {
            if (node.packageName?.toString() == PACKAGE && node.viewIdResourceName == id &&
                node.contentDescription?.toString() == desc && node.isVisibleToUser) {
                return node.performAction(action)
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                if (perform(child)) return true
            }
            return false
        }
        waitFor("$description accessibility action=$action; selector=$selector") {
            InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.let(::perform) == true
        }
    }

    fun openCategory(name: String) = journey("Category $name") {
        val grid = By.res("category-grid")
        required(grid, "Category grid")
        activate(By.res("category-$name"), "Fixture category $name", grid)
    }

    fun returnToHub() = journey("Return to Hub") {
        repeat(8) {
            if (device.wait(Until.hasObject(By.res("hub")), TRANSITION_TIMEOUT)) return@journey
            requireJourney(device.pressBack(), "Back toward Hub")
        }
        required(By.res("hub"), "Return to Hub")
    }

    private fun reveal(selector: BySelector, container: BySelector, description: String): UiObject2 {
        // Allow composition/focus restoration to settle before scrolling. A one-shot
        // lookup followed only by DOWN can skip a field during the form transition.
        device.wait(Until.findObject(selector), TRANSITION_TIMEOUT)?.let { return it }
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        for (direction in listOf(Direction.UP, Direction.DOWN)) {
            for (attempt in 0 until 12) {
                if (SystemClock.uptimeMillis() >= deadline) fail("$description; selector=$selector; scroll deadline")
                val list = required(container, "$description scroll container")
                val canScroll = list.scroll(direction, 0.35f)
                device.wait(Until.findObject(selector), TRANSITION_TIMEOUT)?.let { return it }
                if (!canScroll) break
            }
        }
        return required(selector, "$description after scrolling $container")
    }

    private fun waitFor(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        fail("Timeout after ${TIMEOUT}ms: $description")
    }

    fun requireJourney(condition: Boolean, description: String) {
        if (!condition) fail(description)
    }

    fun <T> journey(description: String, action: () -> T): T = try {
        action()
    } catch (failure: Exception) {
        if (failure.message?.contains("Current UI hierarchy:") == true) throw failure
        fail("$description: ${failure.message}", failure)
    }

    fun fail(description: String, cause: Throwable? = null): Nothing {
        val hierarchy = try {
            ByteArrayOutputStream().use { output ->
                device.dumpWindowHierarchy(output)
                output.toString("UTF-8")
            }
        } catch (failure: Exception) {
            "<hierarchy dump failed: ${failure.message}>"
        }
        throw IllegalStateException("S2 missing required journey: $description\nCurrent UI hierarchy:\n$hierarchy", cause)
    }

    override fun close() = server.close()

    companion object {
        const val PACKAGE = "dev.lumenara.tv"
        const val TIMEOUT = 90_000L
        private const val TRANSITION_TIMEOUT = 3_000L

        fun requireEmulator(device: UiDevice) {
            // Intentionally narrower than the host gate. Keep in sync with the reviewed allowlist.
            check(InstrumentationRegistry.getArguments().getString("wp20.profileSerial") == "emulator-5580") {
                "S2 requires the explicitly allowlisted emulator-5580"
            }
            check(Build.VERSION.SDK_INT == 36 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
                "S2 requires API36 x86_64"
            }
            check(device.executeShellCommand("getprop ro.kernel.qemu").trim() == "1") {
                "S2 profile tooling is forbidden on physical devices"
            }
            check(InstrumentationRegistry.getInstrumentation().context.packageManager
                .hasSystemFeature("android.software.leanback")) { "S2 requires Android TV" }
        }
    }
}
