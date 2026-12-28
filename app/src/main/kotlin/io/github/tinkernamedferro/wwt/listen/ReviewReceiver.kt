package io.github.tinkernamedferro.wwt.listen

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.tinkernamedferro.wwt.App
import wwt.data.Kind

/** "That was me" / "Not me" on a notification. */
class ReviewReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        val word = intent.getStringExtra(EXTRA_WORD) ?: return
        val me = intent.action == ACTION_ME
        App.of(context).dataset(word).update(id) {
            it.copy(kind = if (me) Kind.WAKE else Kind.SPEECH, reviewed = true)
        }
        context.getSystemService(NotificationManager::class.java).cancel(id, ASK_NOTIFICATION)
    }

    companion object {
        const val ACTION_ME = "me"
        const val ACTION_NOT_ME = "not_me"
        const val EXTRA_ID = "id"
        const val EXTRA_WORD = "word"
        const val ASK_NOTIFICATION = 10
    }
}
