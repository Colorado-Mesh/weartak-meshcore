package org.coloradomesh.weartak

import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportResultCode
import org.coloradomesh.weartak.Outbox.DirectOutcomeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxTest {
    private class FakeRadio : Outbox.Radio {
        override var ready = true
        var linked = true
        var directId: Long? = 1L
        val channelSent = ArrayList<Pair<Int, String>>()
        val directSent = ArrayList<Pair<String, String>>()

        /** Run inside sendChannel, as the radio's client may answer at once. */
        var onChannel: ((Int, String) -> Unit)? = null

        override fun sendChannel(index: Int, text: String): Boolean {
            if (!linked) return false
            channelSent.add(index to text)
            onChannel?.invoke(index, text)
            return true
        }

        /** Run inside sendDirect, before the id is returned. */
        var onDirect: (() -> Unit)? = null

        override fun sendDirect(publicKeyHex: String, text: String): Long? {
            directSent.add(publicKeyHex to text)
            onDirect?.invoke()
            return directId
        }
    }

    private val radio = FakeRadio()
    private val reports = ArrayList<Outbox.Delivery>()
    private val notes = ArrayList<Pair<String, String>>()
    private var enabled = true
    private val outbox = Outbox(radio, report = { reports.add(it) }, note = { uid, text -> notes.add(uid to text) }, enabled = { enabled })

    private val channel = Outbox.Target.Channel("MESHCORE-CH-0", "#Public", maxBytes = 20, index = 0)
    private val node = Outbox.Target.Direct("MESHCORE-00000000000000aa", "Alice", maxBytes = 160, publicKeyHex = "aa".repeat(32))
    private val targets = mapOf(channel.uid to channel, node.uid to node)
    private fun send(id: String, uid: String?, text: String) = outbox.send("s1", id, uid, text) { targets[it] }

    @Test
    fun aChannelReplyIsDoneOnceTheRadioTakesIt() {
        assertEquals(TransportResultCode.ACCEPTED, send("m1", channel.uid, "hello").code)
        assertEquals(listOf(0 to "hello"), radio.channelSent)
        assertEquals(1, outbox.pending)
        outbox.onChannelResult(0, "hello", accepted = true)
        assertEquals(listOf(TransportDeliveryStage.CHANNEL_SUBMITTED, TransportDeliveryStage.CHANNEL_DELIVERED), reports.map { it.stage })
        assertEquals(listOf(1L, 2L), reports.map { it.sequence })
        assertTrue(reports.all { it.session == "s1" && it.messageId == "m1" })
        assertEquals(0, outbox.pending)
        assertTrue(notes.isEmpty())
    }

    @Test
    fun aRadioThatAnswersAtOnceIsHandled() {
        radio.onChannel = { index, text -> outbox.onChannelResult(index, text, accepted = false) }
        assertEquals(TransportResultCode.ACCEPTED, send("m1", channel.uid, "hello").code)
        assertEquals(TransportDeliveryStage.FAILED, reports.single().stage)
        assertEquals("radio_refused", reports.single().errorCode)
        assertEquals(channel.uid, notes.single().first)
    }

    @Test
    fun aDirectReplyIsDoneWhenAcknowledged() {
        assertEquals(TransportResultCode.ACCEPTED, send("m1", node.uid, "hi Alice").code)
        assertEquals(listOf(node.publicKeyHex to "hi Alice"), radio.directSent)
        outbox.onDirectResult(1L, DirectOutcomeKind.DELIVERED)
        assertEquals(listOf(TransportDeliveryStage.QUEUED, TransportDeliveryStage.CHANNEL_DELIVERED), reports.map { it.stage })
        assertTrue(notes.isEmpty())
    }

    @Test
    fun anUnacknowledgedDirectReplyFailsWithANote() {
        send("m1", node.uid, "hi Alice")
        outbox.onDirectResult(1L, DirectOutcomeKind.UNCONFIRMED)
        assertEquals("no_ack", reports.last().errorCode)
        assertTrue(notes.single().second.startsWith("Not confirmed"))
    }

    @Test
    fun aDirectResultBeforeTheIdIsFiledStillCounts() {
        // The radio's answer can beat send() to filing the id.
        outbox.onDirectResult(1L, DirectOutcomeKind.DELIVERED)
        send("m1", node.uid, "hi Alice")
        assertEquals(TransportDeliveryStage.CHANNEL_DELIVERED, reports.last().stage)
        assertEquals(0, outbox.pending)
    }

    @Test
    fun tooLongIsRefusedWithANoteSayingHowLong() {
        val answer = send("m1", channel.uid, "x".repeat(25))
        assertEquals(TransportResultCode.LIMIT_EXCEEDED, answer.code)
        assertTrue(radio.channelSent.isEmpty())
        assertEquals("Not sent: too long for the mesh (25 of 20 bytes). Shorten it and send again.", notes.single().second)
    }

    @Test
    fun theLimitCountsBytesNotCharacters() {
        // Seven "é" are 14 bytes, ten "🙂" are 40.
        assertEquals(TransportResultCode.ACCEPTED, send("m1", channel.uid, "ééééééé").code)
        assertEquals(TransportResultCode.LIMIT_EXCEEDED, send("m2", channel.uid, "🙂".repeat(10)).code)
    }

    @Test
    fun chatThatIsNotAMeshConversationIsRefusedQuietly() {
        assertEquals(TransportResultCode.UNSUPPORTED, send("m1", "ANDROID-1234", "hi").code)
        assertEquals(TransportResultCode.UNSUPPORTED, send("m2", null, "hi").code)
        assertTrue(notes.isEmpty())
        assertTrue(radio.channelSent.isEmpty())
    }

    @Test
    fun noRadioMeansNotSentAndANote() {
        radio.ready = false
        assertEquals(TransportResultCode.UNAVAILABLE, send("m1", channel.uid, "hello").code)
        assertEquals("Not sent: the radio isn't connected.", notes.single().second)
    }

    @Test
    fun aBusyRadioRefusesADirectReply() {
        radio.directId = null
        assertEquals(TransportResultCode.UNAVAILABLE, send("m1", node.uid, "hi").code)
        assertEquals(0, outbox.pending)
        assertTrue(notes.single().second.contains("busy"))
    }

    @Test
    fun sendingOffRefusesWithANote() {
        enabled = false
        assertEquals(TransportResultCode.UNAVAILABLE, send("m1", channel.uid, "hello").code)
        assertTrue(notes.single().second.contains("off"))
    }

    @Test
    fun aConversationTheRadioNoLongerHasIsRefused() {
        assertEquals(TransportResultCode.UNSUPPORTED, send("m1", "MESHCORE-CH-5", "hello").code)
        assertEquals("MESHCORE-CH-5", notes.single().first)
    }

    @Test
    fun aLostLinkFailsWhatWasWaiting() {
        send("m1", channel.uid, "hello")
        send("m2", node.uid, "hi")
        outbox.linkClosed()
        assertEquals(0, outbox.pending)
        assertEquals(setOf("m1", "m2"), reports.filter { it.stage == TransportDeliveryStage.FAILED }.map { it.messageId }.toSet())
        assertEquals(2, notes.size)
        // A late answer from the old link finds nothing.
        outbox.onChannelResult(0, "hello", accepted = true)
        assertEquals(1, reports.count { it.messageId == "m1" })
    }

    @Test
    fun aCancelledReplyIsNoLongerReportedButStillNoted() {
        send("m1", node.uid, "hi")
        assertEquals(TransportResultCode.ACCEPTED, outbox.cancel("m1"))
        outbox.onDirectResult(1L, DirectOutcomeKind.UNCONFIRMED)
        assertEquals(listOf(TransportDeliveryStage.QUEUED), reports.map { it.stage })
        assertEquals(1, notes.size)
        assertEquals(TransportResultCode.UNKNOWN_MESSAGE, outbox.cancel("nope"))
    }

    @Test
    fun channelResultsMatchTheirOwnMessage() {
        send("m1", channel.uid, "one")
        send("m2", channel.uid, "two")
        outbox.onChannelResult(0, "two", accepted = true)
        assertEquals(setOf("m2"), reports.map { it.messageId }.toSet())
        assertEquals(1, outbox.pending)
    }

    @Test
    fun aDirectSendCaughtByTheLinkClosingStillFails() {
        // The link closes while the radio is being handed the message, before its id is filed.
        radio.onDirect = { outbox.linkClosed() }
        assertEquals(TransportResultCode.ACCEPTED, send("m1", node.uid, "hi").code)
        assertEquals(0, outbox.pending)
        assertEquals(listOf(TransportDeliveryStage.FAILED), reports.map { it.stage })
        assertEquals("link_lost", reports.single().errorCode)
        assertEquals(1, notes.size)
    }

    @Test
    fun aChannelSendCaughtByTheLinkClosingIsNotedOnce() {
        radio.onChannel = { _, _ -> outbox.linkClosed(); radio.linked = false }
        send("m1", channel.uid, "hello")
        assertEquals(1, notes.size)
        assertEquals(0, outbox.pending)
    }

    @Test
    fun queuedAlwaysComesFirst() {
        outbox.onDirectResult(1L, DirectOutcomeKind.UNCONFIRMED)
        send("m1", node.uid, "hi")
        assertEquals(listOf(TransportDeliveryStage.QUEUED, TransportDeliveryStage.FAILED), reports.map { it.stage })
        assertEquals(listOf(1L, 2L), reports.map { it.sequence })
    }
}
