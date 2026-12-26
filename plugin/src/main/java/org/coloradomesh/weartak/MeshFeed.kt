package org.coloradomesh.weartak

import org.coloradomesh.meshcore.protocol.Channel
import org.coloradomesh.meshcore.protocol.ChannelMessage
import org.coloradomesh.meshcore.protocol.Contact
import org.coloradomesh.meshcore.protocol.DirectMessage
import org.coloradomesh.meshcore.protocol.Mecp
import org.coloradomesh.meshcore.protocol.SelfInfo
import org.coloradomesh.meshcore.tak.ChatSpec
import org.coloradomesh.meshcore.tak.ClientIdentity
import org.coloradomesh.meshcore.tak.CotEvents
import org.coloradomesh.meshcore.tak.MarkerSpec
import org.coloradomesh.meshcore.tak.MeshPicture
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Turns what the radio reports into CoT for WearTAK (M3): node markers, and channel and direct
 * messages as GeoChat. The mapping is MeshPicture's, shared with the bridge, so nodes and
 * channels have the same uids and names in WearTAK as in ATAK.
 *
 * What it produces goes to [send], one [Item] at a time; the plugin service hands each to the
 * transport. Plain Kotlin, so it's tested without a device. Thread-safe: the radio's events come
 * on the link's thread, the user's callsign on a Binder thread, refreshes on the main thread.
 *
 * Shaped for a watch:
 * - Only nodes with a real position, heard in the last [MAX_AGE] and at most [MAX_MARKERS] of
 *   them, newest first. (MeshPicture also places channels and position-less companions at 0,0
 *   so ATAK can list them as contacts; on WearTAK's map they'd sit off Africa.)
 * - Markers stay [MARKER_STALE] and are sent again every [REFRESH] (see [refreshMarkers]), and
 *   one is sent at once when its node changes. WearTAK admits a limited number of messages per
 *   transport session, so the plugin sends no more than it needs to.
 * - Chat is addressed to the user's callsign ([WearTakChat]), so it waits until WearTAK has
 *   said what that is. The radio deletes a message once it's collected, so waiting messages are
 *   kept through a lost link (up to [MAX_HELD], the oldest dropped through [log]); once sent,
 *   the plugin service queues them until WearTAK takes them ([ChatQueue]).
 *
 * MECP (emergency) messages are handled as the bridge handles them, through the same
 * MeshPicture: shown decoded in the chat, with the code line below; a message with a position
 * becomes a marker, always on the map and outside [MAX_MARKERS]; a beacon (B01) is one marker per
 * sender, ended by B03; D04 takes off the map the sender's latest message sent before it, by
 * their clock, so a D04 heard late never clears a newer emergency. A cancel (B03, D04)
 * is acted on only from a direct message: a channel shows only a name, which anyone can use, so
 * a cancel there just adds a note to the marker. With [alarm] on, a real MAYDAY (severity 0, not
 * a drill) also raises WearTAK's emergency alert, cancelled by the sender's B03 or D04.
 */
class MeshFeed(
    private val send: (Item) -> Unit,
    private val clock: () -> Instant = Instant::now,
    private val log: (String) -> Unit = {},
) {
    /**
     * Where conversation titles are kept beyond the plugin's process, so a note can still go in a
     * conversation WearTAK made before a restart. Set once, before any traffic.
     */
    interface Names {
        fun get(uid: String): String?
        fun put(uid: String, callsign: String)
    }

    @Volatile var names: Names? = null

    /**
     * One CoT event for WearTAK, with the identity the transport reports it under. [keep] for one
     * that must not be lost (a message, an emergency alert or its cancel, a marker's removal); a
     * marker is sent again at the next refresh anyway.
     */
    data class Item(
        val messageId: String,
        val senderUid: String,
        val senderCallsign: String?,
        val xml: String,
        val keep: Boolean = false,
        /** Takes the marker [senderUid] off WearTAK's map; a newer marker with that uid supersedes it. */
        val delete: Boolean = false,
        /** The emergency alert this item raises, if it raises one. */
        val alertUid: String? = null,
        /** The emergency alert this item cancels: a copy of that alert still queued isn't sent. */
        val cancels: String? = null,
        /** Where the item comes in the order the feed made them; set by [MarkerOrder]. */
        val order: Long = 0,
    )

    /** Whether a MAYDAY raises WearTAK's emergency alert. Off by default, as in the bridge. */
    @Volatile var alarm: Boolean = false

    private val picture = MeshPicture(APP_NAME).apply { maxAgeSeconds = MAX_AGE.seconds }
    private var callsign: String? = null
    private var ready = false

    /** When each node's marker was last advertised, by marker uid, to put the newest first. */
    private val lastAdvert = HashMap<String, Long>()

    /** Messages that came before the user's callsign was known, oldest first. */
    private val held = ArrayDeque<Any>()

    /**
     * The conversations given to WearTAK, by uid, with the callsign each was titled with, so the
     * plugin can post a note in one (M4) even while the radio is away. Kept through [reset], and
     * in [names] beyond the process.
     */
    private val conversations = LinkedHashMap<String, String>()

    /** For notes' message ids, unique within a millisecond. */
    private var noteSequence = 0

    /** MECP markers sent to WearTAK, so one gone from the picture can be taken off its map. */
    private val mecpOnMap = HashSet<String>()

    /**
     * Emergency alerts raised in WearTAK, by the alert's uid, so each is raised once while it
     * lasts and can be cancelled. In the order raised, so a sender's latest is the last of theirs.
     * An entry past [ALERT_STALE] no longer stops the same MAYDAY raising the alert again, but is
     * kept (up to [MAX_ALERTS]) for a cancel: the alert may still be queued, not yet in WearTAK.
     */
    private val alerts = LinkedHashMap<String, Raised>()

    private class Raised(val place: MeshPicture.MecpPlace, val at: Instant)

    @Synchronized
    fun setCallsign(value: String) {
        val known = value.trim().takeIf { it.isNotEmpty() } ?: return
        callsign = known
        while (held.isNotEmpty()) deliver(held.removeFirst())
    }

    @Synchronized
    fun onSelf(info: SelfInfo) = picture.setSelf(info)

    @Synchronized
    fun onContact(contact: Contact) {
        picture.putContact(contact)
        lastAdvert[picture.markerUid(contact)] = contact.lastAdvert
        if (!ready) return
        val uid = picture.markerUid(contact)
        visibleMarkers().firstOrNull { it.uid == uid }?.let(::sendMarker)
    }

    @Synchronized
    fun onChannels(channels: List<Channel>) = picture.setChannels(channels)

    /** Start-up is through: put the nodes on the map. */
    @Synchronized
    fun onReady() {
        ready = true
        refreshMarkersLocked()
    }

    @Synchronized
    fun onChannelMessage(message: ChannelMessage) {
        val mecp = Mecp.find(message.text)
        deliverOrHold(if (mecp == null) message else message.copy(text = mecpText(mecp)))
        if (mecp != null) {
            // The channel's name; the user's callsign isn't needed for that.
            val channel = picture.chatLine(message, ClientIdentity(USER_UID, ""))?.senderCallsign ?: "a channel"
            val sender = MeshPicture.MecpSender(mecp.sender ?: "an unnamed sender")
            onMecp(sender, "on $channel", mecp.message, verified = false, sentAt = message.timestamp)
        }
    }

    @Synchronized
    fun onDirectMessage(message: DirectMessage) {
        val mecp = Mecp.find(message.text)
        deliverOrHold(if (mecp == null) message else message.copy(text = mecpText(mecp)))
        if (mecp != null) {
            val contact = picture.contactFor(message)
            val name = contact?.let { picture.displayName(it) } ?: message.senderPrefixHex.take(8)
            // A direct message comes from a known key, so its sender is who it says (and told apart
            // from others of that name), and an alert for a MAYDAY without a position can go where
            // the contact last advertised.
            val sender = MeshPicture.MecpSender(name, contact?.publicKeyHex)
            val advertised = contact?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }?.let { it.latitude to it.longitude }
            onMecp(sender, "in a direct message", mecp.message, verified = contact != null, sentAt = message.timestamp, advertised = advertised)
        }
    }

    /**
     * The channel or node a reply in the conversation [uid] goes to, or null when the radio
     * doesn't have it (M4).
     */
    @Synchronized
    fun target(uid: String): Outbox.Target? {
        picture.channelFor(room = "", roomId = uid)?.let { channel ->
            val label = conversations[uid] ?: channel.name
            return Outbox.Target.Channel(uid, label, picture.maxTextBytes(), channel.index)
        }
        val node = picture.companionFor(uid) ?: return null
        return Outbox.Target.Direct(uid, picture.displayName(node), picture.maxDirectTextBytes(), node.publicKeyHex)
    }

    /**
     * Posts [text] in the conversation [uid] as if from its channel or node: how the plugin says a
     * reply wasn't sent (M4). Nothing when WearTAK hasn't been given that conversation.
     */
    @Synchronized
    fun note(uid: String, text: String) {
        val callsign = conversations[uid] ?: names?.get(uid) ?: run {
            log("no title known for conversation $uid; note not posted: $text")
            return
        }
        val now = clock()
        val id = "note-${now.toEpochMilli()}-${++noteSequence}"
        deliverOrHold(ChatSpec(room = callsign, senderUid = uid, senderCallsign = callsign, text = text, messageId = id, sentAt = now))
    }

    /** Sends every marker again, before the last ones go stale. Called every [REFRESH]. */
    @Synchronized
    fun refreshMarkers() {
        if (ready) refreshMarkersLocked()
    }

    /**
     * The link ended or the plugin stopped: forget the radio's picture until it's read again.
     * Messages waiting for the callsign are kept: the radio no longer has them.
     */
    @Synchronized
    fun reset() {
        ready = false
        picture.clear()
        lastAdvert.clear()
        // MeshPicture forgets its MECP markers too; WearTAK keeps them until they go stale.
        // Alerts stay listed, so a cancel heard later still reaches them.
        mecpOnMap.clear()
    }

    private fun refreshMarkersLocked() {
        for (marker in visibleMarkers()) sendMarker(marker)
        removeGoneMecpMarkers()
    }

    /**
     * The markers worth a watch's map: every MECP marker, then real positions, newest adverts
     * first, at most [MAX_MARKERS] of those.
     */
    private fun visibleMarkers(): List<MarkerSpec> {
        val all = picture.markers(clock().epochSecond)
        val mecp = all.filter { it.uid.startsWith(MECP_PREFIX) }
        val nodes = all
            .filterNot { it.uid.startsWith(MECP_PREFIX) }
            .filter { it.latitude != 0.0 || it.longitude != 0.0 }
            .sortedByDescending { lastAdvert[it.uid] ?: 0L }
            .take(MAX_MARKERS)
        return mecp + nodes
    }

    private fun sendMarker(marker: MarkerSpec) {
        val now = clock()
        // An MECP marker already lasts as long as its message does; a node's is refreshed.
        val mecp = marker.uid.startsWith(MECP_PREFIX)
        val xml = CotEvents.marker(if (mecp) marker else marker.copy(staleAfter = MARKER_STALE), now)
        send(Item("${marker.uid}.${now.toEpochMilli()}", marker.uid, marker.callsign, mapSafe(xml)))
        if (mecp) mecpOnMap.add(marker.uid)
    }

    // --- MECP ------------------------------------------------------------------------------

    /**
     * [sender] carries the sender's public key when a direct message shows it, so markers and
     * alerts of two contacts with one name stay apart ([MeshPicture.mecpSenderId]). [sentAt] is
     * when they sent it, by their clock. [advertised] is the sender's own advertised position,
     * given only when a direct message shows who sent it; a channel's name could be anyone's, so
     * its position isn't borrowed.
     */
    private fun onMecp(
        sender: MeshPicture.MecpSender,
        where: String,
        message: Mecp.Message,
        verified: Boolean,
        sentAt: Long,
        advertised: Pair<Double, Double>? = null,
    ) {
        val name = sender.name
        log("MECP from $name $where: ${Mecp.describe(message)}")
        val now = clock()
        val id = picture.mecpSenderId(sender)
        // The identities this sender's cancels reach: their own, and their name's when they're the
        // only contact with it (a beacon they posted on a channel).
        val ids = picture.mecpSenderIds(sender)
        val beaconOff = BEACON_OFF in message.codes
        if (beaconOff || FORGET in message.codes) {
            if (!verified) {
                val at = CLOCK.format(now)
                val note = "$at UTC: \"${Mecp.describe(message)}\" sent $where under this name, which a channel does not verify; not acted on"
                picture.noteOnMecp(sender, note, beaconFirst = beaconOff)?.let { sendMecpMarker(it.uid) }
                log("MECP: a cancel from \"$name\" $where is not acted on, since a channel can't show who sent it")
                return
            }
            if (beaconOff) {
                for (ended in picture.endBeacon(sender, where, message, now.epochSecond, sentAt)) sendMecpMarker(ended.uid)
                for ((uid, raised) in alerts.entries.toList()) if (reaches(raised, ids, sentAt, now)) cancelAlert(uid)
            } else {
                retract(sender, message, ids, sentAt, now)
            }
            return
        }
        if (picture.isLateBeacon(sender, message, sentAt, now.epochSecond)) {
            // A copy of a beacon sent before the sender's "I am OK": it must not bring it back.
            log("MECP: a beacon from \"$name\" $where was sent before their cancel or their latest beacon; ignored")
            return
        }
        val place = picture.putMecp(sender, where, message, now.epochSecond, sentAt)
        if (place != null) {
            sendMecpMarker(place.uid)
            // At the marker limit, the least serious marker goes.
            removeGoneMecpMarkers()
        }
        if (message.severity != 0 || message.isDrill || !alarm) return
        // A MAYDAY without a position has no marker, but still raises the alert: at the sender's
        // advertised position when a direct message shows who they are.
        val alertPlace = place ?: advertised?.let { (lat, lon) ->
            MeshPicture.MecpPlace(
                "${MECP_PREFIX}NOPOS-${digest("$id|${message.raw}")}", name, lat, lon, id, sender.publicKeyHex,
                sentAt = sentAt, ahead = picture.isMecpTimeAhead(sentAt, now.epochSecond),
            )
        }
        if (alertPlace != null) {
            raiseAlert(alertPlace)
        } else {
            log("MECP: the MAYDAY from \"$name\" $where has no position to put WearTAK's alert at; it shows in the chat only")
        }
    }

    /**
     * "Ignore previous, sent in error" (D04) from [sender], sent at [sentAt]: retracts their latest
     * message sent before it, by their clock. That is a marker ([MeshPicture.latestMecpReached]),
     * or an alert with no marker: a MAYDAY with no position, or one whose marker the picture
     * forgot when the link reset. The later sent of the two goes, with its alert; a message sent
     * after the D04, or that it can't be ordered against, stays. A copy of a D04 already heard
     * changes nothing.
     */
    private fun retract(sender: MeshPicture.MecpSender, message: Mecp.Message, ids: Set<String>, sentAt: Long, now: Instant) {
        if (!picture.isFirstHearing(sender, message, sentAt)) return
        // An expired marker isn't their last message any more: purge before choosing.
        removeGoneMecpMarkers()
        val marker = picture.latestMecpReached(sender, sentAt, now.epochSecond)
        val onMap = picture.markers(now.epochSecond).mapTo(HashSet()) { it.uid }
        // The later raised wins a tie: maxBy keeps the first of equals, so search from the last.
        val bare = alerts.entries.toList().asReversed()
            .filter { it.value.place.uid !in onMap && reaches(it.value, ids, sentAt, now) }
            .maxByOrNull { it.value.place.sentAt }
        if (marker != null && (bare == null || marker.sentAt >= bare.value.place.sentAt)) {
            // Null only if the marker changed since it was chosen; then the newer message stays.
            if (picture.forgetMecp(marker) != null) {
                // The alert may follow a newer copy than the marker did: it goes only if the D04
                // reaches that copy too.
                val uid = alertUid(marker)
                alerts[uid]?.let { raised -> if (reaches(raised, ids, sentAt, now)) cancelAlert(uid) }
                removeGoneMecpMarkers()
            }
        } else if (bare != null) {
            cancelAlert(bare.key)
        }
    }

    /**
     * Whether a cancel from the identities [ids], sent at [sentAt], reaches [raised]: it's from
     * that sender, and not older than the MAYDAY the alert was raised for, so an "I am OK" heard
     * late doesn't clear a newer MAYDAY's alert.
     */
    private fun reaches(raised: Raised, ids: Set<String>, sentAt: Long, now: Instant) =
        raised.place.senderId in ids && picture.mecpCancelReaches(raised.place, sentAt, now.epochSecond)

    private fun digest(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }

    private fun sendMecpMarker(uid: String) {
        picture.markers(clock().epochSecond).firstOrNull { it.uid == uid }?.let(::sendMarker)
    }

    /** Takes off WearTAK's map the MECP markers MeshPicture no longer has (forgotten, expired, over the limit). */
    private fun removeGoneMecpMarkers() {
        val current = picture.markers(clock().epochSecond).mapTo(HashSet()) { it.uid }
        for (uid in mecpOnMap.toList()) {
            if (uid in current) continue
            mecpOnMap.remove(uid)
            val now = clock()
            send(Item("$uid-delete-${now.toEpochMilli()}", uid, null, CotEvents.delete(uid, now), keep = true, delete = true))
        }
    }

    private fun alertUid(place: MeshPicture.MecpPlace) = "MECP-ALERT-${place.uid.removePrefix(MECP_PREFIX)}"

    /** Raises WearTAK's emergency alert once per MAYDAY, while that alert lasts. */
    private fun raiseAlert(place: MeshPicture.MecpPlace) {
        val uid = alertUid(place)
        val now = clock()
        val earlier = alerts[uid]
        if (earlier != null && Duration.between(earlier.at, now) < ALERT_STALE) {
            // A beacon that repeats keeps one alert; its place follows the newest copy by the
            // sender's clock, so a later cancel is checked against the newest beacon. A late,
            // older copy doesn't move it back.
            alerts[uid] = Raised(newest(earlier.place, place, now.epochSecond), earlier.at)
            return
        }
        alerts.remove(uid)
        // The sender's node by key when known; by name otherwise.
        val node = place.senderKey?.let { picture.contactByKey(it) } ?: picture.companionNamed(place.sender)
        val about = node?.let { picture.markerUid(it) } ?: place.uid
        val xml = CotEvents.emergencyAlert(uid, about, place.sender, place.latitude, place.longitude, now, ALERT_STALE)
        send(Item("$uid.${now.toEpochMilli()}", about, place.sender, mapSafe(xml), keep = true, alertUid = uid))
        alerts[uid] = Raised(place, now)
        while (alerts.size > MAX_ALERTS) alerts.remove(alerts.keys.first())
        log("MECP: raised WearTAK's emergency alert for the MAYDAY from ${place.sender}")
    }

    /**
     * Of two copies of one MAYDAY, the one sent later by the sender's clock: [copy] when a cancel
     * sent at its time would reach [stored] (so it was sent at or after it). When the times can't
     * be compared (one far ahead of this clock and the other not, more than ten minutes apart),
     * the one far ahead, which fewer cancels can reach, so a cancel can't end the newer by mistake.
     * The cost: after a sender puts a fast clock right, their "I am OK" may not reach the alert,
     * which then stays until it expires. A false alarm that lasts is the safer error.
     */
    private fun newest(stored: MeshPicture.MecpPlace, copy: MeshPicture.MecpPlace, nowSeconds: Long): MeshPicture.MecpPlace = when {
        picture.mecpCancelReaches(stored, copy.sentAt, nowSeconds) -> copy
        copy.ahead && !stored.ahead -> copy
        else -> stored
    }

    private fun cancelAlert(uid: String) {
        val place = alerts.remove(uid)?.place ?: return
        val now = clock()
        val xml = CotEvents.emergencyCancel(uid, place.sender, place.latitude, place.longitude, now)
        send(Item("$uid-cancel-${now.toEpochMilli()}", uid, place.sender, mapSafe(xml), keep = true, cancels = uid))
        log("MECP: cancelled WearTAK's emergency alert for ${place.sender}")
    }

    /** An MECP message as WearTAK shows it: the sender, the message in English, and the code line below. */
    private fun mecpText(found: Mecp.Received): String {
        val from = found.sender?.let { "$it: " } ?: ""
        return "$from${Mecp.describe(found.message)}\n${found.message.raw}"
    }

    private fun deliverOrHold(message: Any) {
        if (callsign == null) {
            held.addLast(message)
            while (held.size > MAX_HELD) {
                held.removeFirst()
                log("still no WearTAK callsign; dropped the oldest of $MAX_HELD waiting messages")
            }
            return
        }
        deliver(message)
    }

    private fun deliver(message: Any) {
        val to = callsign ?: return
        // MeshPicture addresses chat to an ATAK user; WearTakChat uses only the sender fields.
        val user = ClientIdentity(USER_UID, to)
        val spec = when (message) {
            is ChannelMessage -> picture.chatLine(message, user) ?: return
            is DirectMessage -> picture.directLine(message, user)
            is ChatSpec -> message
            else -> return
        }
        if (conversations.remove(spec.senderUid) != spec.senderCallsign) names?.put(spec.senderUid, spec.senderCallsign)
        conversations[spec.senderUid] = spec.senderCallsign
        while (conversations.size > MAX_CONVERSATIONS) conversations.remove(conversations.keys.first())
        send(Item(spec.messageId, spec.senderUid, spec.senderCallsign, WearTakChat.direct(spec, to, clock()), keep = true))
    }

    companion object {
        private val CALLSIGN = Regex("""\bcallsign="([^"]*)"""")
        private val MAP_UNSAFE = Regex("""[\x{10000}-\x{10FFFF}\x{FE0E}\x{FE0F}\x{200D}]""")

        /**
         * [xml] with emoji outside Unicode's basic plane taken out of its map titles (callsign
         * attributes). WearTAK shortens map titles by UTF-16 length (`ellipsizeMarkerTitle`), which
         * can cut such an emoji in half, and MapLibre crashes WearTAK on the half ("wstring_convert:
         * to_bytes error"). Chat keeps its emoji: only map titles are cut. Until WearTAK cuts safely.
         */
        internal fun mapSafe(xml: String): String = CALLSIGN.replace(xml) { match ->
            val title = match.groupValues[1]
            val safe = MAP_UNSAFE.replace(title, "").replace(Regex("""\s+"""), " ").trim()
            "callsign=\"${safe.ifEmpty { "MeshCore" }}\""
        }

        /** Put in marker remarks by MeshPicture ("linked through …"). */
        const val APP_NAME = "MeshCore for WearTAK"

        val MAX_AGE: Duration = Duration.ofHours(24)
        const val MAX_MARKERS = 50
        /**
         * Long enough that a late refresh doesn't let markers expire in WearTAK: Android may run
         * the refresh alarm up to an hour late, and later still in deep Doze, since an exact alarm
         * would need a permission a plugin shouldn't ask for. Only matters once refreshes stop
         * (the plugin stopped) or a node drops out of the [MAX_MARKERS]: then it lingers this long.
         */
        val MARKER_STALE: Duration = Duration.ofHours(2)
        val REFRESH: Duration = Duration.ofMinutes(15)

        /** Conversations remembered for notes; past this the least recently used is forgotten. */
        private const val MAX_CONVERSATIONS = 500

        /** Messages kept while waiting for the user's callsign. */
        const val MAX_HELD = 200

        /** MeshPicture's MECP markers. */
        private const val MECP_PREFIX = "MECP-"

        /** "I am OK", ending a beacon. */
        private const val BEACON_OFF = "B03"

        /** "Disregard my last message". */
        private const val FORGET = "D04"

        /** As in the bridge: an alert outlives a missed cancel by an hour at most. */
        private val ALERT_STALE: Duration = Duration.ofHours(1)

        /** Alerts remembered for a later cancel; past this the oldest is forgotten. */
        private const val MAX_ALERTS = 100

        private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)

        /** Stands in for the user's uid, which WearTAK doesn't tell plugins and WearTakChat doesn't use. */
        private const val USER_UID = "WEARTAK-USER"
    }
}
