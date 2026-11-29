package org.coloradomesh.weartak

import android.content.Context
import android.content.SharedPreferences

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
    /**
     * Conversation titles by uid, kept across restarts of the plugin so a failure note can go in a
     * conversation WearTAK already shows (see [MeshFeed.note]). A few hundred bytes per channel or node.
     */
    fun conversationNames(context: Context): MeshFeed.Names = object : MeshFeed.Names {
        private val prefs: SharedPreferences = context.getSharedPreferences(NAMES_FILE, Context.MODE_PRIVATE)

        override fun get(uid: String): String? = prefs.getString(uid, null)

        override fun put(uid: String, callsign: String) {
            prefs.edit().putString(uid, callsign).apply()
        }
    }

    private const val NAMES_FILE = "conversations"

    fun mecpAlarm(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(MECP_ALARM, false)

    fun setMecpAlarm(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(MECP_ALARM, on).apply()
        MeshTraffic.feed.alarm = on
    }
}
