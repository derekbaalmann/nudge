package app.nudge.speech

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Records the mic until [stop], then transcribes the whole recording once with [Asr].
 * Only a loudness level is exposed while recording (for the waveform), never partial text.
 *
 * Reminders record until the user taps stop. Dictation passes [autoStopSilenceMs] to also
 * finish on its own after that much quiet following speech, and [noSpeechTimeoutMs] to give
 * up when nothing is said at all.
 */
class VoiceCapture(
    private val context: Context,
    /** Debug builds only: play this 16 kHz mono WAV instead of the mic, in real time. */
    private val testWav: java.io.File? = null,
    private val autoStopSilenceMs: Long? = null,
    private val noSpeechTimeoutMs: Long? = null,
    /** Who the recording is attributed to: a recognition service records for its calling app. */
    private val recordContext: Context = context,
    private val onSpeechStart: () -> Unit = {},
) {
    /** 0..1 loudness, updated every 50 ms while recording. */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    /** False once recording has ended (stopped, timed out on silence, or cancelled). */
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    @Volatile private var running = false
    @Volatile private var cancelled = false
    private val result = CompletableDeferred<String>()

    fun hasPermission() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        if (testWav == null && !hasPermission()) { _error.value = "Microphone permission needed"; result.complete(""); return }
        running = true
        _recording.value = true
        thread(name = "nudge-mic", priority = Thread.MAX_PRIORITY) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val fake = testWav?.takeIf { it.exists() }?.readBytes()?.let { b ->
                val pcm = java.nio.ByteBuffer.wrap(b, 44, b.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                ShortArray(pcm.remaining()).also { pcm.get(it) }
            }
            var fakePos = 0
            val record = if (fake != null) null else try {
                AudioRecord.Builder()
                    .setContext(recordContext)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(Asr.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(
                        maxOf(
                            AudioRecord.getMinBufferSize(Asr.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                            Asr.SAMPLE_RATE,
                        ),
                    )
                    .build()
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (t: Throwable) {
                Log.e("NudgeMic", "AudioRecord failed", t); null
            }
            if (fake == null && record == null) {
                _error.value = "Couldn't open the microphone"
                running = false
                _recording.value = false
                result.complete("")
                return@thread
            }
            record?.startRecording()
            // Pause music/videos while listening; they resume when we let go below.
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener { }
                .build()
            val audio = context.getSystemService(AudioManager::class.java)
            runCatching { audio?.requestAudioFocus(focus) }

            val chunk = ShortArray(Asr.SAMPLE_RATE / 20) // 50 ms
            val chunkMs = 50L
            val all = ArrayList<FloatArray>()
            // Endpointing (dictation only): learn the room's noise for 300 ms, then call it speech
            // when it's clearly louder than that.
            var elapsed = 0L
            var noise = 0.0
            var noiseChunks = 0
            var heardSpeech = false
            var quietMs = 0L
            try {
                while (running) {
                    val n = if (record != null) record.read(chunk, 0, chunk.size) else {
                        Thread.sleep(50)
                        val take = minOf(chunk.size, fake!!.size - fakePos).coerceAtLeast(0)
                        fake.copyInto(chunk, 0, fakePos, fakePos + take)
                        chunk.fill(0, take, chunk.size)
                        fakePos += take
                        chunk.size
                    }
                    if (n <= 0) continue
                    val f = FloatArray(n)
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = chunk[i] / 32768f
                        f[i] = v; sum += v * v
                    }
                    all += f
                    val rms = sqrt(sum / n)
                    _level.value = (rms * 8).toFloat().coerceIn(0f, 1f)
                    elapsed += chunkMs

                    if (autoStopSilenceMs == null && noSpeechTimeoutMs == null) continue
                    if (elapsed <= 300) { noise += rms; noiseChunks++; continue }
                    val floor = if (noiseChunks > 0) noise / noiseChunks else 0.0
                    val speech = rms > maxOf(floor * 3.0, 0.01)
                    if (speech) {
                        if (!heardSpeech) { heardSpeech = true; onSpeechStart() }
                        quietMs = 0
                    } else if (heardSpeech) {
                        quietMs += chunkMs
                        if (autoStopSilenceMs != null && quietMs >= autoStopSilenceMs) break
                    } else if (noSpeechTimeoutMs != null && elapsed >= noSpeechTimeoutMs) {
                        cancelled = true // nothing was said
                        break
                    }
                }
            } finally {
                running = false
                record?.stop()
                record?.release()
                runCatching { audio?.abandonAudioFocusRequest(focus) }
                _level.value = 0f
                _recording.value = false
            }
            if (cancelled) { result.complete(""); return@thread }

            val samples = FloatArray(all.sumOf { it.size })
            var o = 0
            all.forEach { it.copyInto(samples, o); o += it.size }
            val text = Asr.transcribe(context, samples)
            if (text == null) _error.value = "Speech model isn't installed. Run tools/install.ps1 on the PC."
            result.complete(text ?: "")
        }
    }

    /** Stops recording (if it hasn't ended on its own) and returns what was said. */
    suspend fun stop(): String {
        running = false
        return result.await()
    }

    /** Waits for the result without stopping: for when auto-stop ends it. */
    suspend fun await(): String = result.await()

    /** Stops without transcribing. */
    fun cancel() { cancelled = true; running = false }
}
