package com.phoneuse.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.assist.AssistVoiceActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Persistent draggable floating Nova orb (TYPE_ACCESSIBILITY_OVERLAY) that:
 * - Stays on screen after tasks complete (runs via Source.ASSIST so ReturnPolicy stays in place).
 * - Listens for "Hello Nova" ONLY while the screen is ON (automatically pauses on SCREEN_OFF).
 * - Can be dismissed via voice ("close floating ball"), dragged to bottom '×' target, or toggled.
 */
class FloatingBallController(private val service: PhoneUseAccessibilityService) {

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val powerManager = service.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val main = Handler(Looper.getMainLooper())

    private var ballView: FrameLayout? = null
    private var ballCore: TextView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var closeZoneView: FrameLayout? = null
    private var closeZoneParams: WindowManager.LayoutParams? = null

    private var recognizer: SpeechRecognizer? = null
    private var isListeningWake = false
    private var awaitingCommand = false
    private var screenReceiver: BroadcastReceiver? = null
    private var attached = false

    fun start() = onMain {
        if (attached) return@onMain
        attached = true
        registerScreenReceiver()
        if (_enabled.value && powerManager.isInteractive) {
            showBall()
            startWakeLoop()
        }
    }

    fun destroy() = onMain {
        attached = false
        stopWakeLoop()
        hideBall()
        hideCloseZone()
        screenReceiver?.let { runCatching { service.unregisterReceiver(it) } }
        screenReceiver = null
        if (activeInstance === this) activeInstance = null
    }

    internal fun onEnabledChanged(enabled: Boolean) = onMain {
        if (!attached) return@onMain
        if (enabled && powerManager.isInteractive) {
            showBall()
            if (_wakeWordEnabled.value) startWakeLoop()
        } else {
            stopWakeLoop()
            hideBall()
            hideCloseZone()
        }
    }

    internal fun onWakeChanged(enabled: Boolean) = onMain {
        if (!attached) return@onMain
        if (enabled && _enabled.value && powerManager.isInteractive) {
            startWakeLoop()
        } else {
            stopWakeLoop()
        }
        updateVisualState()
    }

    private fun registerScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        // Zero battery drain when screen is OFF
                        stopWakeLoop()
                        awaitingCommand = false
                        updateVisualState()
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        if (_enabled.value) {
                            showBall()
                            if (_wakeWordEnabled.value) startWakeLoop()
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            service.registerReceiver(receiver, filter)
        }
        screenReceiver = receiver
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBall() {
        if (ballView != null || !service.isConnectionLive()) return
        val density = service.resources.displayMetrics.density
        val sizePx = (52 * density).toInt()
        val (screenW, screenH) = screenSize()

        val core = TextView(service).apply {
            text = "✦"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E6111827"))
                setStroke((2.5f * density).toInt(), Color.parseColor("#38BDF8"))
            }
            elevation = 10 * density
        }

        val container = FrameLayout(service).apply {
            addView(core, FrameLayout.LayoutParams(sizePx, sizePx))
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - sizePx - (12 * density).toInt()
            y = (screenH * 0.42f).toInt()
            title = "Nova Floating Ball"
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        val slop = (10 * density)

        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        showCloseZone()
                    }
                    if (dragging) {
                        params.x = (initialX + dx).toInt().coerceIn(0, screenW - sizePx)
                        params.y = (initialY + dy).toInt().coerceIn(0, screenH - sizePx)
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val droppedOnClose = isOverCloseZone(params.x + sizePx / 2, params.y + sizePx / 2)
                        hideCloseZone()
                        if (droppedOnClose) {
                            setEnabled(false)
                        } else {
                            // Snap smoothly to nearest horizontal edge
                            params.x = if (params.x + sizePx / 2 < screenW / 2) {
                                (8 * density).toInt()
                            } else {
                                screenW - sizePx - (8 * density).toInt()
                            }
                            runCatching { wm.updateViewLayout(container, params) }
                        }
                    } else {
                        onBallTapped()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(container, params)
            ballView = container
            ballCore = core
            ballParams = params
            updateVisualState()
        }.onFailure {
            Log.w(TAG, "FloatingBall addView failed", it)
        }
    }

    private fun hideBall() {
        ballView?.let { runCatching { wm.removeView(it) } }
        ballView = null
        ballCore = null
        ballParams = null
    }

    private fun showCloseZone() {
        if (closeZoneView != null) return
        val density = service.resources.displayMetrics.density
        val sizePx = (60 * density).toInt()
        val label = TextView(service).apply {
            text = "×"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#DC2626"))
                setStroke((2 * density).toInt(), Color.WHITE)
            }
        }
        val frame = FrameLayout(service).apply {
            addView(label, FrameLayout.LayoutParams(sizePx, sizePx))
        }
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (48 * density).toInt()
        }
        runCatching {
            wm.addView(frame, params)
            closeZoneView = frame
            closeZoneParams = params
        }
    }

    private fun hideCloseZone() {
        closeZoneView?.let { runCatching { wm.removeView(it) } }
        closeZoneView = null
        closeZoneParams = null
    }

    private fun isOverCloseZone(cx: Int, cy: Int): Boolean {
        val density = service.resources.displayMetrics.density
        val (w, h) = screenSize()
        val targetX = w / 2
        val targetY = h - (78 * density).toInt()
        return abs(cx - targetX) < (56 * density) && abs(cy - targetY) < (56 * density)
    }

    private fun onBallTapped() {
        if (AppGraph.runner.running.value) {
            AppGraph.runner.stop()
            return
        }
        stopWakeLoop()
        try {
            service.startActivity(
                Intent(service, AssistVoiceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
        } catch (e: Exception) {
            Log.w(TAG, "AssistVoiceActivity launch failed", e)
        }
        // Resume passive wake-word after sheet settles
        main.postDelayed({
            if (_enabled.value && _wakeWordEnabled.value && powerManager.isInteractive) startWakeLoop()
        }, 4500L)
    }

    /** Lightweight Screen-On "Hello Nova" passive speech loop. */
    private fun startWakeLoop() {
        if (isListeningWake || !_enabled.value || !_wakeWordEnabled.value) return
        if (!powerManager.isInteractive) return
        if (AppGraph.runner.running.value) {
            main.postDelayed({ startWakeLoop() }, 1500L)
            return
        }
        if (ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(service)) return

        try {
            val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(service).also {
                it.setRecognitionListener(wakeListener)
                recognizer = it
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            isListeningWake = true
            updateVisualState()
            sr.startListening(intent)
        } catch (e: Exception) {
            isListeningWake = false
            Log.w(TAG, "Wake listener start error", e)
        }
    }

    private fun stopWakeLoop() {
        isListeningWake = false
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
        updateVisualState()
    }

    private val wakeListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            isListeningWake = false
            awaitingCommand = false
            updateVisualState()
            if (_enabled.value && _wakeWordEnabled.value && powerManager.isInteractive) {
                val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 450L
                main.postDelayed({ startWakeLoop() }, backoff)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val heard = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.lowercase() ?: return
            if (!awaitingCommand && containsWakeWord(heard)) {
                awaitingCommand = true
                updateVisualState()
            }
        }

        override fun onResults(results: Bundle?) {
            isListeningWake = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = matches.firstOrNull()?.trim().orEmpty()
            val lower = best.lowercase()

            if (awaitingCommand || containsWakeWord(lower)) {
                val command = stripWakeWord(best)
                awaitingCommand = false
                updateVisualState()
                if (command.isNotBlank()) {
                    // Fires through LocalFastPath first (0 credits), then LLM with Source.ASSIST (stays on screen!)
                    AppGraph.runner.send(null, command, Source.ASSIST)
                } else {
                    // User only said "Hello Nova" -> open instant voice sheet for full command
                    onBallTapped()
                    return
                }
            }
            if (_enabled.value && _wakeWordEnabled.value && powerManager.isInteractive) {
                main.postDelayed({ startWakeLoop() }, 600L)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun containsWakeWord(lower: String): Boolean =
        WAKE_WORDS.any { lower.contains(it) }

    private fun stripWakeWord(raw: String): String {
        var out = raw.trim()
        for (w in WAKE_WORDS) {
            val idx = out.lowercase().indexOf(w)
            if (idx >= 0) {
                out = out.removeRange(idx, idx + w.length).trim(' ', ',', '.', '!', '?')
                break
            }
        }
        return out
    }

    private fun updateVisualState() {
        val core = ballCore ?: return
        val density = service.resources.displayMetrics.density
        val strokeColor = when {
            awaitingCommand -> Color.parseColor("#22C55E") // Bright green when "Hello Nova" triggered
            isListeningWake -> Color.parseColor("#38BDF8") // Cyan glow when passive wake-word active
            else -> Color.parseColor("#94A3B8") // Muted silver when tap-only
        }
        core.text = if (awaitingCommand) "🎙" else "✦"
        core.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E6111827"))
            setStroke((2.5f * density).toInt(), strokeColor)
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    companion object {
        private const val TAG = "NovaBall"
        private val WAKE_WORDS = listOf("hello nova", "hey nova", "hi nova", "ok nova")

        @Volatile
        internal var activeInstance: FloatingBallController? = null

        private val _enabled = MutableStateFlow(true)
        val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

        private val _wakeWordEnabled = MutableStateFlow(true)
        val wakeWordEnabled: StateFlow<Boolean> = _wakeWordEnabled.asStateFlow()

        fun setEnabled(value: Boolean) {
            _enabled.value = value
            activeInstance?.onEnabledChanged(value)
        }

        fun setWakeWordEnabled(value: Boolean) {
            _wakeWordEnabled.value = value
            activeInstance?.onWakeChanged(value)
        }
    }
}
