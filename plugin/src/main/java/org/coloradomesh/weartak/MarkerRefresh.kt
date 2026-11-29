package org.coloradomesh.weartak

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * Sends the markers to WearTAK again every [MeshFeed.REFRESH] while the plugin runs, before they go
 * stale and WearTAK takes them off the map, and retries any waiting chat.
 *
 * Timed by an alarm that also fires in Doze. A Handler's timer pauses while the watch sleeps:
 * on the watch the 15-minute refresh never came, and the markers went stale.
 */
object MarkerRefresh {
    private const val TAG = MeshCorePluginService.TAG

    /** Set while WearTAK runs the plugin, so a late alarm after a stop does nothing. */
    @Volatile private var active = false

    /** What a refresh does besides sending the markers: the running service drains its chat queue. */
    @Volatile var onRefresh: (() -> Unit)? = null

    fun start(context: Context) {
        active = true
        schedule(context.applicationContext)
    }

    fun stop(context: Context) {
        active = false
        // The callback holds the stopped service; the next start installs a new one.
        onRefresh = null
        context.getSystemService(AlarmManager::class.java)?.cancel(intent(context.applicationContext))
    }

    private fun schedule(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + MeshFeed.REFRESH.toMillis(),
            intent(context),
        )
    }

    private fun intent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, Receiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!active) return
            Log.i(TAG, "refreshing markers")
            MeshTraffic.feed.refreshMarkers()
            onRefresh?.invoke()
            schedule(context.applicationContext)
        }
    }
}
