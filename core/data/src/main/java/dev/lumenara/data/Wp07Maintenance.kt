package dev.lumenara.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Keep row caps from collapsing when slow commits dominate the measurement. */
internal class Wp07BatchBudget(private val minimumLimit: Int = 8, private val maximumLimit: Int = 32) {
    init { require(minimumLimit in 1..16 && maximumLimit >= 16) }
    var limit: Int = 16
        private set
    fun record(elapsedMillis: Long) {
        limit = when {
            elapsedMillis >= 25 -> (limit / 2).coerceAtLeast(minimumLimit)
            elapsedMillis < 10 -> (limit + 1).coerceAtMost(maximumLimit)
            else -> limit
        }
    }
}

internal class Wp07MaintenanceRunner(
    private val queue: BackgroundWorkQueue,
    private val userWaiting: () -> Boolean,
    private val clockMillis: () -> Long,
    private val budget: Wp07BatchBudget = Wp07BatchBudget(),
    // Time-capped row workers can exclude acquisition/query/commit from adaptation.
    private val batchWorkMillis: (() -> Long)? = null,
    private val batch: suspend (Int) -> Boolean,
) {
    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            val more = queue.whenMaintenanceIdle {
                if (userWaiting()) true else {
                    val start = clockMillis()
                    batch(budget.limit).also {
                        budget.record(batchWorkMillis?.invoke() ?: (clockMillis() - start))
                    }
                }
            }
            if (!more) return
            // Every transaction returns to the gate, including after the startup deadline.
            delay(50)
        }
    }
}
