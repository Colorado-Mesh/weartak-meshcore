# Testing M4

M4 asks: does a reply typed in WearTAK go out on the mesh? A reply in a channel's conversation (`#Public`, `#emergency`, …) goes to that channel; a reply in a node's conversation goes to that node as a direct message.

Everything from [M3](testing-m3.md) still applies: mesh traffic comes into WearTAK as before.

## Before you start

- **No TAK server connected.** Until the WearTAK dev's routing change is in a build, a reply in a mesh conversation may also go to other transports, such as a connected TAK server. Test with WearTAK standalone and no server.
- **WearTAK on its own,** without its phone companion connected, as for M3.
- **A second radio** (a phone with the MeshCore app is fine), to see replies arrive and to send DMs to the watch's radio.
- **A conversation to reply in.** The plugin replies only in conversations it made, so have the other radio post on a channel and send the watch's radio a DM first.

## Install

Download `weartak-meshcore-debug-apk` from the PR's CI run and install it over the M3 build:

```bash
adb -s <watch> install -r plugin-debug.apk
adb -s <watch> logcat -v time -s MeshCorePlugin CEP-PluginManager CEP-PluginConnection CEP-PluginTransport WearTAK-TAKConnectService
```

Force-stop WearTAK and open it again, so it reads the plugin's new setting.

## Steps and what success looks like

1. **The switch.** Open WearTAK's Network Preferences. The MeshCore row now has an on/off switch, on by default: **Send to the mesh**. The log shows `send to the mesh: on` if you change it.
2. **Reply on a channel.** In the `#Public` conversation, send a short reply. It arrives on the other radio as `<your radio's name>: <text>`. The log shows `reply to #Public: given to the radio`, then `WearTAK chat … to MESHCORE-CH-0: code 0`.
3. **Reply to a node.** In a node's conversation, send a reply. It arrives on that node as a DM. The log shows `reply to <name>: given to the radio, waiting for an acknowledgement`, then `reply to <name>: acknowledged`.
4. **Too long.** Send a reply over the limit: 133 bytes on a channel (less with a long radio name), 160 in a DM. A rough test is three lines of text. It isn't sent; a note appears in the conversation, as if from the channel or node: "Not sent: too long for the mesh (N of M bytes). Shorten it and send again." Emoji and accented letters count as 2–4 bytes each.
5. **No radio.** Turn the radio off and reply. A note says "Not sent: the radio isn't connected."
6. **No acknowledgement.** Turn the watch's radio back on and wait for Connected. Then reply to a node that's out of range or switched off. After the radio's tries (up to about a minute or two), a note says "Not confirmed: no acknowledgement from <name>. It may still have arrived."
7. **Switch off.** Turn **Send to the mesh** off in Network Preferences and reply. Nothing goes out on the radio. (WearTAK stops offering the plugin replies; if one still reaches it, a note says sending is off.) Turn it back on afterwards.
8. **Other chats aren't touched.** If you can, chat with a non-mesh contact (not needed if you have none). The plugin ignores it: the log shows `code 8` for it and no note appears.

## What's known

- **WearTAK doesn't warn about length while you type.** WearTAK checks a reply only against the plugin's one shared size limit, which is 8 KB because incoming map items need it. So an over-long reply is caught after you press send, with the note in step 4. A separate chat limit, with a warning in WearTAK's composer, would need a new SDK version from the WearTAK dev.
- **Delivery status isn't shown in WearTAK.** The plugin reports each stage to WearTAK (sent, acknowledged, failed), but WearTAK's chat doesn't show them yet. Failures show as notes in the conversation instead.
- **A channel message is done once the radio takes it.** MeshCore channels give no receipt, so the plugin can't say who heard it.
- **WearTAK gives up on a reply after 60 seconds.** A DM to a distant node can take longer to be acknowledged. The radio carries on, and the note still appears if it isn't acknowledged in the end.
- **No `@name` replies yet.** The bridge turns `@name` on a channel into MeshCore's `@[Name]` reply form; the plugin sends the text as typed.
