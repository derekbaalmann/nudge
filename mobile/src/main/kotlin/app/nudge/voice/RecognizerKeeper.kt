package app.nudge.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import app.nudge.data.Store

/**
 * Keeps Parakeet as Android's system speech recognizer. Android resets the choice back to the
 * default after a reboot, or when Nudge is force-stopped or updated, so Nudge puts it back
 * whenever it starts and whenever it sees the setting change.
 *
 * Needs WRITE_SECURE_SETTINGS, which only adb can grant
 * (`tools/install.ps1 -SystemRecognizer` does it). Without it, this does nothing.
 */
object RecognizerKeeper {
    private const val TAG = "NudgeRecognizer"
    private const val KEY = "voice_recognition_service"

    fun ours(context: Context) = "${context.packageName}/${ParakeetRecognitionService::class.java.name}"

    fun canKeep(context: Context) =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun isOurs(context: Context): Boolean {
        val cur = runCatching { Settings.Secure.getString(context.contentResolver, KEY) }.getOrNull() ?: return false
        return cur == ours(context) || cur == "${context.packageName}/.voice.ParakeetRecognitionService"
    }

    /** Puts Parakeet back if the user wants it, we're allowed to, and something switched it away. */
    fun ensure(context: Context) {
        if (!Store.settings.value.keepParakeetRecognizer || !canKeep(context) || isOurs(context)) return
        runCatching { Settings.Secure.putString(context.contentResolver, KEY, ours(context)) }
            .onSuccess { Log.i(TAG, "restored Parakeet as the system speech recognizer") }
            .onFailure { Log.w(TAG, "couldn't restore the recognizer: ${it.message}") }
    }

    private var observer: ContentObserver? = null

    /** While Nudge is running, notice when the setting is changed and put it back. */
    fun watch(context: Context) {
        if (observer != null || !canKeep(context)) return
        val app = context.applicationContext
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // Let Android finish whatever it's doing first.
                Handler(Looper.getMainLooper()).postDelayed({ ensure(app) }, 2_000)
            }
        }
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY), false, o)
        observer = o
    }
}
