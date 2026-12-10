package app.nudge.voice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import app.nudge.capture.Waveform
import app.nudge.data.Store
import app.nudge.speech.Asr
import app.nudge.speech.VoiceCapture
import app.nudge.ui.NudgeTheme
import kotlinx.coroutines.launch

/**
 * Answers android.speech.action.RECOGNIZE_SPEECH (apps that ask for "speak now" and wait for
 * text). Listens with the same pause rule as voice typing, plus a Done button.
 */
class VoiceInputActivity : ComponentActivity() {

    private var capture by mutableStateOf<VoiceCapture?>(null)
    private var message by mutableStateOf("Listening…")
    private var finished = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listen() else finishWith(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Asr.warmUp(this)
        intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT)?.let { message = it }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        setContent { NudgeTheme { Panel() } }
    }

    private fun listen() {
        val silence = Store.settings.value.dictationSilenceMs.toLong()
        val c = VoiceCapture(this, autoStopSilenceMs = silence, noSpeechTimeoutMs = silence + 7_000)
        capture = c
        c.start()
        lifecycleScope.launch {
            val text = c.await()
            finishWith(text.ifBlank { null })
        }
    }

    private fun finishWith(text: String?) {
        if (finished) return
        finished = true
        if (text == null) setResult(Activity.RESULT_CANCELED)
        else setResult(Activity.RESULT_OK, Intent().apply {
            putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text))
            putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, floatArrayOf(1f))
        })
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !finished) { capture?.cancel(); finishWith(null) }
    }

    @androidx.compose.runtime.Composable
    private fun Panel() {
        val c = capture
        val recording = c?.recording?.collectAsState()?.value ?: true
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.BottomCenter) {
            Card(Modifier.fillMaxWidth().padding(12.dp).navigationBarsPadding(), shape = RoundedCornerShape(28.dp)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (recording) message else "Working on it…", style = MaterialTheme.typography.titleMedium)
                    if (c != null) Waveform(c.level, MaterialTheme.colorScheme.error, Modifier.fillMaxWidth().height(80.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { capture?.cancel(); finishWith(null) },
                            modifier = Modifier.weight(1f).height(54.dp)) { Text("Cancel") }
                        Button(onClick = { capture?.let { lifecycleScope.launch { it.stop() } } },
                            enabled = recording, modifier = Modifier.weight(2f).height(54.dp)) { Text("Done") }
                    }
                }
            }
        }
    }
}
