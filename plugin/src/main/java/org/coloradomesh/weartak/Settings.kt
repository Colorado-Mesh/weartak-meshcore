package org.coloradomesh.weartak

import android.content.Context

/** The plugin's own settings, set on the radio screen. */
object Settings {
    private const val FILE = "settings"
    private const val MECP_ALARM = "mecp_alarm"

    /**
     * Whether a MECP MAYDAY raises WearTAK's emergency alert. Off by default, as in the bridge:
     * the alert is loud, and a MAYDAY still shows as a marker and in the chat without it.
     */
    fun mecpAlarm(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(MECP_ALARM, false)

    fun setMecpAlarm(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(MECP_ALARM, on).apply()
        MeshTraffic.feed.alarm = on
    }
}
