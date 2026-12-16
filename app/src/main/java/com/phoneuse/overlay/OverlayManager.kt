package com.phoneuse.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ThemeMode
import com.phoneuse.assist.AssistVoiceActivity
import com.phoneuse.assist.VoiceBridge
import com.phoneuse.screen.Bounds
import com.phoneuse.service.OverlayHooks
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.chat.PanelDraft
import com.phoneuse.ui.theme.PhoneUseTheme
import com.phoneuse.ui.theme.isDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Three accessibility-overlay windows, bottom to top: touch blocker, border glow, steering dock.
 * All window mutations happen on the main thread.
 */
class OverlayManager(private val service: PhoneUseAccessibilityService) : OverlayHooks, CardSink {

    override val state = MutableStateFlow(AgentUiState())

    /** Bumped to ask the dock to drop text-field focus; the dock clears focus on every change. */
    private val focusClears = MutableStateFlow(0)

    var onStop: () -> Unit = {}
    var onSteer: (String) -> Boolean = { false }
    override var onCardResult: (id: Long, result: String) -> Boolean = { _, _ -> false }
    override var onClosed: () -> Unit = {}

    @Volatile
    override var isClosed = false
        private set

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val displayManager = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val main = Handler(Looper.getMainLooper())
    private val owner = OverlayLifecycleOwner()

    private var blocker: View? = null
    private var border: ComposeView? = null
    private var dock: ComposeView? = null
    private var blockerParams: WindowManager.LayoutParams? = null
    private var borderParams: WindowManager.LayoutParams? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var dockFitInsets = 0

    @Volatile
    private var shown = false
    private var blocking = true
    private var inputFocusable = false
    private var handoffId: Long? = null
    private var handoffAtBottom = false
    private var movedFrom: Bounds? = null
    private var handoffWindows = HandoffWindows()
    private var handoffSize by mutableStateOf<IntSize?>(null)

    /** The dock folded to one line (#18); kept across runs until the app process ends. */
    private var dockCollapsed by mutableStateOf(false)
    private var passDepth = 0
    private var dockHideDepth = 0
    private var captureDepth = 0

    /** While the voice sheet is up for the dock's 🎤: the dock hides and touches pass to it. */
    private var voiceRequest: Int? = null
    private val listening: Boolean get() = voiceRequest != null
    private var closing = false
    private var panelDraft: PanelDraft? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (shown) relayout()
        }
    }

    /**
     * Adds the overlay's windows. Throws when the system refuses them (BadTokenException while the service is
     * between connections); then nothing stays added and a later show() tries again.
     */
    fun show(conversationId: Long? = null) = onMain {
        if (shown || isClosed) return@onMain
        shown = true
        closing = false
        owner.resume()
        try {
            addWindows(conversationId)
        } catch (e: RuntimeException) {
            hide()
            throw e
        }
    }

    private fun addWindows(conversationId: Long?) {
        val bp = fullScreenParams(touchable = true)
        val blockerView = View(service).apply { setOnTouchListener { _, _ -> true } }
        wm.addView(blockerView, bp)
        blocker = blockerView
        blockerParams = bp

        val gp = fullScreenParams(touchable = false)
        val borderView = composeView {
            val s by state.collectAsState()
            val marks by touches.collectAsState()
            BorderGlow(s.phase)
            TouchMarks(marks)
        }
        wm.addView(borderView, gp)
        border = borderView
        borderParams = gp

        val dp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            DOCK_BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            @Suppress("DEPRECATION") // the replacement (setFitInsetsTypes) does not cover IME resizing on API 30
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            title = "PhoneUse dock"
        }
        val draft = PanelDraft(conversationId)
        panelDraft = draft
        val dockView = composeView {
            val s by state.collectAsState()
            val clears by focusClears.collectAsState()
            val handoff = s.card as? DockCard.HandOff
            SideEffect { setHandoff(handoff?.id) }
            DockContent(
                state = s,
                draft = draft.value,
                onDraftChange = { draft.value = it },
                focusClears = clears,
                onStop = { onStop() },
                onSubmit = { card ->
                    shown && !closing && card == state.value.card && draft.submit { text ->
                        submitDockText(card, text, onCardResult, onSteer)
                    }
                },
                onCardResult = { id, result -> onCardResult(id, result) },
                onInputFocus = { setInputFocusable(it) },
                onVoice = { startVoice(draft::appendSpeech) },
                onMoveHandoff = {
                    if (handoff != null && state.value.card == handoff) moveHandoff()
                },
                handoffSize = handoffSize,
                collapsed = dockCollapsed,
                onCollapse = { dockCollapsed = it },
            )
        }
        wm.addView(dockView, dp)
        dock = dockView
        dockParams = dp
        dockFitInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) dp.fitInsetsTypes else 0
        dockView.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) positionHandoff()
        }

        displayManager.registerDisplayListener(displayListener, main)
        applyState()
    }

    fun hide() = onMain {
        if (!shown) return@onMain
        shown = false
        displayManager.unregisterDisplayListener(displayListener)
        for (v in listOfNotNull(dock, border, blocker)) runCatching { wm.removeView(v) }
        dock = null
        border = null
        blocker = null
        blockerParams = null
        borderParams = null
        dockParams = null
        inputFocusable = false
        voiceRequest?.let(VoiceBridge::interrupt)
        voiceRequest = null
        panelDraft?.close()
        panelDraft = null
        handoffId = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        owner.pause()
    }

    /** On a normal return to chat let the current phrase finish before taking its microphone away. */
    suspend fun finishInput(runJob: Job) {
        closing = true
        voiceRequest?.let { VoiceBridge.finishForRun(it, runJob) }
    }

    private fun startVoice(append: (String) -> Unit) = onMain {
        if (!shown || closing || listening) return@onMain
        dropInputFocus()
        val id = VoiceBridge.request { text ->
            onMain {
                if (voiceRequest != VoiceBridge.activeSession.value) {
                    voiceRequest = null
                    applyState()
                }
                if (!text.isNullOrBlank()) append(text)
            }
        }
        voiceRequest = id
        applyState()
        try {
            service.startActivity(
                Intent(service, AssistVoiceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(AssistVoiceActivity.EXTRA_BRIDGE_SESSION, id),
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "voice input could not start", e)
            VoiceBridge.deliver(id, null)
        }
    }

    /** Final teardown: fails any open card request, hides the windows and ends the lifecycle for good. */
    fun destroy() {
        if (!isClosed) {
            isClosed = true
            onClosed()
        }
        onMain {
            hide()
            owner.destroy()
        }
    }

    /** False while the user drives the phone themselves (hand-off). */
    override fun setBlocking(enabled: Boolean) = onMain {
        blocking = enabled
        applyState()
    }

    override suspend fun <T> passThrough(starts: List<Pair<Int, Int>>, block: suspend () -> T): T {
        if (!shown) return block()
        var hidesDock = false
        var entered = false
        try {
            withContext(NonCancellableMain) {
                dropInputFocus()
                hidesDock = starts.any { (x, y) -> isInDock(x, y) }
                passDepth++
                if (hidesDock) dockHideDepth++
                entered = true
                applyState()
            }
            awaitBlockerApplied(alsoDock = hidesDock)
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellableMain) {
                    passDepth = (passDepth - 1).coerceAtLeast(0)
                    if (hidesDock) dockHideDepth = (dockHideDepth - 1).coerceAtLeast(0)
                    applyState()
                }
            }
        }
    }

    override suspend fun <T> hiddenForCapture(block: suspend () -> T): T {
        if (!shown) return block()
        var entered = false
        try {
            withContext(NonCancellableMain) {
                captureDepth++
                entered = true
                applyState()
            }
            awaitFramesCommitted(listOfNotNull(dock, border))
            delay(APPLY_DELAY_MS)
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellableMain) {
                    captureDepth = (captureDepth - 1).coerceAtLeast(0)
                    applyState()
                }
            }
        }
    }

    private suspend fun awaitBlockerApplied(alsoDock: Boolean = false) {
        awaitFramesCommitted(listOfNotNull(blocker, dock.takeIf { alsoDock }))
        delay(APPLY_DELAY_MS)
    }

    private suspend fun awaitFramesCommitted(views: List<View>) {
        if (views.isEmpty()) return
        withTimeoutOrNull(APPLIED_TIMEOUT_MS) {
            for (v in views) {
                suspendCancellableCoroutine<Unit> { cont ->
                    onMain {
                        v.viewTreeObserver.registerFrameCommitCallback { if (cont.isActive) cont.resume(Unit) }
                        v.invalidate()
                    }
                }
            }
        }
    }

    val touches = MutableStateFlow<List<TouchMark>>(emptyList())
    private var touchIds = 0L

    override fun showTouch(x: Int, y: Int, x2: Int?, y2: Int?, long: Boolean) {
        onMain {
            if (!shown) return@onMain
            val mark = TouchMark(++touchIds, x, y, x2, y2, long)
            touches.value = touches.value + mark
            main.postDelayed({ touches.value = touches.value - mark }, TOUCH_MARK_MS + if (long) 300 else 0)
        }
    }

    override suspend fun releaseInputFocus() {
        if (!shown) return
        val changed = withContext(NonCancellableMain) { dropInputFocus() }
        if (changed) delay(APPLY_DELAY_MS)
    }

    private fun dropInputFocus(): Boolean {
        focusClears.value++
        if (!inputFocusable) return false
        inputFocusable = false
        applyState()
        return true
    }

    private fun isInDock(x: Int, y: Int): Boolean {
        val d = dock ?: return false
        if (d.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        d.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + d.width, loc[1] + d.height).contains(x, y)
    }

    private fun setInputFocusable(focusable: Boolean) {
        if (focusable && state.value.card is DockCard.HandOff) return
        if (inputFocusable == focusable) return
        inputFocusable = focusable
        applyState()
    }

    private fun setHandoff(id: Long?) {
        if (!shown || handoffId == id) return
        val params = dockParams ?: return
        handoffId = id
        handoffAtBottom = false
        movedFrom = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        params.y = 0
        params.x = 0
        params.width = if (id == null) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT
        params.gravity = if (id == null) Gravity.BOTTOM else Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.flags = withFlag(params.flags, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, id != null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.fitInsetsTypes = if (id == null) dockFitInsets else 0
            params.layoutInDisplayCutoutMode = if (id == null) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            } else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (id != null) {
            inputFocusable = false
            service.refreshIgnoredWindows()
            positionHandoff()
        }
        applyState()
    }

    internal fun onHandoffWindowsChanged(windows: List<AccessibilityWindowInfo>) {
        if (handoffId == null) return
        val next = HandoffWindows.from(windows.map { HandoffWindow(it.id, it.type, it.layer, it.frame()) })
        if (next == handoffWindows) return
        if (next.appIds != handoffWindows.appIds || (next.keyboard == null) != (handoffWindows.keyboard == null)) {
            movedFrom = null
            handoffAtBottom = false
        }
        handoffWindows = next
        positionHandoff()
    }

    private fun AccessibilityWindowInfo.frame(): Bounds {
        val r = Rect()
        getBoundsInScreen(r)
        return Bounds(r.left, r.top, r.right, r.bottom)
    }

    private fun moveHandoff() {
        val v = dock ?: return
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        positionHandoff(moveFrom = Bounds(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height))
    }

    private fun positionHandoff(moveFrom: Bounds? = null) {
        if (handoffId == null) return
        val v = dock ?: return
        val p = dockParams ?: return
        val density = service.resources.displayMetrics.density

        val area: Bounds
        val displayWidth: Int
        val displayHeight: Int
        val displayTop: Int
        val displayCenterX: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val display = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            area = Bounds(
                display.left + insets.left, display.top + insets.top,
                display.right - insets.right, display.bottom - insets.bottom,
            )
            displayWidth = display.width()
            displayHeight = display.height()
            displayTop = display.top
            displayCenterX = display.centerX()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            val statusBarH = (24 * density).roundToInt()
            area = Bounds(0, statusBarH, dm.widthPixels, dm.heightPixels)
            displayWidth = dm.widthPixels
            displayHeight = dm.heightPixels
            displayTop = 0
            displayCenterX = dm.widthPixels / 2
        }

        val ime = handoffWindows.keyboard
        val minHeight = (HANDOFF_BAR_COLLAPSED_DP * density).roundToInt()
        if (moveFrom != null) movedFrom = moveFrom
        val usable = handoffArea(area, ime, minHeight, movedFrom)
        handoffSize = IntSize(
            (usable.right - usable.left).coerceAtLeast(0),
            handoffBarMaxHeight(usable.bottom - usable.top, minHeight),
        )
        if (moveFrom != null) {
            handoffAtBottom = moveFrom.centerY <= usable.centerY
        }
        val controls = service.controller.lastShownControls(handoffWindows, displayWidth, displayHeight)
        val dialog = handoffWindows.dialog?.takeUnless { it.contains(usable) }
        val avoid = controls.targets + listOfNotNull(dialog, movedFrom)
        val containers = controls.containers + listOfNotNull(ime?.takeUnless { it.contains(usable) })
        val y = handoffBarTop(
            usable, v.width, v.height, avoid, handoffAtBottom, containers, clearance = (8 * density).roundToInt(),
        ) - displayTop
        val x = usable.centerX - displayCenterX
        if (p.x != x || p.y != y) {
            p.x = x
            p.y = y
            update(v, p)
        }
    }

    private fun applyState() {
        if (!shown) return
        blocker?.let { v ->
            val p = blockerParams ?: return@let
            val touchable = blocking && passDepth == 0 && !listening
            p.flags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, !touchable)
            update(v, p)
        }
        border?.alpha = if (captureDepth > 0) 0f else 1f
        dock?.let { v ->
            val p = dockParams ?: return@let
            p.flags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, !inputFocusable)
            val dockHidden = dockHideDepth > 0 || listening
            p.flags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, dockHidden)
            v.alpha = if (captureDepth > 0 || dockHidden) 0f else 1f
            update(v, p)
        }
    }

    private fun update(v: View, p: WindowManager.LayoutParams) {
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.updateViewLayout(v, p)
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateViewLayout failed", e)
        }
    }

    private fun relayout() {
        positionHandoff()
        blocker?.let { v -> blockerParams?.let { update(v, it) } }
        border?.let { v -> borderParams?.let { update(v, it) } }
        dock?.let { v -> dockParams?.let { update(v, it) } }
    }

    private fun fullScreenParams(touchable: Boolean): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            title = if (touchable) "PhoneUse blocker" else "PhoneUse border"
        }

    private fun composeView(content: @androidx.compose.runtime.Composable () -> Unit): ComposeView =
        ComposeView(service).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                val mode by AppGraph.themeMode.collectAsState()
                PhoneUseTheme(isDark(mode ?: ThemeMode.SYSTEM)) { content() }
            }
        }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun withFlag(flags: Int, flag: Int, on: Boolean): Int = if (on) flags or flag else flags and flag.inv()

    private companion object {
        const val TAG = "PhoneUse"
        const val APPLY_DELAY_MS = 32L
        const val APPLIED_TIMEOUT_MS = 400L
        const val TOUCH_MARK_MS = 700L
        const val DOCK_BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val NonCancellableMain = Dispatchers.Main + kotlinx.coroutines.NonCancellable
    }
}
