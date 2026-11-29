package org.coloradomesh.weartak

import android.util.Log
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The plugin's transport-v1 registration with WearTAK, and the way mesh traffic reaches it.
 *
 * M3: [deliver] hands WearTAK one CoT event (a marker or a GeoChat) from the mesh. WearTAK takes it
 * in as it does CoT from a TAK server.
 *
 * M4: WearTAK hands the plugin chat typed in one of its conversations ([IPluginTransportCallbackV1.sendMessage]),
 * which goes to [outbox]; the outbox's delivery stages go back to WearTAK with [reportDelivery].
 *
 * WearTAK admits at most [TransportContract.MAX_SESSION_MESSAGES] messages per session, both ways,
 * and never frees them, so before a session fills up ([SESSION_BUDGET]) the plugin closes it and
 * registers a new one, unless replies are still waiting for their outcome (their stages belong to
 * the old session), up to a hard limit. A delivery refused for a full session is retried once on a
 * new session.
 *
 * A session belongs to the WearTAK host that issued it. If WearTAK hands the plugin a new host
 * ([attach]), the old session is forgotten and the next delivery registers with the new host.
 *
 * Call [register], [unregister] and [deliver] off WearTAK's Binder threads (the plugin service's
 * worker): they call into WearTAK and wait.
 */
class MeshTransport(
    /** Where WearTAK's chat goes, and the channel or node for a conversation uid. */
    private val outbox: Outbox,
    private val resolve: (String) -> Outbox.Target?,
    /** Runs a task on the thread that calls [register], [unregister] and [deliver]. */
    private val onWorker: (() -> Unit) -> Unit,
) {

    /** A transport session and the host that issued it. */
    private class Session(val host: IPluginTransportHostV1, val id: String)

    private val lock = Any()
    @Volatile private var host: IPluginTransportHostV1? = null
    @Volatile private var session: Session? = null

    /** Messages WearTAK has admitted on this session, both ways. */
    private val used = AtomicInteger()

    /** Delivery stages go to WearTAK off the radio's and WearTAK's threads, in order. */
    private val reports = Executors.newSingleThreadExecutor()

    val hasHost: Boolean get() = host != null

    fun attach(host: IPluginTransportHostV1?) {
        synchronized(lock) {
            if (host?.asBinder() !== this.host?.asBinder()) {
                // A session from the previous host means nothing to this one.
                if (session != null) Log.i(TAG, "WearTAK's transport host changed; forgetting the old session")
                session = null
            }
            this.host = host
        }
    }

    fun register() {
        val host = host ?: run {
            Log.i(TAG, "transport-v1 not offered by this WearTAK")
            return
        }
        val capabilities = TransportCapabilitiesParcel(
            version = TransportContract.VERSION,
            // Chat goes out to the mesh; nothing else goes over LoRa, so WearTAK offers nothing else.
            outboundPayloadKinds = listOf(TransportPayloadKind.CHAT_UTF8),
            // Mesh traffic comes in as CoT: node markers, and chat as GeoChat built by WearTakChat.
            inboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
            // One channel carries every mesh channel and node: each is its own conversation in
            // WearTAK, keyed by the sender's uid (see WearTakChat). WearTAK uses the first channel.
            channelIds = listOf(CHANNEL_ID),
            // One limit covers both directions, and a CoT event is a few hundred bytes to a couple
            // of kilobytes. Outgoing chat is held to what a MeshCore message fits by the outbox.
            maxPayloadBytes = MAX_PAYLOAD_BYTES,
            maxPendingMessages = 8,
            // WearTAK refuses incoming messages from a transport that isn't available. The plugin
            // only has traffic while its radio link is up.
            runtimeAvailable = true,
            // A direct message's acknowledgement comes from the node's radio: a device receipt.
            // MeshCore has no receipt from the person, so CHANNEL_DELIVERED is the last stage.
            deviceReceipts = true,
            recipientReceipts = false,
        )
        val result = try {
            host.registerTransport(capabilities, callback)
        } catch (e: Exception) {
            Log.w(TAG, "registerTransport failed", e)
            return
        }
        val id = result.sessionId.takeIf { result.code == TransportResultCode.ACCEPTED }
        val kept = synchronized(lock) {
            // The host changed while this registration was under way: don't pair its session
            // with the new host.
            if (this.host !== host) {
                false
            } else {
                session = id?.let { Session(host, it) }
                used.set(0)
                true
            }
        }
        if (!kept) {
            Log.i(TAG, "registerTransport answered by a host no longer current; not kept")
            if (id != null) runCatching { host.unregisterTransport(id) }
            return
        }
        Log.i(TAG, "registerTransport: code ${result.code}, session ${result.sessionId}, ${result.detail ?: "no detail"}")
    }

    fun unregister() {
        val current = synchronized(lock) { session.also { session = null } } ?: return
        try {
            val result = current.host.unregisterTransport(current.id)
            Log.i(TAG, "unregisterTransport: code ${result?.code}")
        } catch (e: Exception) {
            Log.w(TAG, "unregisterTransport failed", e)
        }
    }

    /**
     * Hands WearTAK one CoT event from the mesh. Returns WearTAK's result code, or null when there
     * is no transport to hand it to.
     */
    fun deliver(item: MeshFeed.Item): Int? {
        val host = host ?: run {
            Log.d(TAG, "no transport host; ${item.messageId} not delivered")
            return null
        }
        val current = session
        when {
            current == null -> renew("no session")
            current.host !== host -> renew("session from another host")
            else -> renewIfFull()
        }
        var code = receive(host, item) ?: return null
        if (code == TransportResultCode.LIMIT_EXCEEDED || code == TransportResultCode.INACTIVE_SESSION) {
            // Full after all (WearTAK counts what it admitted before a restart of ours, say), or
            // a session WearTAK has closed: once more on a new one.
            renew(if (code == TransportResultCode.LIMIT_EXCEEDED) "session full" else "session inactive")
            code = receive(host, item) ?: return null
        }
        when (code) {
            TransportResultCode.ACCEPTED -> used.incrementAndGet()
            // A chat line already given to WearTAK, sent again: fine.
            TransportResultCode.DUPLICATE -> Unit
            else -> Log.w(TAG, "WearTAK refused ${item.messageId}: code $code")
        }
        return code
    }

    private fun receive(host: IPluginTransportHostV1, item: MeshFeed.Item): Int? {
        val id = session?.takeIf { it.host === host }?.id ?: return null
        val message = TransportMessageParcel(
            messageId = item.messageId,
            payloadKind = TransportPayloadKind.COT_XML_UTF8,
            payload = item.xml.toByteArray(Charsets.UTF_8),
            senderUid = item.senderUid,
            senderCallsign = item.senderCallsign?.takeIf { it.toByteArray(Charsets.UTF_8).size <= TransportContract.MAX_ID_BYTES },
            sentAtEpochMillis = System.currentTimeMillis(),
        )
        return try {
            val result = host.receiveMessage(id, CHANNEL_ID, message)
            if (result.code != TransportResultCode.ACCEPTED && result.code != TransportResultCode.DUPLICATE) {
                Log.d(TAG, "receiveMessage ${item.messageId}: code ${result.code}, ${result.detail ?: "no detail"}")
            }
            result.code
        } catch (e: Exception) {
            Log.w(TAG, "receiveMessage failed", e)
            null
        }
    }

    /**
     * Registers a new session once this one is nearly full. Replies waiting for an outcome report
     * on this session, so it's kept while there's room, and stages already queued for WearTAK go
     * first. On the worker.
     */
    private fun renewIfFull() {
        if (session == null || used.get() < SESSION_BUDGET) return
        if (outbox.pending > 0 && used.get() < HARD_BUDGET) return
        flushReports()
        renew("session nearly full")
    }

    /** Waits briefly for the delivery stages already queued to reach WearTAK. */
    private fun flushReports() {
        try {
            reports.submit {}.get(FLUSH_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.d(TAG, "delivery stages not all reported before renewal ($e)")
        }
    }

    /**
     * Checks for renewal on the worker. Outgoing chat fills the session too, so this follows each
     * reply and each reply's last stage: a conversation with no incoming traffic must not fill the
     * session until WearTAK refuses replies before the plugin hears of them.
     */
    private fun checkRenewal() {
        if (used.get() >= SESSION_BUDGET) onWorker { renewIfFull() }
    }

    /** Closes the current session, if any, and registers a new one with WearTAK. */
    private fun renew(why: String) {
        Log.i(TAG, "new transport session ($why, ${used.get()} used)")
        unregister()
        register()
    }

    /** Hands WearTAK one delivery stage of a reply, in order, off the calling thread. */
    fun reportDelivery(delivery: Outbox.Delivery) {
        try {
            reports.execute { sendReport(delivery) }
        } catch (e: RejectedExecutionException) {
            Log.d(TAG, "transport closed; stage ${delivery.stage} of ${delivery.messageId} not reported")
        }
    }

    private fun sendReport(delivery: Outbox.Delivery) {
        // Stages belong to the session the reply came on: after a renewal WearTAK takes no more.
        val current = session?.takeIf { it.id == delivery.session } ?: run {
            Log.d(TAG, "stage ${delivery.stage} of ${delivery.messageId}: its session has ended; not reported")
            return
        }
        val parcel = TransportDeliveryParcel(
            messageId = delivery.messageId,
            channelId = CHANNEL_ID,
            sequence = delivery.sequence,
            stage = delivery.stage,
            errorCode = delivery.errorCode,
            detail = delivery.detail?.let { clip(it, TransportContract.MAX_DETAIL_BYTES) },
        )
        try {
            val result = current.host.reportDelivery(current.id, parcel)
            if (result.code != TransportResultCode.ACCEPTED) {
                Log.d(TAG, "reportDelivery ${delivery.messageId} stage ${delivery.stage}: code ${result.code}, ${result.detail ?: "no detail"}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "reportDelivery failed", e)
        }
        // A last stage may have been what kept a full session open.
        if (delivery.stage >= TransportDeliveryStage.CHANNEL_DELIVERED) checkRenewal()
    }

    /** Stops reporting; for when the plugin service ends. */
    fun close() {
        reports.shutdown()
    }

    private val callback = object : IPluginTransportCallbackV1.Stub() {
        // WearTAK admitted this message on its session before calling, whatever the answer.
        override fun sendMessage(request: TransportSendRequestParcel): TransportResultParcel {
            used.incrementAndGet()
            // Afterwards, so a renewal can't close the session under a reply being taken.
            try {
                return take(request)
            } finally {
                checkRenewal()
            }
        }

        private fun take(request: TransportSendRequestParcel): TransportResultParcel {
            val message = request.message
            if (session?.id != request.sessionId) {
                return TransportResultParcel(TransportResultCode.INACTIVE_SESSION, request.sessionId, "Not the current session")
            }
            if (message.payloadKind != TransportPayloadKind.CHAT_UTF8) {
                return TransportResultParcel(TransportResultCode.UNSUPPORTED, request.sessionId, "Only chat goes to the mesh")
            }
            val text = message.payload.toString(Charsets.UTF_8).trim()
            if (text.isEmpty()) {
                return TransportResultParcel(TransportResultCode.INVALID_REQUEST, request.sessionId, "Empty message")
            }
            val answer = outbox.send(request.sessionId, message.messageId, message.recipientUid, text, resolve)
            Log.i(TAG, "WearTAK chat ${message.messageId} to ${message.recipientUid}: code ${answer.code}${answer.detail?.let { ", $it" } ?: ""}")
            return TransportResultParcel(answer.code, request.sessionId, answer.detail)
        }

        override fun cancelMessage(sessionId: String, messageId: String) =
            TransportResultParcel(outbox.cancel(messageId), sessionId)

        override fun onSessionClosed(sessionId: String, reason: Int) {
            Log.i(TAG, "transport session $sessionId closed by WearTAK, reason $reason")
            synchronized(lock) { if (session?.id == sessionId) session = null }
        }
    }

    companion object {
        private const val TAG = MeshCorePluginService.TAG
        const val CHANNEL_ID = "meshcore"

        /** Room for a marker or a GeoChat event, well within WearTAK's 48 KB. */
        const val MAX_PAYLOAD_BYTES = 8 * 1024

        /** A new session before WearTAK's per-session limit, leaving room for outgoing chat. */
        const val SESSION_BUDGET = TransportContract.MAX_SESSION_MESSAGES - 32

        private const val FLUSH_WAIT_MS = 2_000L

        /** Past this a new session is registered even with replies waiting for their outcome. */
        const val HARD_BUDGET = TransportContract.MAX_SESSION_MESSAGES - 8

        /** [text] cut to at most [max] UTF-8 bytes, on a character boundary. */
        internal fun clip(text: String, max: Int): String {
            if (text.toByteArray(Charsets.UTF_8).size <= max) return text
            var end = text.length
            while (end > 0 && text.substring(0, end).toByteArray(Charsets.UTF_8).size > max) end--
            if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
            return text.substring(0, end)
        }
    }
}
