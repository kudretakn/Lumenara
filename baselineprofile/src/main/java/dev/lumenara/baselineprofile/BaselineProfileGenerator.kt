package dev.lumenara.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.util.regex.Pattern
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit API36 emulator tooling. A missing journey fails the complete collection. */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val baselineProfile = BaselineProfileRule()

    @Test
    fun startupAndBrowse() {
        S2Fixture().use { fixture ->
            fixture.seedFresh()
            // Only the populated cold Hub belongs in startup layout. Fixture import,
            // playback/history preparation and local-screen browsing are outside this block.
            baselineProfile.collect(
                packageName = S2Fixture.PACKAGE,
                outputFilePrefix = "Wp20Startup",
                includeInStartupProfile = true,
                strictStability = true,
            ) {
                killProcess()
                pressHome()
                startActivityAndWait()
                fixture.awaitColdHub()
            }
            baselineProfile.collect(
                packageName = S2Fixture.PACKAGE,
                outputFilePrefix = "Wp20Browse",
                includeInStartupProfile = false,
                strictStability = true,
            ) {
                killProcess()
                pressHome()
                startActivityAndWait()
                fixture.awaitColdHub()
                fixture.required(By.res("hub-Canlı TV"), "Live navigation").click()
                fixture.category("Wp20 Spor").click()
                fixture.required(By.res("live-channels"), "Live grid")
                val liveFocus = By.res(Pattern.compile("live-channel-.+")).focused(true)
                val initial = fixture.required(liveFocus, "Initial Live focus").contentDescription
                repeat(16) { fixture.device.pressDPadDown(); fixture.device.waitForIdle() }
                check(fixture.required(liveFocus, "Moved Live focus").contentDescription != initial) {
                    "S2 Live DPAD movement did not move focus"
                }
                fixture.returnToHub()
                fixture.required(By.res("hub-Filmler"), "Movies navigation").click()
                fixture.category("Wp20 Filmler").click()
                fixture.required(By.res("poster-grid"), "Movie grid")
                fixture.required(By.clickable(true).desc("Wp20 Gece Treni"), "Movie poster").click()
                fixture.required(By.res("details-content"), "Movie details")
                fixture.returnToHub()
                fixture.required(By.res("hub-Ara"), "Search navigation").click()
                fixture.required(By.res("search-input"), "Search input").text = "Wp20 Gece"
                fixture.required(By.res("search-results"), "Search results")
                fixture.required(By.res(Pattern.compile("search-slot-.+")).desc("Wp20 Gece Treni"), "Populated search result")
                fixture.returnToHub()
            }
        }
    }
}
