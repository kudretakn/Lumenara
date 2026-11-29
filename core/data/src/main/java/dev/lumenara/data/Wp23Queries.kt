package dev.lumenara.data

/** SQLite cannot apply INDEXED BY to a view. Pin the physical index inside the identical
 * active-generation selection, so API28 retains its streaming/order and candidate plans.
 * Callers supply only compile-time index names, never provider/user input.
 */
internal fun wp23Items(index: String = ""): String = if (index.isEmpty()) "wp23_active_items" else
    "(" + WP23_ITEMS_VIEW.replace("items i JOIN", "items i INDEXED BY $index CROSS JOIN") + ")"
