package vn.unlimit.vpngate.automode

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.utils.NotificationPolicy

/**
 * Reflects the Auto Mode state in an ongoing notification while a run is
 * active. The *only* notification Auto Mode owns is the transient
 * "Connecting – server n of m" scan-progress one shown while it is cycling
 * through servers.
 *
 * Once a tunnel is actually up we deliberately do **not** post a second
 * ongoing notification: the VPN foreground service already surfaces the
 * connected state — title carries the server name and there is a disconnect
 * action. Posting a second ongoing notification from a different channel/id
 * produced duplicate notifications, so on [notifyConnected] we clear the Auto
 * Mode notification and let the service notification be the single source of truth.
 *
 * The Auto Mode notification is cleared in every non-Connecting outcome
 * (Connected / Idle / Stopped / Error) and when the run stops.
 */
object AutoModeNotifier {

    private const val CHANNEL_ID = "auto_mode_status"
    private const val NOTIFICATION_ID = 0xA070

    fun notifyConnecting(context: Context, hostname: String?, attempt: Int, total: Int) {
        val enabled = App.instance?.dataUtil?.let(NotificationPolicy::autoModeProgressEnabled) ?: false
        if (!enabled) {
            clear(context)
            return
        }
        val text = context.getString(
            R.string.auto_mode_notification_connecting,
            hostname ?: "",
            attempt,
            total,
        )
        post(
            context = context,
            title = context.getString(R.string.auto_mode_notification_title),
            text = text,
            attempt = attempt,
            total = total,
            ongoing = true,
        )
    }

    /**
     * Called when a tunnel comes up. Clears the Auto Mode scan notification so
     * the VPN foreground service notification stays the single persistent indicator.
     */
    fun notifyConnected(context: Context, hostname: String?, protocolId: String) {
        clear(context)
    }

    fun clear(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.cancel(NOTIFICATION_ID)
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun post(
        context: Context,
        title: String,
        text: String,
        attempt: Int,
        total: Int,
        ongoing: Boolean,
    ) {
        if (!canPostNotifications(context)) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.auto_mode_notification_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.auto_mode_notification_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(channel)
        }

        val launchIntent = Intent().apply {
            setClassName(context, "vn.unlimit.vpngate.activities.MainActivity")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("vn.unlimit.vpngate.OPEN_AUTO_MODE", true)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val indeterminate = total <= 0
        val clampedAttempt = if (indeterminate) 0 else attempt.coerceIn(0, total)
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_auto_mode)
            .setSubText(context.getString(R.string.app_name))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setProgress(total.coerceAtLeast(0), clampedAttempt, indeterminate)
            .setContentIntent(contentPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setLocalOnly(true)
            .setShowWhen(false)
            .setColor(ContextCompat.getColor(context, R.color.colorPrimary))
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }
}
