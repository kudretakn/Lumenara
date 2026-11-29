package dev.lumenara.tv

import android.os.Process
import android.os.SystemClock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicLong

/** Startup-only observations. No Compose state, target identities, retries or focus policy. */
internal object S1HubFocus {
    private fun active() = SystemClock.uptimeMillis() - Process.getStartUptimeMillis() <= 15_000
    private val effects = AtomicLong()
    fun effect(context: CoroutineContext) {
        if (!active()) return
        val token = effects.incrementAndGet()
        Perf.s1Event("startup_focus_effect", "effect=$token edge=start")
        context[Job]?.invokeOnCompletion { error ->
            if (active()) Perf.s1Event("startup_focus_effect", "effect=$token edge=end cancelled=${error != null}")
        }
    }
    fun windowFocus(focused: Boolean) {
        if (active()) Perf.s1Event("startup_window_focus", "has_focus=$focused")
    }
    fun changed(hasFocus: Boolean) {
        if (active()) Perf.s1Event("startup_focus_event", "has_focus=$hasFocus")
    }
    suspend fun <T> requestSuspend(block: suspend () -> T): T {
        if (!active()) return block()
        Perf.s1Event("startup_focus_request", "edge=start")
        var completed = false
        var accepted = "unmeasured"
        val began = SystemClock.uptimeMillis()
        return try {
            val result = block()
            if (result is Boolean) accepted = result.toString()
            completed = true
            result
        } finally {
            Perf.s1Event("startup_focus_request", "edge=end completed=$completed accepted=$accepted ms=${SystemClock.uptimeMillis() - began}")
        }
    }
    fun <T> request(block: () -> T): T {
        if (!active()) return block()
        Perf.s1Event("startup_focus_request", "edge=start")
        var completed = false
        var accepted = "unmeasured"
        return try {
            val result = Perf.s1Measure("startup_focus_request_call", block)
            if (result is Boolean) accepted = result.toString()
            completed = true
            result
        } finally {
            Perf.s1Event("startup_focus_request", "edge=end completed=$completed accepted=$accepted")
        }
    }
}
