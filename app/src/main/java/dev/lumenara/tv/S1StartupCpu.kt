package dev.lumenara.tv

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File

internal enum class S1CpuPhase(val label: String) {
    SHELL("shell"), SHELVES("shelves"), LOCAL("local"), FULL("full"), OBSERVED_15S("15s")
}

/** Linux stat field offsets start at field 3, after the last ')' in comm. No assumed CLK_TCK. */
internal data class S1ProcessTicks(val user: Long, val system: Long, val birth: Long) {
    companion object {
        fun parse(stat: String): S1ProcessTicks {
            val end = stat.lastIndexOf(')')
            require(end >= 0)
            val fields = stat.substring(end + 1).trim().split(Regex("\\s+"))
            return S1ProcessTicks(fields[11].toLong(), fields[12].toLong(), fields[19].toLong()).also {
                require(it.user >= 0 && it.system >= 0 && it.birth >= 0)
            }
        }
    }
}

/** Reserve before reading: repeated draws and concurrent callbacks never retry even a failed read. */
internal class S1CpuPhases(private val sample: (S1CpuPhase) -> Unit) {
    private val reported = mutableSetOf<S1CpuPhase>()
    fun record(phase: S1CpuPhase) {
        val first = synchronized(reported) { reported.add(phase) }
        if (first) sample(phase)
    }
}

internal object S1StartupCpu {
    private val phases = S1CpuPhases { phase ->
        val begin = SystemClock.uptimeMillis()
        val beginElapsed = SystemClock.elapsedRealtime()
        val fields = try {
            val hz = Os.sysconf(OsConstants._SC_CLK_TCK)
            check(hz > 0)
            val ticks = S1ProcessTicks.parse(File("/proc/self/stat").readText())
            "status=measured user_ticks=${ticks.user} system_ticks=${ticks.system} " +
                "birth_ticks=${ticks.birth} ticks_per_second=$hz"
        } catch (_: Exception) {
            // Neither an assumed clock rate nor Process.getElapsedCpuTime replaces denied counters.
            "status=unmeasured reason=counter_unavailable"
        }
        val endElapsed = SystemClock.elapsedRealtime()
        val end = SystemClock.uptimeMillis()
        Perf.s1Event("startup_cpu_phase", "phase=${phase.label} $fields " +
            "read_begin_uptime_ms=$begin read_end_uptime_ms=$end " +
            "read_begin_elapsed_ms=$beginElapsed read_end_elapsed_ms=$endElapsed")
    }
    fun sample(phase: S1CpuPhase) = phases.record(phase)
}
