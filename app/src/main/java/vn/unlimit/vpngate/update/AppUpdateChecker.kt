package vn.unlimit.vpngate.update

import vn.unlimit.vpngate.data.remote.RedirectPolicy
import vn.unlimit.vpngate.data.remote.SourceIdentity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.data.remote.HttpFetcher
import vn.unlimit.vpngate.data.remote.OkHttpFetcher
import vn.unlimit.vpngate.utils.DataUtil

/**
 * BLOCK v1.0.76 — APP UPDATE CHECKER: the Android side.
 *
 * Checks [AppUpdateManifest.MANIFEST_URL] (a small JSON file self-published in
 * this repository, same pattern as the emergency CSV) and compares it with the
 * installed build. Two entry points:
 *
 *  - [check] — the manual button on the About screen; returns the decision
 *    for a dialog. (BLOCK v1.0.76 moved it here from Settings.)
 *  - [AppUpdateWeeklyCheck.runIfNeeded] — the automatic weekly check from
 *    `App.onCreate`; posts a notification (tap → release page) when a newer
 *    build is published. Never auto-installs, never auto-downloads.
 *
 * Failure semantics: every failure folds into
 * [AppUpdateDecision.Unknown] / `null` — a failed check can never crash the
 * app, block startup or open a browser.
 */
class AppUpdateChecker(
    private val fetcher: HttpFetcher = OkHttpFetcher(),
) {
    suspend fun check(): AppUpdateDecision {
        // SEC-F18: the manifest must stay on its own HTTPS origin. Without a
        // policy the fetcher follows any redirect, and a substituted body is
        // not signed, so an on-path actor could inject a false update notice.
        val policy = RedirectPolicy(
            allowedAuthorities = setOf("raw.githubusercontent.com"),
            allowedSchemes = setOf(SourceIdentity.HTTPS),
            allowSecureUpgrade = false,
        )
        val response = runCatching {
            fetcher.get(AppUpdateManifest.MANIFEST_URL, policy)
        }.getOrNull()
        val body = response
            ?.takeIf { it.status in 200..299 }
            ?.takeIf { !it.redirectRejected }
            ?.takeIf { policy.allowsFinal(it.finalUrl) }
            ?.body
        val manifest = AppUpdateCheck.parseManifest(body)
        return AppUpdateCheck.decide(manifest, BuildConfig.VERSION_CODE)
    }
}

/**
 * The weekly automatic check (D-10): at most once per
 * [AppUpdateCheck.WEEKLY_INTERVAL_MS], from `App.onCreate`'s background scope.
 * When a newer build is published, ONE notification is posted per new version
 * (the dismissed-code bookkeeping suppresses repeats); tapping it opens the
 * release page in a browser.
 */
object AppUpdateWeeklyCheck {

    private const val CHANNEL_ID = "app_update"
    private const val NOTIFICATION_ID = 0xA0F1

    suspend fun runIfNeeded(
        context: Context,
        dataUtil: DataUtil,
        log: (String) -> Unit = {},
    ) {
        val now = System.currentTimeMillis()
        if (!AppUpdateCheck.shouldAutoCheck(dataUtil.getAppUpdateLastCheckAt(), now)) return
        dataUtil.setAppUpdateLastCheckAt(now)
        log("[UPDATE] weekly check running")

        val decision = AppUpdateChecker().check()
        val manifest = (decision as? AppUpdateDecision.UpdateAvailable)?.manifest ?: run {
            log("[UPDATE] weekly check: up to date or unknown; nothing to notify")
            return
        }
        if (manifest.versionCode <= dataUtil.getAppUpdateDismissedCode()) {
            log("[UPDATE] weekly check: version ${manifest.versionCode} already dismissed")
            return
        }
        dataUtil.setAppUpdateDismissedCode(manifest.versionCode)
        notifyUpdateAvailable(context, manifest)
        log("[UPDATE] weekly check: notified ${manifest.versionName} (${manifest.versionCode})")
    }

    private fun notifyUpdateAvailable(context: Context, manifest: AppUpdateManifest) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.update_check_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.update_check_notification_channel_desc)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        val openPage = Intent(Intent.ACTION_VIEW, Uri.parse(manifest.releasePageUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            manifest.versionCode,
            openPage,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = context.getString(R.string.update_check_notification_title)
        val text = context.getString(
            R.string.update_check_notification_body,
            manifest.versionName,
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_auto_mode)
            .setSubText(context.getString(R.string.app_name))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setColor(androidx.core.content.ContextCompat.getColor(context, R.color.colorPrimary))
            .setContentIntent(contentPendingIntent)
            .addAction(0, context.getString(R.string.update_check_open_page), contentPendingIntent)
            .setAutoCancel(true)
            .build()
        // BLOCK v1.0.76 audit fix: notify (and its eventual tap) must never
        // crash a device without a browser handler.
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }
}
