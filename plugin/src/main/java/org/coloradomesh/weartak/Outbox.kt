package org.coloradomesh.weartak

import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportResultCode

/**
 * Replies from WearTAK on their way to the mesh (M4).
 *
 * WearTAK hands the plugin a chat line typed in one of the plugin's conversations, addressed to
 * that conversation's uid: `MESHCORE-CH-n` for a channel, a node's marker uid for a node. The
 * outbox finds the channel or node, checks the text fits a MeshCore message, gives it to the
 * radio, and reports how it went: to WearTAK as delivery stages, and, when it went wrong, as a
 * note in the conversation, since WearTAK doesn't show delivery stages and its composer doesn't
 * know MeshCore's length limit.
 *
 * - A channel message is done once the radio takes it: MeshCore channels give no receipt.
 * - A direct message is done when the node acknowledges it, or when the radio has tried
 *   [CompanionClient][org.coloradomesh.meshcore.protocol.CompanionClient]'s full set of times
 *   without an acknowledgement (it may still have arrived).
 *
 * Chat to anything that isn't a MeshCore conversation (a TAK user's, say, which WearTAK may offer
 * every transport) is refused as UNSUPPORTED, with no note.
 *
 * Thread-safe. The radio is never called with the outbox's lock held: the radio's client calls
 * back into the outbox holding its own lock, so holding both the other way round could deadlock.
 * Stages are numbered and handed to [report] under the lock, so they arrive in order; [report]
 * must only queue them, without calling back.
 * Plain Kotlin, so it's tested without a device.
 */
class Outbox(
    private val radio: Radio,
    /** A delivery stage for WearTAK. */
    private val report: (Delivery) -> Unit,
    /** A note from the plugin in the conversation [uid], shown as if from that channel or node. */
    private val note: (uid: String, text: String) -> Unit,
    /** Whether the user lets the plugin send to the mesh (WearTAK's Network Preferences switch). */
    private val enabled: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
) {
    /** The radio, as the outbox needs it. */
    interface Radio {
        /** Whether the link is up and through start-up. */
        val ready: Boolean

        /** False when there's no link to give it to; otherwise the result comes to [onChannelResult]. */
        fun sendChannel(index: Int, text: String): Boolean

        /** The id [onDirectResult] will report it under, or null when the radio can't take it now. */
        fun sendDirect(publicKeyHex: String, text: String): Long?
    }

    /** Where a reply goes, as found from its conversation's uid. */
    sealed interface Target {
        val uid: String
        val label: String
        val maxBytes: Int

        data class Channel(override val uid: String, override val label: String, override val maxBytes: Int, val index: Int) : Target
        data class Direct(override val uid: String, override val label: String, override val maxBytes: Int, val publicKeyHex: String) : Target
    }

    /** A delivery stage of the message [messageId], which came on transport session [session]. */
    data class Delivery(
        val session: String,
        val messageId: String,
        val sequence: Long,
        val stage: Int,
        val errorCode: String? = null,
        val detail: String? = null,
    )

    /** What [send] answers WearTAK. */
    data class Answer(val code: Int, val detail: String? = null)

    private class Pending(val session: String, val messageId: String, val target: Target, val text: String) {
        var sequence = 0L

        /** Cleared when WearTAK cancels it (its deadline passed): WearTAK takes no more stages. */
        var reporting = true
    }

    private val lock = Any()
    private val channelSends = ArrayList<Pending>()
    private val directSends = HashMap<Long, Pending>()

    /** Direct messages being handed to the radio, not yet filed under their id. */
    private val handingOver = HashSet<Pending>()

    /** Direct results that came before [send] had filed their id, by id. */
    private val early = LinkedHashMap<Long, DirectOutcomeKind>()

    /** How a direct message ended, as the outbox needs it. */
    enum class DirectOutcomeKind { DELIVERED, UNCONFIRMED, REFUSED }

    /** Messages given to the radio and not yet done. */
    val pending: Int get() = synchronized(lock) { channelSends.size + directSends.size }

    /**
     * WearTAK's request to send [text] to the conversation [recipientUid]. [resolve] finds the
     * channel or node; null when the radio doesn't have it.
     */
    fun send(session: String, messageId: String, recipientUid: String?, text: String, resolve: (String) -> Target?): Answer {
        if (recipientUid == null || !recipientUid.startsWith(UID_PREFIX)) {
            return Answer(TransportResultCode.UNSUPPORTED, "Not a MeshCore conversation")
        }
        if (!enabled()) {
            note(recipientUid, "Not sent: sending to the mesh is off in WearTAK's Network Preferences.")
            return Answer(TransportResultCode.UNAVAILABLE, "Sending to the mesh is off")
        }
        if (!radio.ready) {
            note(recipientUid, "Not sent: the radio isn't connected.")
            return Answer(TransportResultCode.UNAVAILABLE, "Radio not connected")
        }
        val target = resolve(recipientUid) ?: run {
            note(recipientUid, "Not sent: the radio doesn't have this channel or contact any more.")
            return Answer(TransportResultCode.UNSUPPORTED, "Unknown MeshCore conversation")
        }
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > target.maxBytes) {
            log("reply to ${target.label}: too long ($bytes of ${target.maxBytes} bytes); not sent")
            note(target.uid, "Not sent: too long for the mesh ($bytes of ${target.maxBytes} bytes). Shorten it and send again.")
            return Answer(TransportResultCode.LIMIT_EXCEEDED, "Too long for MeshCore: $bytes of ${target.maxBytes} bytes")
        }
        val message = Pending(session, messageId, target, text)
        return when (target) {
            is Target.Channel -> {
                // Filed first: the radio may answer at once, on this thread.
                synchronized(lock) { channelSends.add(message) }
                if (radio.sendChannel(target.index, text)) {
                    log("reply to ${target.label}: given to the radio")
                    Answer(TransportResultCode.ACCEPTED)
                } else if (synchronized(lock) { channelSends.remove(message) }) {
                    note(target.uid, "Not sent: the radio isn't connected.")
                    Answer(TransportResultCode.UNAVAILABLE, "Radio not connected")
                } else {
                    // The link closed meanwhile, and linkClosed() has failed it.
                    Answer(TransportResultCode.ACCEPTED)
                }
            }
            is Target.Direct -> {
                // Noted as on its way, so a link that closes before it's filed still fails it.
                synchronized(lock) { handingOver.add(message) }
                val id = radio.sendDirect(target.publicKeyHex, text)
                val filed = synchronized(lock) {
                    if (!handingOver.remove(message)) {
                        // The link closed meanwhile: linkClosed() has failed it.
                        null
                    } else if (id == null) {
                        false
                    } else {
                        directSends[id] = message
                        // QUEUED is numbered and reported here, before any result can finish it.
                        advanceLocked(message, TransportDeliveryStage.QUEUED)
                        true
                    }
                }
                when (filed) {
                    null -> Answer(TransportResultCode.ACCEPTED)
                    false -> {
                        note(target.uid, "Not sent: the radio is busy or still starting. Try again shortly.")
                        Answer(TransportResultCode.UNAVAILABLE, "Radio busy")
                    }
                    true -> {
                        log("reply to ${target.label}: given to the radio, waiting for an acknowledgement")
                        val already = synchronized(lock) { early.remove(id) }
                        if (already != null) onDirectResult(id!!, already)
                        Answer(TransportResultCode.ACCEPTED)
                    }
                }
            }
        }
    }

    /** The radio took, or didn't take, a channel message. */
    fun onChannelResult(index: Int, text: String, accepted: Boolean) {
        val message = synchronized(lock) {
            channelSends.firstOrNull { (it.target as Target.Channel).index == index && it.text == text }
                ?.also { channelSends.remove(it) }
        } ?: return
        if (accepted) {
            advance(message, TransportDeliveryStage.CHANNEL_SUBMITTED)
            advance(message, TransportDeliveryStage.CHANNEL_DELIVERED, detail = "Sent on the channel; MeshCore channels give no receipt")
        } else {
            log("reply to ${message.target.label}: the radio didn't take it")
            fail(message, "radio_refused", "Not sent: the radio didn't take the message. Try again shortly.")
        }
    }

    /** How the direct message [id] ended. */
    fun onDirectResult(id: Long, outcome: DirectOutcomeKind) {
        val message = synchronized(lock) {
            directSends.remove(id) ?: run {
                // send() hasn't filed it yet; it picks this up when it does.
                early[id] = outcome
                while (early.size > MAX_EARLY) early.remove(early.keys.first())
                return
            }
        }
        val name = message.target.label
        when (outcome) {
            DirectOutcomeKind.DELIVERED -> {
                log("reply to $name: acknowledged")
                advance(message, TransportDeliveryStage.CHANNEL_DELIVERED, detail = "Acknowledged by $name")
            }
            DirectOutcomeKind.UNCONFIRMED -> {
                log("reply to $name: no acknowledgement")
                fail(message, "no_ack", "Not confirmed: no acknowledgement from $name. It may still have arrived.")
            }
            DirectOutcomeKind.REFUSED -> {
                log("reply to $name: the radio didn't take it")
                fail(message, "radio_refused", "Not sent: the radio didn't take the message to $name. Try again shortly.")
            }
        }
    }

    /**
     * WearTAK cancelled [messageId] (its deadline passed). The radio can't take a message back,
     * so it carries on, but WearTAK hears no more about it; a note still says if it went wrong.
     */
    fun cancel(messageId: String): Int = synchronized(lock) {
        val message = channelSends.firstOrNull { it.messageId == messageId }
            ?: directSends.values.firstOrNull { it.messageId == messageId }
            ?: return TransportResultCode.UNKNOWN_MESSAGE
        message.reporting = false
        TransportResultCode.ACCEPTED
    }

    /** The radio link closed: nothing more will be answered for the messages given to it. */
    fun linkClosed() {
        val (channels, directs) = synchronized(lock) {
            val c = channelSends.toList()
            val d = directSends.values.toList() + handingOver
            channelSends.clear()
            directSends.clear()
            handingOver.clear()
            early.clear()
            c to d
        }
        for (message in channels) fail(message, "link_lost", "Not sent: the radio disconnected.")
        for (message in directs) {
            fail(message, "link_lost", "Not confirmed: the radio disconnected before ${message.target.label} acknowledged it. It may not have been sent.")
        }
    }

    private fun fail(message: Pending, errorCode: String, noteText: String) {
        advance(message, TransportDeliveryStage.FAILED, errorCode = errorCode)
        note(message.target.uid, noteText)
    }

    private fun advance(message: Pending, stage: Int, errorCode: String? = null, detail: String? = null) {
        synchronized(lock) { advanceLocked(message, stage, errorCode, detail) }
    }

    /** Numbers the next stage and reports it, holding [lock], so stages go out in order. */
    private fun advanceLocked(message: Pending, stage: Int, errorCode: String? = null, detail: String? = null) {
        if (!message.reporting) return
        message.sequence++
        report(Delivery(message.session, message.messageId, message.sequence, stage, errorCode, detail))
    }

    companion object {
        /** Every conversation the plugin makes has a uid starting with this. */
        const val UID_PREFIX = "MESHCORE-"

        private const val MAX_EARLY = 16
    }
}
