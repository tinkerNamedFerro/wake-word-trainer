package io.github.tinkernamedferro.wwt

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.tinkernamedferro.wwt.ui.MainActivity

/** "1.2 · build 26010112 · built 1 Jan 2026 12:00" */
val VERSION = "${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE} · built ${BuildConfig.BUILT_AT}"

/** Says so on the phone whenever a new build has been installed. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val news = context.getString(R.string.whats_new)
        val notification = Notification.Builder(context, App.CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.icon)
            .setContentTitle("Updated to ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
            .setContentText(news)
            .setStyle(Notification.BigTextStyle().bigText("$news\nBuilt ${BuildConfig.BUILT_AT}."))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification)
    }

    private companion object {
        const val NOTIFICATION = 4
    }
}
