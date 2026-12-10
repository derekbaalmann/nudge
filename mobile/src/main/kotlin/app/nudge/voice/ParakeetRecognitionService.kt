package app.nudge.voice

import android.Manifest
import android.content.ContextParams
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import app.nudge.data.Store
import app.nudge.speech.Asr
import app.nudge.speech.VoiceCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Parakeet as Android's speech recognizer, for apps that use SpeechRecognizer. It becomes the
 * system's choice once `voice_recognition_service` points here (see README).
 */
class ParakeetRecognitionService : RecognitionService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var capture: VoiceCapture? = null
    private var job: Job? = null

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Asr.warmUp(this)
    }

    override fun onStartListening(intent: Intent, cb: Callback) {
        capture?.cancel(); job?.cancel()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            safe { cb.error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
            return
        }
        // Record on behalf of the calling app, which Android 12+ requires for a bound service.
        val recordAs = createContext(
            ContextParams.Builder().setNextAttributionSource(cb.callingAttributionSource).build(),
        )
        val silence = intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0L)
            .takeIf { it > 0 } ?: Store.settings.value.dictationSilenceMs.toLong()
        val c = VoiceCapture(
            this,
            testWav = debugWav(),
            autoStopSilenceMs = silence,
            noSpeechTimeoutMs = silence + 7_000,
            recordContext = recordAs,
            onSpeechStart = { safe { cb.beginningOfSpeech() } },
        )
        capture = c
        safe { cb.readyForSpeech(Bundle()) }
        c.start()
        job = scope.launch {
            // Loudness in the rough -2..10 range listener UIs expect.
            launch { while (isActive && c.recording.value) { safe { cb.rmsChanged(c.level.value * 12f - 2f) }; delay(100) } }
            launch { c.recording.first { !it }; safe { cb.endOfSpeech() } }
            val text = c.await()
            if (capture !== c) return@launch
            capture = null
            when {
                text.isNotBlank() -> safe {
                    cb.results(Bundle().apply {
                        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
                        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(1f))
                    })
                }
                c.error.value?.contains("microphone") == true -> safe { cb.error(SpeechRecognizer.ERROR_AUDIO) }
                c.error.value != null -> safe { cb.error(SpeechRecognizer.ERROR_SERVER) }
                else -> safe { cb.error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }
            }
        }
    }

    /** Caller says it's done talking: finish and transcribe what we have. */
    override fun onStopListening(cb: Callback) {
        capture?.let { c -> scope.launch { c.stop() } }
    }

    override fun onCancel(cb: Callback) {
        capture?.cancel(); capture = null
        job?.cancel()
    }

    override fun onDestroy() {
        capture?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** Debug builds only: listen to files/ime_test.wav instead of the mic, for automated tests. */
    private fun debugWav(): java.io.File? {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return java.io.File(getExternalFilesDir(null), "ime_test.wav").takeIf { it.exists() }
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: Exception) { Log.d("NudgeRecognizer", "caller went away: ${e.message}") }
    }
}
