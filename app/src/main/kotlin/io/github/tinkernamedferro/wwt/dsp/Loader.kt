package io.github.tinkernamedferro.wwt.dsp

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import io.github.tinkernamedferro.wwt.App
import io.github.tinkernamedferro.wwt.Settings
import io.github.tinkernamedferro.wwt.model.Model

/**
 * Hands a model to the app that runs it on the DSP (a LibreWakeWord fork). That
 * app does the loading and asks for its own confirmation; this one never
 * touches the DSP or Shizuku itself.
 */
object Loader {
    const val LOAD = "org.librewakeword.action.LOAD_MODEL"
    const val RESTORE = "org.librewakeword.action.RESTORE_STOCK"
    const val SHIZUKU = "moe.shizuku.privileged.api"

    private fun packageName(context: Context) = App.of(context).settings.loaderPackage

    fun installed(context: Context, name: String = packageName(context)): Boolean =
        runCatching { context.packageManager.getPackageInfo(name, 0) }.isSuccess

    /** True if the installed loader can be driven from here. */
    fun canDrive(context: Context): Boolean =
        context.packageManager.resolveActivity(Intent(LOAD).setPackage(packageName(context)), 0) != null

    fun loadIntent(context: Context, model: Model): Intent {
        val authority = "${context.packageName}.files"
        val tflite = FileProvider.getUriForFile(context, authority, model.tflite)
        val json = FileProvider.getUriForFile(context, authority, model.json)
        return Intent(LOAD)
            .setPackage(packageName(context))
            .putExtra("model", tflite)
            .putExtra("manifest", json)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("model", tflite).apply { addItem(ClipData.Item(json)) } }
    }

    fun restoreIntent(context: Context): Intent = Intent(RESTORE).setPackage(packageName(context))

    /** Folder in Download/ that exported models go to, one folder each. */
    const val FOLDER = "wake-models"

    /**
     * Writes the model and its json for the loader's "Add microWakeWord model".
     * Each model has a folder of its own holding just the pair, with matching
     * names; exporting it again replaces them. Returns the two paths.
     */
    fun saveToDownloads(context: Context, model: Model, word: String): List<String> {
        val base = "${Settings.slug(word)}-${model.name}"
        val folder = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/$base/"
        val manifest = requireNotNull(model.manifest) { "the model's json file is unreadable" }
        val json = manifest.copy(model = "$base.tflite").toJson().toByteArray()
        return listOf(
            write(context, folder, "$base.tflite", "application/octet-stream", model.tflite.readBytes()),
            // anything but the json type makes a second copy "name.json (1)", which is no .json file
            write(context, folder, "$base.json", "application/json", json),
        ).map { "$folder$it" }
    }

    private fun write(context: Context, folder: String, name: String, type: String, bytes: ByteArray): String {
        val resolver = context.contentResolver
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // only files this app wrote can be found and removed here
        resolver.delete(
            downloads,
            "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
            arrayOf(name, folder),
        )
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, type)
            put(MediaStore.Downloads.RELATIVE_PATH, folder)
        }
        val uri = requireNotNull(resolver.insert(downloads, values)) { "cannot write to Download" }
        resolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
        // if someone else's file has the name, the system picks another: report the real one
        return resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: name
    }

    /** What is known about running custom models on this phone's DSP. */
    fun deviceSupport(): Pair<Boolean, String> = when {
        Build.VERSION.SDK_INT < 33 -> false to "Loading onto the DSP needs Android 13 or newer."
        Build.MODEL == "Pixel 8a" -> true to "Pixel 8a: the loader's author has run custom models on its DSP."
        Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL.startsWith("Pixel") ->
            true to "${Build.MODEL}: not verified yet. Try a known model first; nothing is flashed, a reboot undoes it."
        else -> false to "${Build.MANUFACTURER} ${Build.MODEL}: only Google Pixel DSPs are known to take custom models."
    }
}
