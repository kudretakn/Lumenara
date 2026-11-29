package dev.lumenara.tv

import org.junit.Test

/** Real SIGKILL/Binder death with Room WAL, DataStore and AndroidKeyStore, never an exception fake. */
class ProcessDeathRecoveryTest {
    @Test fun restoreIsAtomicAtEveryDurabilityBoundary() = matrix("restore")
    @Test fun sourceRemovalPreservesRecoverableUserStateAtEveryBoundary() = matrix("delete")
    @Test fun sourceReadditionPreservesRecoverableUserStateAtEveryBoundary() = matrix("add")

    @Test fun generationPublicationIsAtomicAtEveryBoundary() {
        matrix("restore", listOf("generation-prepared", "generation-loading", "generation-ready",
            "generation-before-publish", "generation-pointer", "generation-published", "generation-cleanup"))
    }

    private fun matrix(operation: String, boundaries: List<String> = listOf("before_undo", "after_undo",
        "after_checkpoint", "after_settings", "before_commit", "after_commit")) {
        wp11Server().use { server ->
            val endpoint = server.url("/list?fixture=wp11-private").toString()
            for (boundary in boundaries) {
                val committed = boundary in setOf("after_commit", "generation-published", "generation-cleanup")
                Wp11RecoveryClient().use { client ->
                    client.command("seed", operation, endpoint, boundary, expected = "seeded")
                    client.command("mutate", operation, endpoint, boundary, expected = "paused")
                    client.killAndAwaitDeath()
                }
                Wp11RecoveryClient().use { reopened ->
                    reopened.command("verify", operation, endpoint, boundary, committed = committed, expected = "verified")
                    reopened.killAndAwaitDeath()
                }
                // Recovery is idempotent; the first restart must not consume or duplicate user state.
                Wp11RecoveryClient().use { again ->
                    again.command("upgrade", operation, boundary = boundary,
                        committed = operation == "restore" && committed, expected = "verified")
                }
            }
        }
    }
}
