package app.nudge.wear

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Answers android.speech.action.RECOGNIZE_SPEECH on the watch: listens, has the phone's
 * Parakeet transcribe it, and returns the text to the app that asked.
 */
class WatchVoiceInputActivity : ComponentActivity() {

    private var session by mutableStateOf<WatchDictation?>(null)
    private var message by mutableStateOf("Listening…")
    private var finished = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listen() else finishWith(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WatchData.load(this)
        intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT)?.let { message = it }
        if (WatchDictation.debugWav(this) != null ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) listen() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        setContent { MaterialTheme { Screen() } }
    }

    private fun listen() {
        val d = WatchDictation(this)
        session = d
        d.start(lifecycleScope)
        lifecycleScope.launch {
            d.recorder.recording.first { !it }
            message = "Working on it…"
            val outcome = d.finish()
            d.release()
            when (outcome) {
                is WatchDictation.Outcome.Text -> finishWith(outcome.text)
                WatchDictation.Outcome.NothingHeard -> finishWith(null)
                WatchDictation.Outcome.NoPhone -> { message = "Phone not reachable"; kotlinx.coroutines.delay(2_000); finishWith(null) }
            }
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
        if (!isChangingConfigurations && !finished) { session?.release(); finishWith(null) }
    }

    @androidx.compose.runtime.Composable
    private fun Screen() {
        val d = session
        val recording = d?.recorder?.recording?.collectAsState()?.value ?: true
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Column(
                Modifier.padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(message, color = Color.White, textAlign = TextAlign.Center)
                if (d != null && recording) Waveform(d.recorder.level, Red, Modifier.fillMaxWidth().height(52.dp))
                if (recording) Button(
                    onClick = { d?.recorder?.cancel() },
                    colors = ButtonDefaults.buttonColors(backgroundColor = Red),
                ) { Text("Done", color = Color.White) }
            }
        }
    }
}
