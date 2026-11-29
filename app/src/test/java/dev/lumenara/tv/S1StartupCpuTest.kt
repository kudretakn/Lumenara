package dev.lumenara.tv

import org.junit.Assert.*
import org.junit.Test

class S1StartupCpuTest {
    @Test fun processCountersUseLinuxFieldsAfterParenthesizedName() {
        val fields = MutableList(20) { "0" }
        fields[0] = "R"
        fields[11] = "250"
        fields[12] = "125"
        fields[19] = "1000"
        assertEquals(S1ProcessTicks(250, 125, 1000),
            S1ProcessTicks.parse("42 (name (with spaces)) ${fields.joinToString(" ")}"))
    }
    @Test fun invalidCountersAreRejectedInsteadOfInventingZeroCpu() {
        for (value in listOf("", "42 (app) S", "42 (app) " + List(20) { "-1" }.joinToString(" "))) {
            assertTrue(runCatching { S1ProcessTicks.parse(value) }.isFailure)
        }
    }
    @Test fun everyFixedPhaseEmitsOnceEvenAfterAFailedSample() {
        val phases = mutableListOf<S1CpuPhase>()
        val samples = S1CpuPhases { phases.add(it); if (it == S1CpuPhase.SHELL) error("denied") }
        runCatching { samples.record(S1CpuPhase.SHELL) }
        S1CpuPhase.entries.forEach { samples.record(it); samples.record(it) }
        assertEquals(S1CpuPhase.entries.toList(), phases)
        assertEquals(listOf("shell", "shelves", "local", "full", "15s"), phases.map { it.label })
    }
}
