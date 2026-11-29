package dev.lumenara.baselineprofile

import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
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

    fun seedFresh() {
        device.executeShellCommand("am force-stop $PACKAGE")
        device.executeShellCommand("am start -W -n $PACKAGE/.MainActivity")
        required(By.res(Pattern.compile("hub|setup-screen")), "Hub/setup")
        check(device.hasObject(By.res("setup-screen"))) { "S2 requires a fresh disposable AVD; existing catalogs are rejected" }
        required(By.res("setup-add-m3u"), "M3U setup").click()
        reveal(By.res("setup-name")).text = "S2 Profile fixture"
        reveal(By.res("setup-address")).text = server.url("/list").toString()
        reveal(By.res("setup-advanced")).click()
        reveal(By.res("setup-http-compat")).click()
        reveal(By.res("setup-submit")).click()
        required(By.res("hub"), "Imported Hub")

        // Seed three recent channels: served image, HTTP-error fallback, missing-logo fallback.
        repeat(3) { index ->
            val previousFrames = currentLogs().split("channel_first_frame_media3").size
            required(By.res("hub-Canlı TV"), "Live navigation").click()
            category("Wp20 Spor").click()
            required(By.res("live-channels"), "Live grid")
            required(By.res(Pattern.compile("live-channel-.+")).desc("Wp20 Kanal ${index.toString().padStart(2, '0')}"), "Live seed").click()
            required(By.desc("Tam ekran oynatıcı"), "Local live player")
            waitFor("Local live first frame") { currentLogs().split("channel_first_frame_media3").size > previousFrames }
            returnToHub()
        }
        required(By.res("hub-Filmler"), "Movies navigation").click()
        category("Wp20 Filmler").click()
        required(By.res("poster-grid"), "Movie grid")
        required(By.clickable(true).desc("Wp20 Gece Treni"), "Movie seed").click()
        required(By.res("details-play"), "Movie play").click()
        saveResume()
        required(By.res("hub-Diziler"), "Series navigation").click()
        category("Wp20 Diziler").click()
        required(By.res("poster-grid"), "Series grid")
        required(By.clickable(true).desc("Wp20 Yolculuk"), "Series seed").click()
        required(By.res("series-play"), "Episode play").click()
        saveResume()
        assertPopulatedHub()
        check(requested.containsAll(listOf("/art/success.png", "/art/error.png"))) {
            "S2 fixture did not exercise served artwork and HTTP-error fallback"
        }
    }

    private fun saveResume() {
        required(By.desc("Tam ekran oynatıcı"), "Local VOD player")
        // Verify advancing playback, not a wall-clock sleep or merely a player container.
        required(By.res("vod-timeline"), "VOD progress")
        required(By.text(Pattern.compile("0:0[2-9]")), "Advancing local VOD progress")
        returnToHub()
    }

    fun assertPopulatedHub() {
        required(By.res("hub"), "Populated Hub")
        required(By.res("channel-shelf-Son kanal"), "Recent shelf")
        required(By.res(Pattern.compile("live-channel-.+")).desc("Wp20 Kanal 00"), "Recent channel")
        // The lower shelf may be below the initial viewport on a 1080p TV.
        repeat(3) {
            if (!device.hasObject(By.clickable(true).desc("Wp20 Yolculuk"))) {
                required(By.res("hub"), "Hub scroll").scroll(Direction.DOWN, 0.35f)
                device.waitForIdle()
            }
        }
        required(By.res("shelf-Kaldığın yerden devam et"), "Resume shelf")
        required(By.clickable(true).desc("Wp20 Gece Treni"), "Movie resume")
        required(By.clickable(true).desc("Wp20 Yolculuk"), "Series resume")
    }

    fun awaitColdHub() {
        required(By.res("hub-Canlı TV").focused(true), "Actual cold Hub navigation focus")
        required(By.res("channel-shelf-Son kanal"), "Cold populated recent shelf")
        waitFor("Terminal visible artwork and full Hub draw") { currentLogs().contains("startup_hub_full_draw") }
    }

    fun currentLogs(): String {
        val pid = device.executeShellCommand("pidof $PACKAGE").trim()
        check(pid.matches(Regex("[0-9]+"))) { "S2 app process missing or ambiguous" }
        return device.executeShellCommand("logcat -d -t 2000 --pid=$pid -s LumenaraPerf:I")
    }

    fun required(selector: BySelector, description: String): UiObject2 =
        device.wait(Until.findObject(selector), TIMEOUT) ?: error("S2 missing required journey: $description")

    fun category(name: String): UiObject2 {
        required(By.res("category-grid"), "Category grid")
        return required(By.res("category-$name").clickable(true), "Fixture category")
    }

    fun returnToHub() {
        repeat(8) {
            if (device.hasObject(By.res("hub"))) return
            device.pressBack()
            device.waitForIdle()
        }
        required(By.res("hub"), "Return to Hub")
    }

    private fun reveal(selector: BySelector): UiObject2 {
        repeat(10) {
            device.findObject(selector)?.let { return it }
            required(By.res("source-setup"), "Setup form").scroll(Direction.DOWN, 0.6f)
            device.wait(Until.hasObject(selector), 1_000L)
        }
        return required(selector, "Setup control")
    }

    private fun waitFor(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error("S2 timeout: $description")
    }

    override fun close() = server.close()

    companion object {
        const val PACKAGE = "dev.lumenara.tv"
        const val TIMEOUT = 30_000L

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
