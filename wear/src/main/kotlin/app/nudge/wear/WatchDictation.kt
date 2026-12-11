package app.nudge.wear

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import app.nudge.core.Paths
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/**
 * One voice-typing session on the watch: records, streams the audio to the phone while you
 * talk, and gets back the text Parakeet heard. The watch runs no model itself.
 */
class WatchDictation(private val context: Context) {

    sealed interface Outcome {
        data class Text(val text: String) : Outcome
        data object NothingHeard : Outcome
        data object NoPhone : Outcome
    }

    private val id = UUID.randomUUID().toString()
    private val reply = CompletableDeferred<String>()
    private var openLink: Job? = null
    private val listener = MessageClient.OnMessageReceivedListener { e ->
        if (e.path != Paths.DICTATION) return@OnMessageReceivedListener
        val body = e.data.decodeToString()
        if (body.substringBefore('\n') == id) reply.complete(body.substringAfter('\n', ""))
    }

    val recorder: WatchRecorder = run {
        val silence = WatchData.state.value.dictationSilenceMs.toLong()
        WatchRecorder(context, debugWav(context), autoStopSilenceMs = silence, noSpeechTimeoutMs = silence + 7_000)
    }

    /** Starts listening right away and opens the link to the phone alongside. */
    fun start(scope: CoroutineScope) {
        Wearable.getMessageClient(context).addListener(listener)
        recorder.start()
        openLink = scope.launch {
            try {
                val node = WatchData.phoneNode(context) ?: return@launch
                val channels = Wearable.getChannelClient(context)
                val ch = channels.openChannel(node, "${Paths.DICTATE_STREAM}/$id").await()
                recorder.attach(channels.getOutputStream(ch).await())
            } catch (t: Throwable) {
                Log.w("NudgeDictation", "no link to phone: ${t.message}")
            }
        }
    }

    /** Ends recording (if it hasn't ended on its own) and waits for the phone's text. */
    suspend fun finish(): Outcome {
        withTimeoutOrNull(4_000) { openLink?.join() }
        recorder.stop()
        if (!recorder.heardSpeech) return Outcome.NothingHeard
        if (!recorder.streamedOk()) return Outcome.NoPhone
        val text = withTimeoutOrNull(15_000) { reply.await() } ?: return Outcome.NoPhone
        return if (text.isBlank()) Outcome.NothingHeard else Outcome.Text(text.trim())
    }

    fun release() {
        recorder.cancel()
        openLink?.cancel()
        Wearable.getMessageClient(context).removeListener(listener)
    }

    companion object {
        /** Debug builds only: dictate from files/ime_test.wav instead of the mic, for automated tests. */
        fun debugWav(context: Context): File? {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
            return File(context.getExternalFilesDir(null), "ime_test.wav").takeIf { it.exists() }
        }
    }
}
