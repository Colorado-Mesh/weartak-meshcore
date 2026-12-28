# Testing M3

M3 asks: does mesh traffic from the radio show up in WearTAK? That covers nodes on the map, companions in the contacts, and channel and direct messages as WearTAK conversations.

Replies to the mesh are M4: see [testing-m4.md](testing-m4.md).

## Before you start

- **WearTAK on its own.** WearTAK drops CoT from every source, this plugin included, while its paired phone companion app is connected ("Suppressing direct CoT while bonded companion is connected" in WearTAK's log). Test with WearTAK standalone on the watch.
- **A callsign set in WearTAK.** Mesh chat is addressed to your WearTAK callsign. Until WearTAK has told the plugin what it is, messages wait (up to 200).
- **One app per radio**, as for M2. Quit WearMesh, or let it say "In use by another app on this watch".
- **Messages now go to WearTAK.** The plugin collects the radio's waiting messages again. The radio deletes a message once it's collected, so messages that arrive while the plugin holds the radio show in WearTAK, not later in WearMesh or the MeshCore app.

## Install

Download `weartak-meshcore-debug-apk` from the PR's CI run and install it over the M2 build:

```bash
adb -s <watch> install -r plugin-debug.apk
adb -s <watch> logcat -s MeshCorePlugin CEP-PluginManager CEP-PluginConnection CEP-PluginTransport WearTAK-TAKConnectService
```

## Steps and what success looks like

1. **Connect.** Open WearTAK and let the plugin connect, as in M2. The log shows `host settings: callsign "<yours>"`, then `radio link up`.
2. **Nodes on the map.** Within a few seconds of Connected, repeaters and room servers with a position appear as markers, and companions with a position appear as users (also in WearTAK's contacts). You get the 50 most recently heard nodes, from the last 24 hours. Each marker's details say "MeshCore repeater, last advert …".
3. **A channel message.** Have someone send on Public (or send one from another radio). A conversation called **#Public** appears in WearTAK's chat, with the line as the mesh shows it (`Name: text`). Messages on other channels get their own conversations (`#emergency`, and so on).
4. **A direct message.** Send the radio a DM from another companion. A conversation named after that node appears. If the node has a position, it's the same contact as its marker.
5. **Messages waiting on the radio.** Send a DM while the plugin is off, then turn the plugin on. The DM arrives in WearTAK after start-up.
6. **Markers stay.** Leave it for more than an hour, screen off. The markers stay on the map: the plugin sends them again about every 15 minutes, timed by an alarm that also fires while the watch dozes, and the log shows `refreshing markers` each time. Android may deliver that alarm late while the watch dozes, so a gap somewhat over 15 minutes isn't a failure; markers disappearing is. They'd go stale after 2 hours (Android may run the refresh alarm up to an hour late), and WearTAK removes an item 5 minutes after it goes stale.

Send the log either way. Lines like `WearTAK refused … code N` or `new transport session` are the interesting ones.

## Things to know

- **Why every channel is a "direct" conversation.** WearTAK only accepts a group chat if the user's own uid is listed in it, and it doesn't tell plugins that uid. A chat from a channel's own uid to your callsign is accepted, so each channel is a conversation with a contact named after it. The bridge shows channels to ATAK the same way.
- **Chat is kept until WearTAK takes it, while the plugin's process lives.** The radio no longer has a message once the plugin collects it, so the plugin queues each chat line until WearTAK accepts it. That covers WearTAK refusing CoT while its phone companion is connected, the transport being replaced, and WearTAK unbinding and rebinding the plugin. The queue is retried at every delivery and every 15 minutes. A line is dropped if WearTAK says it never will take it, or past 200 waiting, and either is logged. **The queue is only in memory: if Android ends the plugin's process, anything still queued is lost, with no log line.** Keep an eye out for messages that the radio's other apps never show.
- **Session renewals.** WearTAK admits 256 messages per transport session and never frees them. The plugin registers a new session after 224, so the log shows `new transport session` every so often. That's expected.
- **Replies** are M4: see [testing-m4.md](testing-m4.md).

## MECP (emergency messages)

MECP messages are handled as in the bridge, through the same code, which reads MECP 1.6.0 (meshcore-kotlin #24):

- **In the chat,** a MECP line shows decoded ("🆘 MAYDAY: Injury …"), with the code line below it.
- **On the map,** a MECP message with a position becomes a spot marker in its severity's colour, with the decoded text in its details. MECP markers always show, beside the 50 nodes.
- **Beacons (B01)** are one marker per sender. "I am OK" (B03) ends the beacon. **D04** ("disregard my last message") retracts the sender's latest message *sent before it*, by their clock (meshcore-kotlin #23, plugin #10): its marker leaves the map, or, for a MAYDAY with no position, its alert is cancelled. A message sent after the D04 stays, so a D04 heard late never clears a newer MAYDAY; so does one whose time can't be compared with the D04's. A marker's alert is cancelled only if the D04 reaches the alert's own time too, since a repeating MAYDAY's alert follows its newest copy. A copy of a D04 already heard (the mesh delivering the same message twice) does nothing; sending D04 again is a new message, and retracts the next one back. B03 cancels all of a sender's alerts for MAYDAYs sent before it.
- **A cancel (B03 or D04) is acted on only from a direct message.** A channel shows only a name, which anyone can type, so a cancel there just adds a note to the marker.
- **Senders are told apart by key where the mesh shows it** (meshcore-kotlin #13). A DM's MECP message is kept under the sender's key, a channel's under the name it carries, and that never changes. Two contacts with the same name keep their own markers and alerts, and a cancel by DM from one doesn't touch the other's. A cancel by DM also reaches what was posted on a channel under the sender's name, but only while they're the only contact with that name, so a beacon on a channel and an "I am OK" by DM from the same person still match.
- **A late beacon doesn't come back** (meshcore-kotlin #14). A B01 sent before the sender's latest B03, or before the beacon already shown, by the sender's clock, is ignored, so a delayed repeat can't put a cancelled beacon back on the map. Times from a clock more than ten minutes ahead of the watch's are only compared with each other, so a sender's clock set wrong once can't silence their later beacons.
- **Spacing is read leniently** (MECP 1.6.0). Any run of spaces, a tab or a no-break space between codes or before the text, and a space at the end, no longer stops a message being MECP, so a MAYDAY typed with a stray double or trailing space still counts. A detail already read counts as spaces when checking a head count or ETA, so `@1430,4pax` is 4 people at 14:30. 1.6.0's new codes are named: C09 to C11 (send police, firefighters, an ambulance) and R08 to R10 (police, firefighters, an ambulance coming), 126 in all.
- **Copies spaced differently** are kept apart. `MECP/0/M01  39.99,-105.13` and `MECP/0/M01 39.99,-105.13` are the same message to 1.6.0, but each gets a marker of its own, and both expire as usual. With **MAYDAY alarm: On**, a real MAYDAY by DM gets an alert for each copy too, with or without a position. A copy with no position gets no marker: by DM it gets only that alert, and on a channel it shows in the chat only. A beacon, "I am OK" or "sent in error" is never acted on twice for such a copy, as the library keeps those by the message's normalized line.
- **MAYDAY alarm.** With **MAYDAY alarm: On** on the plugin's radio screen, a real MAYDAY (severity 0, not a drill) also raises WearTAK's emergency alert, and the sender's B03 or D04 by DM cancels it. A MAYDAY by DM with no position still raises the alert, at the sender's advertised position (no marker); one on a channel with no position shows in the chat only, since a channel can't show whose position to use. It's off by default, as in the bridge.

To test, from another radio:

1. Send `MECP/1/M16 P05 <lat>,<lon>` on a channel, using a position near you. A decoded line appears in that channel's conversation, plus a spot marker. There's no alarm, since it isn't a MAYDAY.
2. Turn **MAYDAY alarm** on, then DM the radio `MECP/0/M01 <lat>,<lon>`. You get a decoded line, a red marker, and WearTAK's emergency alert.
3. Send `MECP/0/B03` on a channel under the same name. It isn't acted on: the alert stays, and the marker gets a note saying so.
4. DM `MECP/0/D04`. The alert is cancelled and the marker leaves the map.
   - Optional: DM `MECP/0/M01` with no position from a radio that advertises one. The alert appears at that radio's advertised position, with no MECP marker. DM `MECP/0/B03` to cancel it.
5. **Spacing (MECP 1.6.0).** On a channel, send `MECP/0/D01  M01  B01  <lat>,<lon>`, with **two spaces** after `D01`, after `M01` and before the position. A decoded line starting DRILL, naming the beacon, appears, with a grey marker. Then send `MECP/0/D01  M01  B01  <lat2>,<lon2>` a little way off: the same marker **moves** there, and no second marker appears. Only a B01 read as a code gives one moving marker per sender, so this shows every code was read across the double spaces.
6. **A trailing space.** With **MAYDAY alarm** on, DM `MECP/0/M01 <lat>,<lon> ` with a space at the end (some keyboards add one). It raises the red marker and WearTAK's alert, as in step 2. Before 1.6.0 it wasn't MECP at all. DM `MECP/0/B03` to cancel it.
7. **New codes and longer names.** Send `MECP/1/C09 #hut-3` and `MECP/1/R08 C08 #hut-3`. The chat shows "Send police · incident #hut-3" and "Police coming · Rendezvous at · incident #hut-3". Note how the longer lines wrap on the watch.
