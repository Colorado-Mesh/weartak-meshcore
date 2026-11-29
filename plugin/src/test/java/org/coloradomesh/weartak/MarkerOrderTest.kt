package org.coloradomesh.weartak

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkerOrderTest {
    private fun marker(uid: String) = MeshFeed.Item("$uid.1", uid, "Alice", "<event/>")
    private fun removal(uid: String) = MeshFeed.Item("$uid-delete-1", uid, null, "<event/>", keep = true, delete = true)

    @Test
    fun aMarkerMadeBeforeItsRemovalIsNotSent() {
        val order = MarkerOrder()
        val old = order.stamp(marker("MECP-1"))
        order.stamp(removal("MECP-1"))
        assertTrue(order.superseded(old))
    }

    @Test
    fun aNewerMarkerIsSentAndSoIsAnOlderOneOnceReplaced() {
        val order = MarkerOrder()
        val old = order.stamp(marker("MECP-1"))
        val gone = order.stamp(removal("MECP-1"))
        val replacement = order.stamp(marker("MECP-1"))
        assertFalse(order.superseded(replacement))
        // The replacement follows it anyway, so the older marker does no harm.
        assertFalse(order.superseded(old))
        assertFalse(order.superseded(gone))
    }

    @Test
    fun otherUidsAreUnaffected() {
        val order = MarkerOrder()
        val other = order.stamp(marker("MECP-2"))
        order.stamp(removal("MECP-1"))
        assertFalse(order.superseded(other))
    }

    @Test
    fun theOldestRemovalIsForgottenPastTheLimit() {
        val order = MarkerOrder(max = 2)
        val first = order.stamp(marker("MECP-1"))
        order.stamp(removal("MECP-1"))
        order.stamp(removal("MECP-2"))
        order.stamp(removal("MECP-3"))
        assertFalse(order.superseded(first))
    }
}
