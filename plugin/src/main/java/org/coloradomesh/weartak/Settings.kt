package org.coloradomesh.weartak

import android.content.Context

/** The plugin's own settings, set on the radio screen. */
object Settings {
    private const val FILE = "settings"
    private const val MECP_ALARM = "mecp_alarm"
    private const val SEND_TO_MESH = "send_to_mesh"

    /**
     * Whether replies typed in WearTAK go to the mesh: WearTAK's Network Preferences switch for the
     * plugin (its `forwardOutboundCot` setting). On by default.
     */
    fun sendToMesh(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(SEND_TO_MESH, true)

    fun setSendToMesh(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(SEND_TO_MESH, on).apply()
        MeshTraffic.sendToMesh = on
    }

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
