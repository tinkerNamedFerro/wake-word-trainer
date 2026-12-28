package io.github.tinkernamedferro.wwt

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * What a wake word detector can be told to open. Loaders such as LibreWakeWord
 * only offer apps with a voice-command entry; this one is offered to them and
 * passes on to whichever app was chosen here, including apps without one.
 */
class OpenAppActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val chosen = chosen(this)
        val launch = chosen?.let { packageManager.getLaunchIntentForPackage(it) }
        if (launch != null) {
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            Toast.makeText(this, "Choose an app to open in Wake Word Trainer, Setup tab", Toast.LENGTH_LONG).show()
        }
        finish()
    }

    companion object {
        private const val CLAUDE_DUET = "com.anthropic.aibo"

        /** The chosen app's package; Claude Duet until something else is picked. */
        fun chosen(context: Context): String? =
            App.of(context).settings.openPackage
                ?: CLAUDE_DUET.takeIf { context.packageManager.getLaunchIntentForPackage(it) != null }
    }
}
