package app.nudge.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * "Nudge voice typing" on the watch: pick it as the keyboard when replying, talk, and the text
 * from the phone's Parakeet model is typed in. Then it switches back to the previous keyboard.
 */
class WatchVoiceIme : InputMethodService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: WatchDictation? = null
    private var job: Job? = null

    private lateinit var status: TextView
    private lateinit var wave: WatchWaveformView
    private lateinit var done: Button

    override fun onCreate() {
        super.onCreate()
        WatchData.load(this)
        scope.launch { WatchData.refresh(this@WatchVoiceIme) }
    }

    override fun onDestroy() {
        session?.release()
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
        }
        wave = WatchWaveformView(this, Color.parseColor("#E5484D"))
        done = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Color.parseColor("#E5484D")) }
            stateListAnimator = null
            setOnClickListener { onDone() }
        }
        val keyboard = TextView(this).apply {
            text = "Keyboard"
            setTextColor(Color.parseColor("#BBBBBB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener { stopListening(); switchBack() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(28), dp(24), dp(28), dp(16))
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(10); bottomMargin = dp(10) })
            addView(done, LinearLayout.LayoutParams(dp(120), dp(52)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(keyboard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (session == null) listen()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopListening()
        super.onFinishInputView(finishingInput)
    }

    private fun listen() {
        stopListening()
        if (WatchDictation.debugWav(this) == null &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            show("Open Nudge on the watch once and allow the microphone", "Try again")
            return
        }
        val d = WatchDictation(this)
        session = d
        d.start(scope)
        wave.watch(d.recorder.level)
        val secs = WatchData.state.value.dictationSilenceMs / 1000f
        show("Listening… pause ${if (secs % 1f == 0f) secs.toInt().toString() else secs.toString()} s or tap Done", "Done")
        runCatching { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)) }

        job = scope.launch {
            d.recorder.recording.first { !it }
            if (session !== d) return@launch
            wave.watch(null)
            show("Working on it…", null)
            val outcome = d.finish()
            if (session !== d) return@launch
            session = null
            d.release()
            when (outcome) {
                is WatchDictation.Outcome.Text -> { insert(outcome.text); switchBack() }
                WatchDictation.Outcome.NothingHeard -> show("Didn't catch that", "Try again")
                WatchDictation.Outcome.NoPhone -> {
                    show("Phone not reachable. Voice typing needs your phone nearby.", "Try again")
                    delay(4_000)
                    if (session == null) switchBack()
                }
            }
        }
    }

    /** Done: stop now and type it. Try again: start over. */
    private fun onDone() {
        val d = session
        if (d == null) { listen(); return }
        if (d.recorder.recording.value) d.recorder.cancel() // ends recording; the job finishes it
    }

    private fun stopListening() {
        job?.cancel(); job = null
        session?.release(); session = null
        if (::wave.isInitialized) wave.watch(null)
    }

    private fun insert(text: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)
        val sep = if (!before.isNullOrEmpty() && !before.last().isWhitespace()) " " else ""
        ic.commitText(sep + text, 1)
    }

    /** Back to the keyboard used before; if Nudge is the default there's none, so go to the next one. */
    private fun switchBack() {
        if (!switchToPreviousInputMethod() && !switchToNextInputMethod(false)) requestHideSelf(0)
    }

    private fun show(message: String, doneText: String?) {
        if (!::status.isInitialized) return
        status.text = message
        done.visibility = if (doneText == null) View.INVISIBLE else View.VISIBLE
        if (doneText != null) done.text = doneText
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

/** Scrolling loudness bars for the watch's plain-View keyboard. */
class WatchWaveformView(context: Context, private val color: Int) : View(context) {
    private val bars = 20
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
            val h = (height * (0.08f + 0.92f * history[i])).coerceAtMost(height.toFloat())
            paint.color = color
            paint.alpha = (255 * (0.35f + 0.65f * (i + 1) / bars)).toInt()
            val x = i * gap + (gap - w) / 2
            rect.set(x, (height - h) / 2, x + w, (height + h) / 2)
            canvas.drawRoundRect(rect, w / 2, w / 2, paint)
        }
    }
}
