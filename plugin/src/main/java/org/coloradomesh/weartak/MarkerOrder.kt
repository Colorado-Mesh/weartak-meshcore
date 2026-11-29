package org.coloradomesh.weartak

/**
 * Keeps a marker from reaching WearTAK after a newer removal of it.
 *
 * Markers go to WearTAK directly, each in its own job on the service's worker, while removals
 * go through the chat queue, which any job drains. So a removal queued after a marker can be
 * delivered first, by an earlier job's drain, and the marker would then put a cancelled MECP
 * spot back on the map until it went stale. Every item is stamped in the order the feed made
 * it; a marker older than the latest removal of its uid isn't delivered. A newer marker for
 * that uid is, since it replaces the removal anyway.
 *
 * Not thread-safe: MeshTraffic uses it under its queue lock. Plain Kotlin, so it's tested
 * without a device.
 */
class MarkerOrder(private val max: Int = MAX_REMEMBERED) {
    private var last = 0L

    /** The latest removal of each uid not yet replaced by a newer marker, oldest first. */
    private val removed = LinkedHashMap<String, Long>()

    /** [item] with its place in the order. A newer marker forgets its uid's removal. */
    fun stamp(item: MeshFeed.Item): MeshFeed.Item {
        val stamped = item.copy(order = ++last)
        when {
            stamped.delete -> {
                removed.remove(stamped.senderUid)
                removed[stamped.senderUid] = stamped.order
                if (removed.size > max) removed.remove(removed.keys.first())
            }
            !stamped.keep -> removed.remove(stamped.senderUid)
        }
        return stamped
    }

    /** Whether [item] was made before the latest removal of its uid, so it must not be sent. */
    fun superseded(item: MeshFeed.Item): Boolean = (removed[item.senderUid] ?: 0L) > item.order

    companion object {
        /** Removals remembered; past this the oldest is forgotten (its marker long since sent). */
        const val MAX_REMEMBERED = 500
    }
}
