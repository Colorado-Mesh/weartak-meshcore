package org.coloradomesh.weartak

import org.coloradomesh.meshcore.protocol.Channel
import org.coloradomesh.meshcore.protocol.ChannelMessage
import org.coloradomesh.meshcore.protocol.Contact
import org.coloradomesh.meshcore.protocol.DirectMessage
import org.coloradomesh.meshcore.protocol.SelfInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MeshFeedTest {
    private val now = Instant.parse("2026-11-20T18:00:00Z")
    private val sent = ArrayList<MeshFeed.Item>()
    private val feed = MeshFeed(send = { sent.add(it) }, clock = { now })

    // Distinct in the first 16 hex digits, which MeshPicture uses for marker uids.
    private fun key(n: Int) = "%016x".format(n) + "a".repeat(48)

    private fun node(n: Int, name: String, lat: Double, lon: Double, heardSecondsAgo: Long = 60, type: Int = Contact.TYPE_REPEATER) =
        Contact(publicKeyHex = key(n), type = type, name = name, lastAdvert = now.epochSecond - heardSecondsAgo, latitude = lat, longitude = lon)

    private fun self() = SelfInfo(
        name = "W0RMT-T1n", publicKeyHex = key(999), latitude = 0.0, longitude = 0.0,
        frequencyMhz = 910.525, bandwidthKhz = 62.5, spreadingFactor = 7, codingRate = 5, txPowerDbm = 22,
    )

    private fun startUp(vararg contacts: Contact) {
        feed.onSelf(self())
        for (contact in contacts) feed.onContact(contact)
        feed.onChannels(listOf(Channel(0, "Public", Channel.Kind.PUBLIC), Channel(1, "#emergency", Channel.Kind.HASHTAG)))
    }

    @Test
    fun nothingGoesOutBeforeStartUpIsThrough() {
        startUp(node(1, "Ridge", 40.0, -105.2))
        assertTrue(sent.isEmpty())
        feed.onReady()
        assertEquals(listOf("MESHCORE-${key(1).take(16)}"), sent.map { it.senderUid })
        assertTrue(sent.single().xml.contains("callsign=\"Ridge\""))
    }

    @Test
    fun onlyRealPositionsHeardInTheLastDayGoOnTheMap() {
        startUp(
            node(1, "Ridge", 40.0, -105.2),
            node(2, "Nowhere", 0.0, 0.0),
            node(3, "Old", 40.1, -105.3, heardSecondsAgo = 2 * 86_400),
        )
        feed.onReady()
        val names = sent.map { it.senderCallsign }
        assertEquals(listOf("Ridge"), names)
        // No channel markers at 0,0 either.
        assertTrue(sent.none { it.senderUid.startsWith("MESHCORE-CH-") })
    }

    @Test
    fun atMostFiftyMarkersNewestFirst() {
        startUp(*(1..80).map { node(it, "N$it", 40.0 + it / 100.0, -105.0, heardSecondsAgo = it.toLong()) }.toTypedArray())
        feed.onReady()
        assertEquals(MeshFeed.MAX_MARKERS, sent.size)
        assertEquals("N1", sent.first().senderCallsign)
        assertEquals("N50", sent.last().senderCallsign)
    }

    @Test
    fun aChangedNodeIsSentAtOnceAndAllAreSentOnRefresh() {
        startUp(node(1, "Ridge", 40.0, -105.2), node(2, "Mesa", 39.9, -105.1))
        feed.onReady()
        sent.clear()
        feed.onContact(node(2, "Mesa", 39.95, -105.15))
        assertEquals(listOf("Mesa"), sent.map { it.senderCallsign })
        sent.clear()
        feed.refreshMarkers()
        assertEquals(setOf("Ridge", "Mesa"), sent.map { it.senderCallsign }.toSet())
    }

    @Test
    fun markersStayLongerThanTheRefresh() {
        startUp(node(1, "Ridge", 40.0, -105.2))
        feed.onReady()
        assertTrue(sent.single().xml.contains("stale=\"2026-11-20T20:00:00Z\""))
        assertTrue(MeshFeed.MARKER_STALE > MeshFeed.REFRESH)
    }

    @Test
    fun chatWaitsForTheCallsignThenComesAsAConversationWithTheChannel() {
        startUp()
        feed.onReady()
        sent.clear()
        feed.onChannelMessage(ChannelMessage(0, "Alice: on the trail", now.epochSecond - 5))
        assertTrue(sent.isEmpty())
        feed.setCallsign("BUD")
        val chat = sent.single()
        assertEquals("MESHCORE-CH-0", chat.senderUid)
        assertEquals("#Public", chat.senderCallsign)
        assertTrue(chat.xml.contains("id=\"MESHCORE-CH-0\""))
        assertTrue(chat.xml.contains("to=\"BUD\""))
        assertTrue(chat.xml.contains(">Alice: on the trail</remarks>"))
    }

    @Test
    fun aDirectMessageIsAConversationWithTheNode() {
        startUp(node(7, "Alice", 40.0, -105.0, type = Contact.TYPE_COMPANION))
        feed.setCallsign("BUD")
        feed.onReady()
        sent.clear()
        feed.onDirectMessage(DirectMessage(key(7).take(12), "meet at the car", now.epochSecond))
        val chat = sent.single()
        assertEquals("MESHCORE-${key(7).take(16)}", chat.senderUid)
        assertEquals("Alice", chat.senderCallsign)
        assertTrue(chat.xml.contains("chatroom=\"Alice\""))
    }

    @Test
    fun resetForgetsTheRadio() {
        startUp(node(1, "Ridge", 40.0, -105.2))
        feed.onReady()
        feed.reset()
        sent.clear()
        feed.refreshMarkers()
        feed.onContact(node(1, "Ridge", 40.0, -105.2))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun messagesWaitingForTheCallsignSurviveALostLink() {
        startUp()
        feed.onReady()
        sent.clear()
        feed.onChannelMessage(ChannelMessage(0, "Alice: hello", now.epochSecond))
        feed.reset()
        // The link comes back and start-up runs again before WearTAK says the callsign.
        startUp()
        feed.onReady()
        sent.clear()
        feed.setCallsign("BUD")
        val chat = sent.single()
        assertTrue(chat.keep)
        assertTrue(chat.xml.contains(">Alice: hello</remarks>"))
    }

    @Test
    fun markersAreNotChat() {
        startUp(node(1, "Ridge", 40.0, -105.2))
        feed.onReady()
        assertTrue(sent.none { it.keep })
    }

    @Test
    fun theOldestWaitingMessageGoesPastTheLimitAndSaysSo() {
        val logs = ArrayList<String>()
        val waiting = MeshFeed(send = { sent.add(it) }, clock = { now }, log = { logs.add(it) })
        waiting.onChannels(listOf(Channel(0, "Public", Channel.Kind.PUBLIC)))
        repeat(MeshFeed.MAX_HELD + 2) { waiting.onChannelMessage(ChannelMessage(0, "n: $it", now.epochSecond)) }
        assertEquals(2, logs.size)
        waiting.setCallsign("BUD")
        assertEquals(MeshFeed.MAX_HELD, sent.size)
        assertTrue(sent.first().xml.contains(">n: 2</remarks>"))
    }

    // --- MECP --------------------------------------------------------------------------------

    /** The MECP feeds' clock, which a test can move on. */
    private var mecpNow = now

    private fun mecpFeed(alarm: Boolean): MeshFeed {
        val logs = ArrayList<String>()
        return MeshFeed(send = { sent.add(it) }, clock = { mecpNow }, log = { logs.add(it) }).also {
            it.alarm = alarm
            it.onSelf(self())
            it.onContact(node(7, "Alice", 39.9, -105.1, type = Contact.TYPE_COMPANION))
            it.onChannels(listOf(Channel(0, "Public", Channel.Kind.PUBLIC), Channel(1, "#emergency", Channel.Kind.HASHTAG)))
            it.setCallsign("BUD")
            it.onReady()
            sent.clear()
        }
    }

    @Test
    fun aMaydayIsShownDecodedAndPutOnTheMap() {
        val mecp = mecpFeed(alarm = false)
        mecp.onChannelMessage(ChannelMessage(1, "Carol: MECP/0/M01 48.6520,20.1305", now.epochSecond))
        val chat = sent.first { it.keep && it.xml.contains("type=\"b-t-f\"") }
        assertTrue(chat.xml.contains("Carol: "))
        assertTrue(chat.xml.contains("MECP/0/M01 48.6520,20.1305</remarks>"))
        val marker = sent.single { it.senderUid.startsWith("MECP-") }
        assertTrue(marker.xml.contains("lat=\"48.652000\" lon=\"20.130500\""))
        // No alarm unless it's switched on.
        assertTrue(sent.none { it.xml.contains("b-a-o-tbl") })
    }

    @Test
    fun withTheAlarmOnAMaydayRaisesWearTaksAlertOnce() {
        val mecp = mecpFeed(alarm = true)
        mecp.onChannelMessage(ChannelMessage(1, "Carol: MECP/0/M01 48.6520,20.1305", now.epochSecond))
        mecp.onChannelMessage(ChannelMessage(1, "Carol: MECP/0/M01 48.6520,20.1305", now.epochSecond + 30))
        val alerts = sent.filter { it.xml.contains("type=\"b-a-o-tbl\"") }
        assertEquals(1, alerts.size)
        assertTrue(alerts.single().keep)
    }

    @Test
    fun aDrillOrALesserMessageDoesNotRaiseTheAlert() {
        val mecp = mecpFeed(alarm = true)
        mecp.onChannelMessage(ChannelMessage(1, "Carol: MECP/1/M16 P05 39.7392,-104.9903", now.epochSecond))
        assertTrue(sent.none { it.xml.contains("b-a-o-tbl") })
        assertTrue(sent.any { it.senderUid.startsWith("MECP-") })
    }

    @Test
    fun aBeaconIsEndedOnlyByADirectMessage() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 M01 P05 48.65,20.13", now.epochSecond))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
        sent.clear()
        // "I am OK" on a channel, under Alice's name: noted on the marker, not acted on.
        mecp.onChannelMessage(ChannelMessage(1, "Alice: MECP/0/B03", now.epochSecond + 60))
        assertTrue(sent.none { it.xml.contains("b-a-o-can") })
        assertTrue(sent.any { it.senderUid.startsWith("MECP-B-") && it.xml.contains("not acted on") })
        sent.clear()
        // From Alice herself, it ends the beacon and cancels the alert.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", now.epochSecond + 120))
        val cancel = sent.single { it.xml.contains("type=\"b-a-o-can\"") }
        assertTrue(cancel.keep)
    }

    @Test
    fun disregardTakesTheMarkerOffTheMapAndCancelsItsAlert() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond))
        val markerUid = sent.single { it.senderUid.startsWith("MECP-") && !it.xml.contains("b-a-o-tbl") }.senderUid
        sent.clear()
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        assertTrue(sent.any { it.xml.contains("type=\"b-a-o-can\"") })
        val delete = sent.single { it.xml.contains("type=\"t-x-d-d\"") }
        assertTrue(delete.keep)
        assertTrue(delete.xml.contains("uid=\"$markerUid\""))
    }

    private fun alertUidIn(item: MeshFeed.Item) = Regex("uid=\"([^\"]+)\"").find(item.xml)!!.groupValues[1]

    @Test
    fun aD04HeardLateDoesNotRetractANewerMayday() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond + 60))
        sent.clear()
        // Sent a minute before the MAYDAY, heard after it.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond))
        assertTrue(sent.none { it.xml.contains("type=\"b-a-o-can\"") || it.xml.contains("type=\"t-x-d-d\"") })
    }

    @Test
    fun aD04RetractsTheMessageSentBeforeItNotTheNewerMayday() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        // A MAYDAY with no position (an alert, no marker), then a newer one with a position.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", now.epochSecond))
        val older = alertUidIn(sent.single { it.xml.contains("type=\"b-a-o-tbl\"") })
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond + 120))
        sent.clear()
        // A D04 sent between the two retracts the older one.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        assertEquals(listOf(older), sent.filter { it.xml.contains("type=\"b-a-o-can\"") }.map(::alertUidIn))
        assertTrue(sent.none { it.xml.contains("type=\"t-x-d-d\"") })
    }

    @Test
    fun aLateOlderCopyOfAMaydayDoesNotLetAD04RetractIt() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        // A routine marker at t0; a MAYDAY with no position at t120; the same MAYDAY's copy from t60, heard late.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/2/C08 48.6520,20.1305", now.epochSecond))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", now.epochSecond + 120))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", now.epochSecond + 60))
        sent.clear()
        // A D04 sent at t90 retracts the routine marker, not the MAYDAY sent at t120.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 90))
        assertTrue(sent.none { it.xml.contains("type=\"b-a-o-can\"") })
        assertEquals(1, sent.count { it.xml.contains("type=\"t-x-d-d\"") })
    }

    @Test
    fun aD04ThatRetractsAnOlderMarkerCopyLeavesTheNewerAlert() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        // A MAYDAY at t120; a late copy of it from t60 moves its marker back, not its alert; a
        // routine marker at t150.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond + 120))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond + 60))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/2/C08 48.6600,20.1400", now.epochSecond + 150))
        sent.clear()
        // A D04 sent at t90 takes the t60 copy's marker off the map, but the t120 alert stays.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 90))
        assertTrue(sent.none { it.xml.contains("type=\"b-a-o-can\"") })
    }

    @Test
    fun aRepeatedD04RetractsOnlyOnce() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", now.epochSecond))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M02", now.epochSecond + 10))
        sent.clear()
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-can\"") })
    }

    @Test
    fun mecpMarkersAreAlwaysOnTheMapBesideFiftyNodes() {
        val mecp = mecpFeed(alarm = false)
        (1..60).forEach { mecp.onContact(node(100 + it, "N$it", 40.0 + it / 100.0, -105.0, heardSecondsAgo = it.toLong())) }
        mecp.onChannelMessage(ChannelMessage(1, "Carol: MECP/0/M01 48.6520,20.1305", now.epochSecond))
        sent.clear()
        mecp.refreshMarkers()
        assertTrue(sent.any { it.senderUid.startsWith("MECP-") })
        assertEquals(MeshFeed.MAX_MARKERS, sent.count { !it.senderUid.startsWith("MECP-") })
    }

    @Test
    fun disregardStillCancelsTheAlertAfterTheLinkResets() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 48.6520,20.1305", now.epochSecond))
        val alertUid = sent.single { it.xml.contains("type=\"b-a-o-tbl\"") }.xml.let { Regex("uid=\"([^\"]+)\"").find(it)!!.groupValues[1] }
        // The link drops and comes back: the picture is read again, without the MECP marker.
        mecp.reset()
        mecp.onSelf(self())
        mecp.onContact(node(7, "Alice", 39.9, -105.1, type = Contact.TYPE_COMPANION))
        mecp.onReady()
        sent.clear()
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        val cancel = sent.single { it.xml.contains("type=\"b-a-o-can\"") }
        assertTrue(cancel.xml.contains("uid=\"$alertUid\""))
    }

    @Test
    fun aDirectMaydayWithoutAPositionAlertsAtTheSendersAdvert() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", now.epochSecond))
        val alert = sent.single { it.xml.contains("type=\"b-a-o-tbl\"") }
        assertTrue(alert.xml.contains("lat=\"39.900000\" lon=\"-105.100000\""))
        // No position of its own, so no MECP marker.
        assertTrue(sent.none { it.senderUid.startsWith("MECP-") && !it.xml.contains("b-a-o-tbl") })
        sent.clear()
        // Alice has no marker to forget, so her D04 cancels this alert.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", now.epochSecond + 60))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-can\"") })
    }

    @Test
    fun aChannelMaydayWithoutAPositionDoesNotBorrowANodesPosition() {
        val mecp = mecpFeed(alarm = true)
        mecp.onChannelMessage(ChannelMessage(1, "Alice: MECP/0/M01", now.epochSecond))
        assertTrue(sent.none { it.xml.contains("b-a-o-tbl") })
        assertTrue(sent.any { it.keep && it.xml.contains("type=\"b-t-f\"") })
    }

    @Test
    fun theSameMaydayRaisesTheAlertAgainOnceTheFirstHasExpired() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", mecpNow.epochSecond))
        mecpNow = now.plusSeconds(30 * 60)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", mecpNow.epochSecond))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
        // Past the alert's hour, WearTAK has dropped it: the same MAYDAY raises it again.
        mecpNow = now.plusSeconds(61 * 60)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", mecpNow.epochSecond))
        assertEquals(2, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
    }

    @Test
    fun aD04AfterTheSendersMarkerExpiredCancelsTheirLatestAlert() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/3/M16 39.95,-105.15", mecpNow.epochSecond))
        assertTrue(sent.any { it.senderUid.startsWith("MECP-") && it.xml.contains("lat=\"39.950000\"") })
        // The routine marker's two hours pass; then a MAYDAY with no position, and a D04.
        mecpNow = now.plusSeconds(2 * 3600 + 60)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", mecpNow.epochSecond))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/D04", mecpNow.epochSecond + 60))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-can\"") })
    }

    @Test
    fun aCancelStillReachesAnAlertPastItsHour() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01", mecpNow.epochSecond))
        val alert = sent.single { it.xml.contains("type=\"b-a-o-tbl\"") }
        // It may still be queued, so a cancel after its hour must still be sent.
        mecpNow = now.plusSeconds(61 * 60)
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", mecpNow.epochSecond))
        val cancel = sent.single { it.xml.contains("type=\"b-a-o-can\"") }
        assertEquals(alert.alertUid, cancel.cancels)
    }

    @Test
    fun aReplyFindsItsChannelOrNode() {
        startUp(node(4, "Alice", 39.9, -105.1, type = Contact.TYPE_COMPANION))
        val channel = feed.target("MESHCORE-CH-1") as Outbox.Target.Channel
        assertEquals(1, channel.index)
        // As the bridge: room for the radio's "W0RMT-T1n: " in front, and at most 133 bytes.
        assertEquals(minOf(160 - "W0RMT-T1n".length - 3, 133), channel.maxBytes)
        val direct = feed.target("MESHCORE-${key(4).take(16)}") as Outbox.Target.Direct
        assertEquals(key(4), direct.publicKeyHex)
        assertEquals("Alice", direct.label)
        assertEquals(160, direct.maxBytes)
        assertEquals(null, feed.target("MESHCORE-CH-7"))
    }

    @Test
    fun aNoteGoesInAConversationWearTakAlreadyHas() {
        startUp()
        feed.setCallsign("WEAROS-1")
        feed.onReady()
        feed.onChannelMessage(ChannelMessage(0, "Bob: hello", now.epochSecond))
        sent.clear()
        feed.note("MESHCORE-CH-0", "Not sent: too long")
        val note = sent.single()
        assertEquals("MESHCORE-CH-0", note.senderUid)
        assertTrue(note.keep)
        assertTrue(note.xml.contains("id=\"MESHCORE-CH-0\""))
        assertTrue(note.xml.contains(">Not sent: too long</remarks>"))
        assertTrue(note.xml.contains("to=\"WEAROS-1\""))
        // Not one WearTAK was never given.
        sent.clear()
        feed.note("MESHCORE-CH-1", "Not sent")
        assertTrue(sent.isEmpty())
    }

    @Test
    fun aNoteFindsItsConversationAfterARestart() {
        val stored = HashMap<String, String>()
        val names = object : MeshFeed.Names {
            override fun get(uid: String) = stored[uid]
            override fun put(uid: String, callsign: String) { stored[uid] = callsign }
        }
        feed.names = names
        startUp()
        feed.setCallsign("WEAROS-1")
        feed.onChannelMessage(ChannelMessage(0, "Bob: hello", now.epochSecond))
        assertEquals("#Public", stored["MESHCORE-CH-0"])
        // A new process: an empty feed, the same stored titles.
        val later = ArrayList<MeshFeed.Item>()
        val restarted = MeshFeed(send = { later.add(it) }, clock = { now }).also { it.names = names }
        restarted.setCallsign("WEAROS-1")
        restarted.note("MESHCORE-CH-0", "Not sent: the radio isn't connected.")
        assertTrue(later.single().xml.contains("senderCallsign=\"#Public\""))
    }

    @Test
    fun mapTitlesLoseEmojiThatWearTakCouldCutInHalf() {
        startUp()
        feed.setCallsign("WEAROS-1")
        feed.onReady()
        sent.clear()
        feed.onChannelMessage(ChannelMessage(1, "\uD83D\uDD25 W0RMT 02: MECP/3/M16 39.9766,-105.1474", now.epochSecond))
        val marker = sent.single { it.senderUid.startsWith("MECP-") }
        val title = Regex("""\bcallsign="([^"]*)"""").find(marker.xml)!!.groupValues[1]
        assertTrue(title, title.none { Character.isSurrogate(it) })
        assertTrue(title, title.endsWith("W0RMT 02"))
        // The chat line keeps the emoji.
        assertTrue(sent.single { it.keep }.xml.contains("\uD83D\uDD25 W0RMT 02"))
    }

    @Test
    fun aTitleOfOnlyEmojiStillHasOne() {
        assertEquals("<contact callsign=\"MeshCore\"/>", MeshFeed.mapSafe("<contact callsign=\"\uD83D\uDD25\uD83D\uDD25\"/>"))
        assertEquals("<__chat senderCallsign=\"\uD83D\uDD25\"/>", MeshFeed.mapSafe("<__chat senderCallsign=\"\uD83D\uDD25\"/>"))
    }

    @Test
    fun twoContactsCalledAliceCancelOnlyTheirOwnMayday() {
        val mecp = mecpFeed(alarm = true)
        // A key that differs within the 12 hex digits a direct message carries.
        val otherKey = "b".repeat(64)
        mecp.onContact(Contact(publicKeyHex = otherKey, type = Contact.TYPE_COMPANION, name = "Alice", lastAdvert = now.epochSecond - 60, latitude = 40.0, longitude = -105.2))
        val first = key(7).take(12)
        val second = otherKey.take(12)
        mecp.onDirectMessage(DirectMessage(first, "MECP/0/M01 39.95,-105.15", mecpNow.epochSecond))
        mecp.onDirectMessage(DirectMessage(second, "MECP/0/M01 40.05,-105.25", mecpNow.epochSecond))
        val alerts = sent.filter { it.xml.contains("type=\"b-a-o-tbl\"") }
        assertEquals(2, alerts.size)
        // Each alert is about its own sender's node.
        assertEquals(setOf("MESHCORE-${key(7).take(16)}", "MESHCORE-${otherKey.take(16)}"), alerts.map { it.senderUid }.toSet())
        sent.clear()
        // The second Alice is OK: only her alert is cancelled.
        mecp.onDirectMessage(DirectMessage(second, "MECP/0/B03", mecpNow.epochSecond + 60))
        val cancel = sent.single { it.xml.contains("type=\"b-a-o-can\"") }
        assertEquals(alerts.single { it.senderUid.endsWith(otherKey.take(16)) }.alertUid, cancel.cancels)
    }

    @Test
    fun aLateBeaconFromBeforeTheCancelStaysCancelled() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        val t = mecpNow.epochSecond
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 39.95,-105.15", t))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", t + 100))
        sent.clear()
        // A copy of the beacon sent before the cancel, heard after it: no marker, no alert.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 39.95,-105.15", t + 50))
        assertTrue(sent.none { it.senderUid.startsWith("MECP-") || it.xml.contains("b-a-o-tbl") })
        // A new beacon sent after the cancel is shown.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 39.95,-105.15", t + 200))
        assertTrue(sent.any { it.senderUid.startsWith("MECP-B-") })
    }

    @Test
    fun aDirectOkCancelsAMaydayAliceFirstPostedOnAChannel() {
        val mecp = mecpFeed(alarm = true)
        // Posted on a channel: kept under the name, since a channel shows no key.
        mecp.onChannelMessage(ChannelMessage(1, "Alice: MECP/0/M01 39.95,-105.15", mecpNow.epochSecond))
        val alert = sent.single { it.xml.contains("type=\"b-a-o-tbl\"") }
        sent.clear()
        // Alice, the only contact with that name, says she's OK by DM.
        mecp.onDirectMessage(DirectMessage(key(7).take(12), "MECP/0/B03", mecpNow.epochSecond + 60))
        assertEquals(alert.alertUid, sent.single { it.xml.contains("type=\"b-a-o-can\"") }.cancels)
    }

    @Test
    fun anOlderOkHeardLateLeavesANewerMaydaysAlert() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        val t = mecpNow.epochSecond
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/M01 39.95,-105.15", t + 20))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
        sent.clear()
        // An "I am OK" sent at +10 arrives after the MAYDAY sent at +20.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", t + 10))
        assertTrue(sent.none { it.xml.contains("type=\"b-a-o-can\"") })
        // A current one cancels it.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", t + 30))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-can\"") })
    }

    @Test
    fun aRepeatingMaydayBeaconsAlertFollowsTheNewestCopy() {
        val mecp = mecpFeed(alarm = true)
        val alice = key(7).take(12)
        val t = mecpNow.epochSecond
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 39.95,-105.15", t))
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B01 39.96,-105.16", t + 60))
        assertEquals(1, sent.count { it.xml.contains("type=\"b-a-o-tbl\"") })
        sent.clear()
        // An "I am OK" sent between the two copies doesn't clear the newer beacon's alert.
        mecp.onDirectMessage(DirectMessage(alice, "MECP/0/B03", t + 30))
        assertTrue(sent.none { it.xml.contains("type=\"b-a-o-can\"") })
    }
}
