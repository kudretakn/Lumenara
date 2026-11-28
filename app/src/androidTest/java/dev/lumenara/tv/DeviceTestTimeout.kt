package dev.lumenara.tv

import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/** Outermost rule: includes Activity/Compose teardown, even when Main or JNI cannot be interrupted. */
class DeviceTestTimeout(
    private val timeoutMs: Long,
    private val diagnostic: () -> String = { "" },
) : TestRule {
    override fun apply(base: Statement, description: org.junit.runner.Description) = object : Statement() {
        override fun evaluate() {
            val runnerBudget = InstrumentationRegistry.getArguments().getString("lumenaraTimeoutMs")?.toLongOrNull()
            // Capture before an existing @Test timeout interrupts its inner worker.
            val methodBudget = description.getAnnotation(org.junit.Test::class.java)?.timeout
                ?.takeIf { it > 0 }?.let { (it - 1_000).coerceAtLeast(1) } ?: timeoutMs
            val budget = minOf(timeoutMs, methodBudget, runnerBudget?.takeIf { it > 0 } ?: timeoutMs)
            val work = FutureTask<Unit> { base.evaluate() }
            thread(name = "lumenara-device-test", isDaemon = true) { work.run() }
            try {
                work.get(budget, TimeUnit.MILLISECONDS)
            } catch (failure: TimeoutException) {
                // Capture BEFORE interrupting: cleanup could otherwise hide the original wait.
                val detail = runCatching(diagnostic).getOrDefault("diagnostic unavailable")
                val dump = buildString {
                    appendLine("Device test timeout after ${budget}ms: ${description.displayName}; $detail")
                    Thread.getAllStackTraces().entries.sortedBy { it.key.name }.forEach { (t, stack) ->
                        appendLine("thread=${t.name} id=${t.id} state=${t.state} daemon=${t.isDaemon}")
                        stack.forEach { appendLine("  at $it") }
                    }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("lumenaraTimeoutTest", "${description.className}#${description.methodName}")
                })
                dump.lineSequence().forEach { line ->
                    Log.e("LumenaraTestTimeout", line)
                    // Streaming status survives an uninterruptible Activity rule teardown and
                    // is retained in instrument-*.txt by the host runner, without root/debuggerd.
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                        putString("stream", "$line\n")
                    })
                }
                work.cancel(true)
                throw AssertionError(dump, failure)
            } catch (failure: ExecutionException) {
                throw (failure.cause ?: failure)
            }
        }
    }
}
