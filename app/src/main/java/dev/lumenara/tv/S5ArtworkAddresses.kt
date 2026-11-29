package dev.lumenara.tv

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Home-lifetime, bounded decrypted-address cache. A cancelled/failed lookup is never cached.
 * The lane covers only local address resolution, never HTTP, decode or an import lock.
 */
internal class S5ArtworkAddresses(private val capacity: Int = 64) {
    init { require(capacity > 0) }
    private val lane = Mutex()
    private val addresses = LinkedHashMap<String, String?>(capacity, .75f, true)

    suspend fun resolve(encrypted: String, decrypt: suspend () -> String?): String? {
        if (encrypted.isEmpty()) return null
        return lane.withLock {
            if (addresses.containsKey(encrypted)) return@withLock addresses[encrypted]
            decrypt().also { address ->
                addresses[encrypted] = address
                if (addresses.size > capacity) addresses.remove(addresses.keys.first())
            }
        }
    }
}
