package dev.lumenara.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/** One installed, R8-optimized benchmarkRelease APK; only compilation mode changes.
 * Run separately from generation, after its populated fixture survives install -r.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class S2StartupComparisonTest {
    @get:Rule val benchmark = MacrobenchmarkRule()

    @Test fun aColdNone() = compare("none", CompilationMode.None())

    @Test fun bColdRequiredProfile() = compare(
        "required-profile", CompilationMode.Partial(
            baselineProfileMode = BaselineProfileMode.Require,
            warmupIterations = 0,
        ),
    )

    private fun compare(arm: String, mode: CompilationMode) {
        S2Fixture().use { fixture ->
            // No seed here: both arms must use exactly the collection fixture and its URLs.
            benchmark.measureRepeated(
                packageName = S2Fixture.PACKAGE,
                metrics = listOf(StartupTimingMetric()),
                compilationMode = mode,
                startupMode = StartupMode.COLD,
                iterations = 10,
                setupBlock = {
                    fixture.journey("Comparison setup $arm iteration=$iteration") {
                        // Macrobenchmark has installed/skipped the profile and reset/compiled ART
                        // before setupBlock. Require recorded evidence for *each* measured launch.
                        val dexopt = fixture.device.executeShellCommand("dumpsys package dexopt")
                        val appBlock = dexopt.substringAfter("[${S2Fixture.PACKAGE}]", "")
                            .substringBefore("\n  [")
                        fixture.requireJourney(appBlock.isNotBlank(), "App dexopt evidence")
                        val statuses = Regex("\\[status=([^]]+)]").findAll(appBlock).map { it.groupValues[1] }.toList()
                        fixture.requireJourney(statuses.isNotEmpty() && statuses.all {
                            if (arm == "required-profile") it == "speed-profile"
                            else it == "verify" || it == "run-from-apk"
                        }, "Unexpected compilation state for $arm: $statuses")
                        val context = InstrumentationRegistry.getInstrumentation().context
                        val output = File(checkNotNull(context.getExternalFilesDir(null)), "S2-compilation-$arm.txt")
                        output.appendText("iteration=$iteration\n$appBlock\n")
                        pressHome()
                    }
                },
                measureBlock = {
                    fixture.journey("Cold comparison $arm iteration=$iteration") {
                        startActivityAndWait()
                        fixture.awaitColdHub()
                        val full = Regex("startup_hub_full_draw process_ms=([0-9]+)")
                            .find(fixture.currentLogs())?.groupValues?.get(1)?.toLong()
                            ?: fixture.fail("Full-Hub process-age draw diagnostic")
                        val context = InstrumentationRegistry.getInstrumentation().context
                        File(checkNotNull(context.getExternalFilesDir(null)), "S2-full-hub-$arm.jsonl")
                            .appendText(JSONObject().put("iteration", iteration)
                                .put("fullHubProcessMs", full).toString() + "\n")
                    }
                },
            )
        }
    }
}
