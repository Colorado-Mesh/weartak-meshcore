# Testing M5

M5 asks two things:

- **Power.** What does the plugin cost in battery, on top of WearTAK, with the mesh as the only transport?
- **Staying up.** Does the link stay up with the screen off for hours, and does it come back by itself after the usual interruptions?

Nothing here changes the plugin. These runs measure the current build, and what they find decides what M5 changes.

## Before you start

- **The latest `main` build** (CI's `weartak-meshcore-debug-apk`), installed as in [M4](testing-m4.md).
- **WearTAK on its own:** no phone companion connected, and **no TAK server** (a server's traffic dwarfs the mesh's; see the battery notes below).
- **A second radio** (a phone with the MeshCore app is fine), to send DMs and channel messages to the watch's radio.
- **A charged watch** for the battery run: battery stats reset each time it leaves the charger.

Keep a log running for every part, saved to a file:

```bash
adb -s <watch> logcat -v time -s MeshCorePlugin CEP-PluginManager CEP-PluginConnection CEP-PluginTransport | tee m5-<part>.log
```

Wireless debugging may drop while the watch sleeps. That doesn't matter: Android keeps the log, so reconnect and pull it at the end with `adb -s <watch> logcat -d -v time -s MeshCorePlugin > m5-<part>.log`. The watch's log buffer holds only a few hours, so pull it before it wraps.

## Part 1: battery, screen off

The target is a **proposal**, to be confirmed after the first run. WearTAK plus the plugin, idle on the mesh, should drain **3%/h or less**, so a full charge lasts a day with room for use. For comparison, the earlier baseline runs measured:

- **About 1.4%/h:** the watch asleep, WearTAK not running (13 Nov).
- **About 12.5%/h:** WearTAK on the COTAK server over Wi-Fi (13 Nov).

1. Take the watch off the charger at 100%. Start WearTAK and wait for the radio to show Connected.
2. Note the time and battery level. Let the screen go off and leave the watch alone, on your wrist or on a table, for **3 hours**.
3. From the second radio, every 30 minutes, send the watch's radio one DM and post one message on a channel it has. This is light, realistic traffic. Note the times.
4. At the end, note the battery level, then pull everything before charging:

```bash
adb -s <watch> shell dumpsys batterystats --charged > m5-batterystats.txt
adb -s <watch> shell dumpsys alarm > m5-alarm.txt
adb -s <watch> logcat -d -v time -s MeshCorePlugin > m5-battery.log
adb -s <watch> bugreport m5-bugreport.zip
```

**What to look for:**
- The drain in %/h, against the target.
- The plugin's share: in `m5-batterystats.txt`, the lines for `org.coloradomesh.weartak`, which include its CPU time, wakeups and Bluetooth.
- **Wakeups.** The plugin's only timers are the marker refresh, every 15 minutes (`refreshing markers` in the log), and the radio retry, which runs only while the link is down. So about 12 refreshes in 3 hours is expected. `m5-alarm.txt` counts them; many more would be a finding.
- **Bluetooth.** The radio pushes each mesh message to the watch, so a busy mesh wakes the watch more. Note roughly how busy the mesh was.

## Part 2: does the link stay up with the screen off?

This runs alongside Part 1. The plugin has no foreground service: the link lives as long as WearTAK keeps the plugin bound, and whether that holds through long screen-off periods is the open M5 question.

- [ ] **Every message from step 3 arrives** in WearTAK's chat, seen when you next lift your wrist. Note any that don't.
- [ ] **The log shows no gap.** There's no `radio link closed`, `stopPlugin` or `shutdownPlugin` during the run that you didn't cause. If the link did drop, note the time and the line before it, and whether `trying the radio again` and `radio link up` followed.
- [ ] **Markers stay on the map** after 3 hours with the screen off, as they did on 29 Nov.

To see deep sleep (Doze) sooner, without waiting, you can force it. Send a DM while it's forced, then end it:

```bash
adb -s <watch> shell dumpsys deviceidle force-idle
# send a DM from the second radio, wait a minute, then:
adb -s <watch> shell dumpsys deviceidle unforce
```

The DM should appear in WearTAK at the latest when Doze ends.

## Part 3: interruptions

Each of these should end with the link back up and a DM from the second radio arriving, with nothing done on the watch but what the step says. Note how long each recovery took.

1. **Radio off, then on.** Turn the watch's radio off for 2 minutes. The log shows `radio link closed`, then `trying the radio again` at growing intervals (15 s, 30 s, 1 min, … up to 5 min). Turn it on: `radio link up` follows at the next try, so within the current interval.
2. **Out of range.** Walk away from the radio until the link drops, stay away for 5 minutes, then come back. It reconnects as in step 1.
3. **Bluetooth off, then on**, from the watch's quick settings. The link drops while Bluetooth is off (note what the plugin's radio screen says), and comes back after it's on, at the next retry.
4. **WearTAK force-stopped.** Settings → Apps → WearTAK → Force stop, then open WearTAK. The log shows `bound by WearTAK`, `startPlugin`, a new transport session, and `radio link up`. Markers come back within a few minutes, and new chat arrives.
5. **The plugin's process killed**, as Android may do to save memory: `adb -s <watch> shell am kill org.coloradomesh.weartak`. If that does nothing because WearTAK is in front, use `adb -s <watch> shell am force-stop org.coloradomesh.weartak` instead. Note whether WearTAK binds the plugin again by itself (the log shows `created` and `bound by WearTAK`) and how long that takes, or whether WearTAK has to be restarted.
6. **The MeshCore switch** in WearTAK's Network Preferences, off and on. This passed in M4; it's repeated here as a check after the others.
7. **Watch restart.** Restart the watch and open WearTAK. It connects to the radio without choosing it again.

## What's known

- **Chat waiting for WearTAK is lost if the plugin's process dies** (M3's queue lives only in memory). Step 5 shows whether that happens in practice.
- **Battery stats reset when the watch leaves the charger,** so pull them before charging (the commands are in the Obsidian battery notes and above).
- **WearTAK's own cost isn't the plugin's.** With no TAK server, most of what WearTAK costs is the map and GPS. Part 1 gives the total; the batterystats lines split it by app.
