package app.nudge.voice

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.nudge.data.Store
import app.nudge.speech.Asr
import app.nudge.speech.VoiceCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * "Nudge voice typing": a voice-only keyboard. Keyboards with a voice key (FUTO: Settings ›
 * Voice Input › pick Nudge) switch to it; it listens straight away, types what you said into
 * the field, and switches back. Uses the same Parakeet model as reminders.
 */
class NudgeVoiceIme : InputMethodService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var capture: VoiceCapture? = null
    private var job: Job? = null

    private lateinit var status: TextView
    private lateinit var wave: WaveformView
    private lateinit var done: Button
    private lateinit var keyboard: Button

    private val dark get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Asr.warmUp(this)
    }

    override fun onDestroy() {
        capture?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val fg = if (dark) Color.WHITE else Color.parseColor("#1F1A16")
        val bg = if (dark) Color.parseColor("#1B1916") else Color.parseColor("#F7F2EC")
        val accent = Color.parseColor("#E5484D")

        status = TextView(this).apply {
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }
        wave = WaveformView(this, accent)
        keyboard = pill("Keyboard", fill = if (dark) Color.parseColor("#34302B") else Color.parseColor("#E6DED5"), text = fg) {
            stopListening(); switchBack()
        }
        done = pill("Done", fill = accent, text = Color.WHITE) { finishNow() }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(keyboard, LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginEnd = dp(10) })
            addView(done, LinearLayout.LayoutParams(0, dp(56), 2f))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(84)).apply { topMargin = dp(8); bottomMargin = dp(12) })
            addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (capture == null) listen()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // Keyboard closed or switched away mid-dictation: drop it.
        stopListening()
        super.onFinishInputView(finishingInput)
    }

    private fun listen() {
        stopListening()
        if (debugWav() == null && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            show("Open the Nudge app once and allow the microphone.", doneText = "Try again")
            return
        }
        val silence = Store.settings.value.dictationSilenceMs.toLong()
        val c = VoiceCapture(this, debugWav(), autoStopSilenceMs = silence, noSpeechTimeoutMs = silence + 7_000)
        capture = c
        c.start()
        wave.watch(c.level)
        show("Listening… pause ${fmt(silence)} or tap Done", doneText = "Done")
        runCatching { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)) }

        job = scope.launch {
            launch { c.recording.first { !it }; if (capture === c) show("Working on it…", doneText = null) }
            val text = c.await()
            if (capture !== c) return@launch
            capture = null
            wave.watch(null)
            if (text.isBlank()) {
                show(c.error.value ?: "Didn't catch that.", doneText = "Try again")
                return@launch
            }
            insert(text)
            switchBack()
        }
    }

    /** Done: stop now and type it; Try again: start over. */
    private fun finishNow() {
        val c = capture
        if (c == null) { listen(); return }
        if (c.recording.value) scope.launch { c.stop() }
    }

    private fun stopListening() {
        job?.cancel(); job = null
        capture?.cancel(); capture = null
        if (::wave.isInitialized) wave.watch(null)
    }

    private fun insert(text: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)
        val sep = if (!before.isNullOrEmpty() && !before.last().isWhitespace()) " " else ""
        ic.commitText(sep + text.trim(), 1)
    }

    private fun switchBack() {
        if (!switchToPreviousInputMethod()) requestHideSelf(0)
    }

    private fun show(message: String, doneText: String?) {
        if (!::status.isInitialized) return
        status.text = message
        done.visibility = if (doneText == null) View.INVISIBLE else View.VISIBLE
        if (doneText != null) done.text = doneText
    }

    /** Debug builds only: dictate from files/ime_test.wav instead of the mic, for automated tests. */
    private fun debugWav(): java.io.File? {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return java.io.File(getExternalFilesDir(null), "ime_test.wav").takeIf { it.exists() }
    }

    private fun fmt(ms: Long) = if (ms % 1000 == 0L) "${ms / 1000} s" else "%.1f s".format(ms / 1000f)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pill(label: String, fill: Int, text: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = label
        isAllCaps = false
        setTextColor(text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(fill) }
        stateListAnimator = null
        setOnClickListener { onClick() }
    }
}

/** Scrolling loudness bars, like the capture screen's, for a plain-View keyboard. */
class WaveformView(context: Context, private val color: Int) : View(context) {
    private val bars = 32
    private val history = FloatArray(bars)
    private var level: StateFlow<Float>? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val tick = object : Runnable {
        override fun run() {
            val l = level ?: return
            System.arraycopy(history, 1, history, 0, bars - 1)
            history[bars - 1] = l.value
            invalidate()
            postDelayed(this, 50)
        }
    }

    fun watch(flow: StateFlow<Float>?) {
        removeCallbacks(tick)
        level = flow
        if (flow == null) history.fill(0f) else post(tick)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val gap = width / bars.toFloat()
        val w = gap * 0.55f
        for (i in 0 until bars) {
            val h = (height * (0.06f + 0.94f * history[i])).coerceAtMost(height.toFloat())
            paint.color = color
            paint.alpha = (255 * (0.35f + 0.65f * (i + 1) / bars)).toInt()
            val x = i * gap + (gap - w) / 2
            rect.set(x, (height - h) / 2, x + w, (height + h) / 2)
            canvas.drawRoundRect(rect, w / 2, w / 2, paint)
        }
    }
}
