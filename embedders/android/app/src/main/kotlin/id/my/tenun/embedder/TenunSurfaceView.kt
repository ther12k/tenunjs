package id.my.tenun.embedder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.util.AttributeSet
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import org.json.JSONException
import org.json.JSONObject

/**
 * State of an editable field tracking committed text and active composition region.
 */
private fun DisplayListScene.Op.isFixed(): Boolean = when (this) {
    is DisplayListScene.Op.RectOp -> rect.fixed
    is DisplayListScene.Op.TextOp -> text.fixed
    is DisplayListScene.Op.TextInputOp -> input.fixed
    is DisplayListScene.Op.CircleOp -> fixed
    is DisplayListScene.Op.RingOp -> fixed
    is DisplayListScene.Op.LineOp -> fixed
    is DisplayListScene.Op.ScrollRegionOp -> false // region boxes belong to the scene layer
}

class EditableFieldState {
    var committedText: String = ""
    var composingText: String = ""

    val displayText: String
        get() = committedText + composingText

    fun setComposing(text: String) {
        // Replaces current composing region
        composingText = text
    }

    fun commit(text: String) {
        // Replaces composing region with committed text
        committedText += if (text.isNotEmpty()) text else composingText
        composingText = ""
    }

    fun deleteSurrounding(beforeLength: Int) {
        if (composingText.isNotEmpty()) {
            composingText = composingText.dropLast(beforeLength.coerceAtMost(composingText.length))
        } else if (committedText.isNotEmpty()) {
            committedText = committedText.dropLast(beforeLength.coerceAtMost(committedText.length))
        }
    }

    fun reset() {
        committedText = ""
        composingText = ""
    }
}

/**
 * Commits display-list scenes atomically (JVM-testable; the view itself
 * cannot be instantiated on the JVM). A candidate that violates the scene
 * contract — unsupported version or unknown op kind, at ANY position — is
 * rejected whole: the previously committed scene stays active INCLUDING its
 * hit regions, and no candidate op or tap ever becomes partially live.
 *
 * [hasRejection] with a null [current] means no scene could be installed:
 * the view renders an incompatible-bundle state rather than falling back
 * to the unrelated legacy notes screen.
 */
class SceneHolder(private val beforeReplace: () -> Unit = {}) {
    var current: DisplayListScene? = null
        private set
    private var owner: Any? = null
    private var committedJson: String? = null
    var hasRejection: Boolean = false
        private set

    /** The most recent contract violation, for host-side diagnostics. */
    var lastRejection: String? = null
        private set

    enum class Outcome { APPLIED, REJECTED, NOT_A_DISPLAY_LIST }

    fun isOwnedBy(candidate: Any): Boolean = current != null && owner === candidate

    fun ownsScene(candidate: Any, scene: DisplayListScene): Boolean =
        owner === candidate && current === scene

    fun apply(sceneJson: String, source: Any? = null, accept: (Long) -> Boolean = { true }): Outcome {
        // An exact versioned replay neither replaces the scene identity nor
        // needs a duplicate ack. Legacy bytes carry no such guarantee.
        if (current?.sceneGen != null && owner === source && committedJson == sceneJson) return Outcome.APPLIED
        return try {
            val parsed = DisplayListScene.parse(sceneJson) ?: return Outcome.NOT_A_DISPLAY_LIST
            val generation = parsed.sceneGen
            if (generation != null && !accept(generation)) {
                throw SceneContractException("scene generation $generation was not acknowledged")
            }
            // The outgoing painter can run while JS acknowledges a candidate,
            // but it must stop before this new scene becomes authoritative.
            beforeReplace()
            current = parsed
            owner = source
            committedJson = sceneJson
            Outcome.APPLIED
        } catch (e: SceneContractException) {
            hasRejection = true
            lastRejection = e.message
            Outcome.REJECTED
        }
    }

    /**
     * Leaves display-list mode for the legacy root-tree scene — a valid
     * alternative application, superseding any stale rejection state.
     */
    fun clear() {
        current = null
        owner = null
        committedJson = null
        hasRejection = false
        lastRejection = null
    }
}

/**
 * A fully prepared legacy root-tree candidate (JVM-testable, like
 * [SceneHolder]). Preparation reads EVERY child before the view mutates
 * anything: a malformed candidate — invalid JSON, no `root.children`
 * array, or a child that is not an object — prepares to null, and the
 * caller must return false with the incumbent scene, gesture, editor,
 * animator, semantics, and entries untouched. Only a prepared candidate
 * may cross the commit point, after which applying it cannot fail on
 * candidate data. A draft reset or a displayed caption must come from
 * an explicit string, never from a missing-value default.
 */
class LegacySceneCandidate private constructor(
    /** Rebuilt notes entries, in child order. */
    val entries: List<String>,
    /** Last button child's label, or null to retain the incumbent label. */
    val buttonLabel: String?,
    /** The scene cleared the title value against non-empty local text. */
    val resetTitle: Boolean,
    /** The scene cleared the details value against non-empty local text. */
    val resetDetails: Boolean
) {
    companion object {
        fun prepare(
            sceneJson: String,
            titleDisplayText: String,
            detailsDisplayText: String
        ): LegacySceneCandidate? {
            val children = try {
                JSONObject(sceneJson).optJSONObject("root")?.optJSONArray("children")
            } catch (_: JSONException) {
                null
            } ?: return null
            val entries = ArrayList<String>()
            var buttonLabel: String? = null
            var resetTitle = false
            var resetDetails = false
            val seenFields = HashSet<String>()
            for (i in 0 until children.length()) {
                val node = children.optJSONObject(i) ?: return null
                val type = (node.opt("type") as? String)?.takeIf { it.isNotEmpty() } ?: return null
                when (type) {
                    "input" -> {
                        val field = (node.opt("field") as? String)?.takeIf { it.isNotEmpty() } ?: return null
                        if (field != "title" && field != "details") continue
                        if (!seenFields.add(field)) return null
                        val value = node.opt("value") as? String ?: return null
                        // Only an explicit empty string acknowledges ADD_ENTRY.
                        if (field == "title") resetTitle = value.isEmpty() && titleDisplayText.isNotEmpty()
                        if (field == "details") resetDetails = value.isEmpty() && detailsDisplayText.isNotEmpty()
                    }
                    "listItem" -> {
                        val title = node.opt("title") as? String ?: return null
                        val details = if (node.has("details")) node.opt("details") as? String ?: return null else ""
                        entries.add(if (details.isNotEmpty()) "$title - $details" else title)
                    }
                    "button" -> buttonLabel = node.opt("text") as? String ?: return null
                }
            }
            return LegacySceneCandidate(entries, buttonLabel, resetTitle, resetDetails)
        }
    }
}

/**
 * TenunSurfaceView renders the TenunJS UI scene onto an Android SurfaceView,
 * dispatches touch events to native button actions, and bridges Android IME (InputConnection).
 */
class TenunSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    private var legacyInputGeneration = 0L

    var engine: TenunEngine? = null
        set(value) {
            // A platform connection belongs to one engine, even if the next
            // bundle happens to allocate the same numeric session ID.
            endDisplayTextInput(notifyRuntime = false)
            cancelTouchGesture()
            clearRouteTransition()
            field = value
            // TN-134: dispatch evidence is per-engine. Without this reset
            // the first-successful-dispatch hook fired once per VIEW
            // lifetime, so a pre-update tap satisfied the OTA trial
            // criterion for every later engine.
            dispatchedOnce = false
            // TN-158: a swapped engine re-negotiates viewport delivery —
            // support is a property of the bundle, not the view.
            viewportDriven = false
            // IME-inset support is likewise a property of the bundle; a
            // swapped application re-negotiates the INSET verb.
            imeInsetNegotiated = false
            imeInsetUnsupported = false
            lastImeInset = -1
            reservedBottomInset = 0f
            // TN-165: scroll offsets belong to the engine that produced
            // them — a swapped-in bundle whose regions reuse the same ids
            // must not inherit another application's scroll positions.
            regionOffsets.clear()
            // TN-180: semantic ids belong to the engine that emitted them;
            // clear the bridge so a swapped application's ids never read as
            // "the same element" to a screen reader. The new engine's first
            // committed scene re-populates the bridge through syncFromScene.
            onSemanticsCommitted(null)
            // Reflect the engine's already-committed scene (including the
            // JS-provided button label) before the first draw, so the view
            // renders the JavaScript application's initial state.
            value?.let { syncFromEngine(it) }
            if (isSurfaceValid) maybeDeliverViewport(width, height)
            maybeDeliverEnvironment()
            if (hasWindowFocus() && legacyInputEngine() != null) inputMethodManager()?.restartInput(this)
            redraw()
        }

    private var activeField: String = "title"
    val titleField = EditableFieldState()
    val detailsField = EditableFieldState()
    val entries = mutableListOf<String>()

    private val textInputSession = TextInputSessionState()
    private var textInputConnection: DisplayListInputConnection? = null
    private var acceptsTextInput = true

    /** TN-196: true while a text-input session is live — deferred OTA activation waits for it to end. */
    fun hasActiveTextInputSession(): Boolean = textInputSession.current != null

    /** Set while the latest adoption restarted the connection ONLY because
     *  the accepted edit changed keyboard/return intent — the logical session
     *  continues, so the editor action flushed by that same edit must still
     *  deliver its submit (review P2). Refreshed by every adoption. */
    private var pendingSubmitContinuation = false

    private data class TextEditResponse(
        val previous: TextInputDescriptor,
        val proposed: TextInputValue,
        val accepted: Boolean
    )

    // Button label taken from the committed scene's button node, so a
    // JavaScript-only label change is what renderScene draws.
    var buttonLabel: String = "Add Entry"
        private set

    // Display-list scene (gallery device bundle), committed atomically via
    // [SceneHolder]. Null while the legacy notes scene drives the view.
    private val sceneHolder = SceneHolder {
        cancelTouchGesture()
        clearRouteTransition()
    }
    private var dlScale = 1f
    private var scrollY = 0f
    private var maxScroll = 0f
    private var touchOwner: TenunEngine? = null
    private var touchScene: DisplayListScene? = null
    private var touchPointerId = -1
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchLastY = 0f
    private var isScrolling = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // TN-148 long-press: hold past ViewConfiguration's timeout over a
    // "long-press" region dispatches it; scroll-slop, release, or cancel
    // ends the wait, and a fired long-press suppresses that press's tap
    // (the standard host rule; the scene contract relies on it).
    private val mainHandler = Handler(Looper.getMainLooper())
    private var longPressRunnable: Runnable? = null
    private var longPressFired = false
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()

    /**
     * OTA confirm-criterion hook: invoked once after the first successful
     * TAP dispatch on an OTA trial bundle — evidence the host→JS event
     * contract works under the new code, not just that it initialized.
     */
    var onFirstSuccessfulDispatch: (() -> Unit)? = null
    private var dispatchedOnce = false

    @Volatile private var isSurfaceValid = false

    // TN-158 viewport delivery: true once the running bundle has adopted
    // host bounds via a successful VIEWPORT dispatch. Bundles without that
    // support answer NULL across JNI (UNKNOWN_ACTION or a non-string
    // result) and keep the committed scene's own design-width scaling —
    // they are not asked again until the engine is swapped.
    private var viewportDriven = false

    /**
     * Delivers the surface size in LOGICAL units (pixels / density) to
     * bundles whose handoff implements the VIEWPORT verb. Logical units
     * are the scene's own coordinate space afterwards: the re-laid-out
     * scene's designWidth equals the delivered width, so dlScale converges
     * to the display density and hit-testing stays consistent.
     */
    private fun maybeDeliverViewport(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val eng = engine ?: return
        if (!dispatchViewport(eng, widthPx, heightPx)) return
        if (!viewportDriven) {
            viewportDriven = true
            // Coordinates from the previous (design-width-scaled) layout
            // are meaningless under the adopted bounds.
            scrollY = 0f
        }
        syncFromEngine(eng)
    }

    private fun dispatchViewport(eng: TenunEngine, widthPx: Int, heightPx: Int): Boolean {
        val density = resources.displayMetrics.density
        if (density <= 0f) return false
        val logicalW = maxOf(1, (widthPx / density).toInt())
        val logicalH = maxOf(1, (heightPx / density).toInt())
        return try {
            eng.dispatchActionResult("VIEWPORT", "{\"width\":$logicalW,\"height\":$logicalH}") != null
        } catch (e: Exception) {
            Log.w(TAG, "viewport delivery failed: ${e.message}")
            false
        }
    }

    // TN-187 environment delivery: the device's locale + font scale reach
    // the runtime's inherited context (TN-068) through the ENVIRONMENT
    // verb. Bundles without setEnvironment answer NULL across JNI
    // (UNKNOWN_ACTION) and are not asked again until the engine is
    // swapped — the VIEWPORT negotiation discipline.
    private var environmentNegotiated = false
    private var lastEnvironmentJson: String? = null

    private fun maybeDeliverEnvironment() {
        val eng = engine ?: return
        val configuration = resources.configuration
        val locale = configuration.locales.get(0)?.toString() ?: "en-US"
        val fontScale = configuration.fontScale.takeIf { it > 0f } ?: 1f
        val json = JSONObject()
            .put("locale", locale)
            .put("textScale", fontScale.toDouble())
            .put("platform", "android")
            .toString()
        if (json == lastEnvironmentJson) return
        val delivered = try {
            eng.dispatchActionResult("ENVIRONMENT", json) != null
        } catch (e: Exception) {
            Log.w(TAG, "environment delivery failed: ${e.message}")
            false
        }
        if (!delivered) {
            if (environmentNegotiated) {
                // The bundle negotiated before but rejected this one — a
                // contract failure worth a line; keep the last good env.
                Log.w(TAG, "ENVIRONMENT dispatch rejected; keeping last committed environment")
            }
            return
        }
        environmentNegotiated = true
        lastEnvironmentJson = json
        syncFromEngine(eng)
        redraw()
    }

    /** TN-187 evidence hook: drives the production delivery path with an
     *  explicit environment (the gate cannot reconfigure the emulator's
     *  font scale mid-test). Returns whether the bundle adopted it. */
    fun deliverEnvironmentForTest(locale: String, textScale: Double): Boolean {
        val eng = engine ?: return false
        val json = JSONObject()
            .put("locale", locale)
            .put("textScale", textScale)
            .put("platform", "android")
            .toString()
        if (json == lastEnvironmentJson) return true
        val delivered = try {
            eng.dispatchActionResult("ENVIRONMENT", json) != null
        } catch (e: Exception) {
            Log.w(TAG, "environment delivery failed: ${e.message}")
            false
        }
        if (!delivered) return false
        environmentNegotiated = true
        lastEnvironmentJson = json
        syncFromEngine(eng)
        redraw()
        return true
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Live font-scale / locale changes re-deliver the environment so
        // the next committed frame lays out under the new values.
        maybeDeliverEnvironment()
    }

    // Layout bounds
    val titleRect = RectF(40f, 100f, 680f, 180f)
    val detailsRect = RectF(40f, 220f, 680f, 300f)
    val buttonRect = RectF(40f, 340f, 360f, 420f)

    private val bgPaint = Paint().apply { color = Color.parseColor("#121212") }
    private val inputPaint = Paint().apply {
        color = Color.parseColor("#1E1E1E")
        style = Paint.Style.FILL
    }
    private val inputBorderPaint = Paint().apply {
        color = Color.parseColor("#444444")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val activeBorderPaint = Paint().apply {
        color = Color.parseColor("#007AFF")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val buttonPaint = Paint().apply {
        color = Color.parseColor("#007AFF")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 36f
        isAntiAlias = true
    }
    private val labelPaint = Paint().apply {
        color = Color.LTGRAY
        textSize = 28f
        isAntiAlias = true
    }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            // Keyboard-aware reveal (plan A2): the host owns the IME inset and
            // delivers it through the "INSET" verb (VIEWPORT negotiation
            // precedent). A bundle without setImeInset answers NULL across
            // JNI and is not asked again until it negotiates successfully.
            setOnApplyWindowInsetsListener { _, insets ->
                deliverImeInset(insets.getInsets(android.view.WindowInsets.Type.ime()).bottom)
                insets
            }
        }
    }

    companion object {
        private const val TAG = "TenunSurfaceView"
        /** TN-169: transition frame cadence (~60 fps). */
        private const val FRAME_DELAY_MS = 16L
    }

    /** IME-inset negotiation: deliver until the first success, then only on change. */
    private var imeInsetNegotiated = false
    private var imeInsetUnsupported = false
    private var lastImeInset = -1
    /** The inset the runtime reserved (design units); fixed anchors subtract it. */
    private var reservedBottomInset = 0f

    private fun deliverImeInset(insetPx: Int) {
        if (imeInsetUnsupported) return
        val eng = engine ?: return
        val density = resources.displayMetrics.density
        if (density <= 0f) return
        // Compare in ONE unit space: the stored value is logical (design units).
        val logical = (insetPx / density).toInt()
        if (imeInsetNegotiated && logical == lastImeInset) return
        val delivered = try {
            eng.dispatchActionResult("INSET", "{\"ime\":$logical}") != null
        } catch (e: Exception) {
            Log.w(TAG, "inset delivery failed: ${e.message}")
            false
        }
        if (!delivered) {
            if (imeInsetNegotiated) {
                Log.w(TAG, "INSET dispatch rejected; keeping last committed inset")
            } else {
                // A bundle without setImeInset is not asked again (until engine swap).
                imeInsetUnsupported = true
                imeInsetNegotiated = true
            }
            return
        }
        imeInsetNegotiated = true
        lastImeInset = logical
        reservedBottomInset = logical.toFloat()
        syncFromEngine(eng)
        redraw()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        isSurfaceValid = true
        redraw()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        isSurfaceValid = true
        maybeDeliverViewport(width, height)
        maybeDeliverEnvironment()
        redraw()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceValid = false
        cancelTouchGesture()
        endDisplayTextInput(notifyRuntime = true)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        acceptsTextInput = hasWindowFocus
        if (!hasWindowFocus) {
            cancelTouchGesture()
            endDisplayTextInput(notifyRuntime = true)
        } else sceneHolder.current?.let { adoptDisplayTextInput(it) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        acceptsTextInput = true
    }

    override fun onDetachedFromWindow() {
        acceptsTextInput = false
        cancelTouchGesture()
        endDisplayTextInput(notifyRuntime = true)
        // TN-169: stop evaluating route transitions with the view.
        clearRouteTransition()
        removeCallbacks(retrySettledPaint)
        transitionAnim?.quitSafely()
        transitionAnim = null
        transitionHandler = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        // Another pointer must never inherit a tap, hold timer, or drag.
        // A fresh DOWN is the only way to arm a gesture after cancellation.
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN ||
            action == MotionEvent.ACTION_POINTER_UP || event.pointerCount != 1
        ) {
            val hadPress = touchOwner != null
            cancelTouchGesture()
            return hadPress
        }
        if (action == MotionEvent.ACTION_DOWN) {
            cancelTouchGesture()
            // Consume a press on interpolated pixels, but never arm it.
            // Identity-bound IME events keep their session/revision checks.
            if (transitionBlocksInput()) return true
            val owner = engine?.takeUnless { it.isDisposed } ?: return false
            val scene = sceneHolder.current
            if (!ownsTouch(owner, scene)) return false
            touchOwner = owner
            touchScene = scene
            touchPointerId = event.getPointerId(0)
        }
        val owner = touchOwner ?: return false
        val scene = touchScene
        if (event.getPointerId(0) != touchPointerId || !ownsTouch(owner, scene)) {
            cancelTouchGesture()
            return false
        }
        val x = event.x
        val y = event.y
        if (scene != null) return onDisplayListTouch(action, scene, x, y)

        if (action == MotionEvent.ACTION_UP) {
            cancelTouchGesture()

            if (titleRect.contains(x, y)) {
                transferFocus("title")
                showKeyboard()
                redraw()
                return true
            } else if (detailsRect.contains(x, y)) {
                transferFocus("details")
                showKeyboard()
                redraw()
                return true
            } else if (buttonRect.contains(x, y)) {
                // Trigger Add Entry action in engine
                val sceneJson = owner.dispatchAction("ADD_ENTRY")
                syncFromScene(sceneJson, owner)
                redraw()
                return true
            }
        }
        return true
    }

    private fun ownsTouch(owner: TenunEngine, scene: DisplayListScene?): Boolean {
        if (engine !== owner || owner.isDisposed || transitionBlocksInput()) return false
        return if (scene != null) sceneHolder.ownsScene(owner, scene)
        else sceneHolder.current == null && !sceneHolder.hasRejection
    }

    fun transferFocus(newField: String) {
        if (activeField != newField) {
            // Commit ongoing composition on previous field before transferring focus
            getActiveFieldState().commit("")
            val owner = legacyInputEngine()
            owner?.let { dispatchActiveFieldChange(it) }
            legacyInputGeneration++
            activeField = newField
            if (owner != null && legacyInputEngine() === owner) inputMethodManager()?.restartInput(this)
        }
    }

    fun getActiveFieldState(): EditableFieldState {
        return if (activeField == "title") titleField else detailsField
    }

    private fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun onCheckIsTextEditor(): Boolean = if (sceneHolder.current != null) {
        textInputSession.current != null && displaySceneEngine() != null
    } else legacyInputEngine() != null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (sceneHolder.current != null) {
            val input = textInputSession.current ?: return null
            val token = textInputSession.token() ?: return null
            val owner = engine ?: return null
            if (!isCurrentTextInput(owner, token)) return null
            textInputConnection?.invalidate()
            outAttrs.inputType = inputTypeFor(input.keyboardType)
            outAttrs.imeOptions = imeActionFor(input.returnAction) or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            outAttrs.initialSelStart = input.selection.base
            outAttrs.initialSelEnd = input.selection.extent
            outAttrs.hintText = input.label
            val connection = DisplayListInputConnection(
                this, token, input,
                isCurrent = { isCurrentTextInput(owner, token) },
                canDeliverPendingSubmit = { isPendingSubmitDeliverable(owner, token) },
                onEdit = { value -> dispatchTextEdit(owner, token, value) },
                onCommand = { action -> dispatchTextCommand(owner, token, action) }
            )
            textInputConnection = connection
            return connection
        }
        // Legacy notes have no wire session or generation. Capture a local
        // generation as well as the engine so even A → B → A retires A's old connection.
        val owner = legacyInputEngine() ?: return null
        val generation = ++legacyInputGeneration
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_DONE

        return object : BaseInputConnection(this, true) {
            // Android delivers this connection's callbacks on the view thread.
            // Reject off-thread calls so the check and edit cannot race a view update.
            private fun isCurrent(): Boolean =
                Looper.myLooper() == Looper.getMainLooper() &&
                    generation == legacyInputGeneration && legacyInputEngine() === owner

            private fun editField(edit: (EditableFieldState) -> Unit): Boolean {
                if (!isCurrent()) return false
                edit(getActiveFieldState())
                dispatchActiveFieldChange(owner)
                redraw()
                return true
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                editField { it.commit(text?.toString() ?: "") }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
                editField { it.setComposing(text?.toString() ?: "") }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                editField { it.deleteSurrounding(beforeLength) }

            // BaseInputConnection queues keys to the window, where a replacement
            // editor could receive them. Consume supported keys here instead.
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (!isCurrent()) return false
                val shortcuts = KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON or KeyEvent.META_ALT_ON
                if ((KeyEvent.normalizeMetaState(event.metaState) and shortcuts) != 0) return false
                val down = event.action == KeyEvent.ACTION_DOWN
                if (!down && event.action != KeyEvent.ACTION_UP) return false
                return when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> !down || editField {
                        val text = it.composingText.ifEmpty { it.committedText }
                        if (text.isNotEmpty()) {
                            val codePoint = Character.codePointBefore(text, text.length)
                            it.deleteSurrounding(Character.charCount(codePoint))
                        }
                    }
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        !down || performEditorAction(EditorInfo.IME_ACTION_DONE)
                    else -> {
                        val codePoint = event.unicodeChar
                        Character.isValidCodePoint(codePoint) && !Character.isISOControl(codePoint) &&
                            (!down || commitText(String(Character.toChars(codePoint)), 1))
                    }
                }
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                // The base action synthesizes Enter. Legacy Done only finishes
                // composition; adding a note still requires the Add Entry button.
                if (actionCode != EditorInfo.IME_ACTION_DONE &&
                    actionCode != EditorInfo.IME_ACTION_UNSPECIFIED) return false
                return finishComposingText()
            }

            // The base implementation redirects rich content to the target view.
            // Legacy fields are plain text and have no owner-bound content handler.
            override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false

            // Other inherited editing methods (selection, replacement,
            // code-point deletion, etc.) must not access even the local buffer
            // once this connection is retired.
            override fun getEditable(): Editable? = if (isCurrent()) super.getEditable() else null

            override fun finishComposingText(): Boolean {
                if (!isCurrent()) return false
                return getActiveFieldState().composingText.isEmpty() || editField { it.commit("") }
            }

            // Legacy composition tracks appended text, not spans over existing
            // text. Don't report success for a span in the unrelated base buffer.
            override fun setComposingRegion(start: Int, end: Int): Boolean = false
        }
    }

    // Input-path diagnostics: whether hardware key events reach this view
    // directly (instead of being routed through the IME session) is the
    // discriminating signal for IME delivery issues.
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (sceneHolder.current != null && event != null && textInputConnection?.sendKeyEvent(event) == true) return true
        Log.d(TAG, "view onKeyDown keyCode=$keyCode")
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        Log.d(TAG, "view onKeyUp keyCode=$keyCode")
        return super.onKeyUp(keyCode, event)
    }

    private fun legacyInputEngine(): TenunEngine? = engine?.takeIf {
        acceptsTextInput && !it.isDisposed && sceneHolder.current == null && !sceneHolder.hasRejection
    }

    private fun dispatchActiveFieldChange(owner: TenunEngine) {
        if (legacyInputEngine() !== owner) return
        val state = getActiveFieldState()
        // JSONObject escapes the value: raw interpolation would emit invalid
        // JSON when the text contains quotes/backslashes, and the app's
        // JSON.parse failure silently drops the SET_FIELD update.
        val payload = JSONObject()
            .put("field", activeField)
            .put("value", state.displayText)
            .toString()
        val sceneJson = owner.dispatchAction("SET_FIELD", payload)
        syncFromScene(sceneJson, owner)
    }

    fun syncFromScene(sceneJson: String): Boolean = syncFromScene(sceneJson, engine)

    internal fun syncFromEngine(source: TenunEngine): Boolean {
        if (source !== engine || source.isDisposed) return false
        return syncFromScene(source.getLatestScene(), source)
    }

    private fun displaySceneEngine(): TenunEngine? =
        engine?.takeIf { !it.isDisposed && sceneHolder.isOwnedBy(it) }

    /**
     * P1-01: report the internal acceptance outcome for one candidate
     * generation back to JS, synchronously, before any gesture can be
     * dispatched against the retained scene. The handoff verb never
     * commits in response, so this cannot recurse the commit loop.
     * Legacy scenes (no sceneGen) get no ack — unversioned dispatch.
     */
    private fun acknowledgeSceneResult(source: TenunEngine?, sceneGen: Long?, accepted: Boolean, diagnostic: String? = null): Boolean {
        if (sceneGen == null || source == null || source.isDisposed) return false
        val payload = JSONObject()
            .put("sceneGen", sceneGen)
            .put("status", if (accepted) "accepted" else "rejected")
        if (diagnostic != null) payload.put("diagnostic", diagnostic)
        return try {
            val result = source.dispatchActionResult("__TENUN_SCENE_RESULT", payload.toString()) ?: return false
            JSONObject(result).opt("applied") == true
        } catch (e: Exception) {
            Log.w(TAG, "scene acknowledgment failed: ${e.message}")
            false
        }
    }

    private fun syncFromScene(
        sceneJson: String,
        source: TenunEngine?,
        editResponse: TextEditResponse? = null,
        adoptTextInput: Boolean = true
    ): Boolean {
        if (engine !== source || source?.isDisposed == true) return false
        // Display-list scenes (gallery device bundle) take priority; the
        // legacy notes path stays authoritative for "root"-tree scenes.
        // A scene the host cannot render WHOLE (unsupported version or op
        // kind) is a compatibility failure: SceneHolder keeps the last
        // committed scene atomically — never a partial interface.
        val transitionSource = sceneHolder.current
        when (sceneHolder.apply(sceneJson, source) { acknowledgeSceneResult(source, it, accepted = true) }) {
            SceneHolder.Outcome.APPLIED -> {
                if (transitionSource == null) legacyInputGeneration++
                val applied = sceneHolder.current!!
                // TN-183: the scroll extent follows the commit, not the
                // first draw — a laid-out-but-not-yet-drawn view clamps
                // touch scrolls and transition snapshots against the new
                // scene's real bounds instead of a stale zero.
                if (width > 0 && height > 0) recomputeScrollExtent(applied)
                // TN-169: a new transition starts from the previous accepted
                // scene; an exact replay doesn't replace or restart its painter.
                val spec = applied.transition
                val startsTransition = if (spec != null && transitionSource != null && applied !== transitionSource) {
                    beginRouteTransition(transitionSource, applied, spec)
                    true
                } else {
                    if (applied !== transitionSource) redrawIfAwaitingSettledPaint()
                    false
                }
                if (adoptTextInput) adoptDisplayTextInput(applied, editResponse)
                onSemanticsCommitted(applied.semantics, legacyNavigation = startsTransition)
                return true
            }
            SceneHolder.Outcome.REJECTED -> {
                acknowledgeSceneResult(
                    source, DisplayListScene.declaredSceneGen(sceneJson),
                    accepted = false,
                    diagnostic = sceneHolder.lastRejection
                )
                Log.e(
                    TAG,
                    "scene rejected (${sceneHolder.lastRejection}); " +
                        if (sceneHolder.current != null) "keeping last committed scene" else "no committed scene: incompatible-bundle state"
                )
                // The whole previous scene remains authoritative, including
                // its platform editing value after an unaccepted local edit.
                if (adoptTextInput) {
                    sceneHolder.current?.let { adoptDisplayTextInput(it, editResponse?.copy(accepted = false)) }
                }
                return false
            }
            SceneHolder.Outcome.NOT_A_DISPLAY_LIST -> Unit
        }
        // Validate every child before retiring any accepted state.
        val candidate = LegacySceneCandidate.prepare(
            sceneJson, titleField.displayText, detailsField.displayText
        ) ?: return false
        if (sceneHolder.current != null || sceneHolder.hasRejection) {
            cancelTouchGesture()
            endDisplayTextInput(notifyRuntime = false)
        }
        clearRouteTransition()
        sceneHolder.clear()
        if (candidate.resetTitle) titleField.reset()
        if (candidate.resetDetails) detailsField.reset()
        entries.clear()
        entries.addAll(candidate.entries)
        candidate.buttonLabel?.let { buttonLabel = it }
        onSemanticsCommitted(null)
        redrawIfAwaitingSettledPaint()
        return true
    }

    private fun inputMethodManager(): InputMethodManager? =
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

    private fun isCurrentTextInput(owner: TenunEngine, token: TextInputSessionState.Token): Boolean =
        acceptsTextInput && displaySceneEngine() === owner && textInputSession.accepts(token)

    /** Whether a pending editor submit may still cross an intent-only
     *  restart: same logical session, same live engine, focused window. */
    private fun isPendingSubmitDeliverable(owner: TenunEngine, token: TextInputSessionState.Token): Boolean =
        pendingSubmitContinuation && acceptsTextInput && displaySceneEngine() === owner &&
            textInputSession.acceptsLogicalSession(token)

    /** Called only after native dispatch returns; never from tenun_host_call. */
    private fun adoptDisplayTextInput(scene: DisplayListScene, editResponse: TextEditResponse? = null) {
        val owner = displaySceneEngine()
        // TN-165: discovery sees focused descriptors nested inside scroll
        // regions too — root-only lookup left a TextField inside a
        // ScrollView with no editor session on a scene the contract accepts.
        val input = if (acceptsTextInput) scene.focusedEditableInput()?.input else null
        val previous = textInputSession.current
        val ownEdit = editResponse?.let { it.accepted && input?.acknowledgesEdit(it.previous, it.proposed) == true } ?: false
        // A rejected edit may leave the committed descriptor unchanged while
        // the IME has already mutated its own local composition. A controlled
        // transformation likewise is not an acknowledgement of that edit.
        val restart = textInputSession.adopt(owner, input, ownEdit, forceRestart = editResponse != null && !ownEdit)
        // restart && ownEdit isolates the intent-only ack restart: an exact
        // acknowledgement keeps id/sessionId, so only a keyboard/return intent
        // change can have caused it. The logical session continues, and the
        // editor action that flushed this very edit must still deliver its
        // submit through the retired connection (review P2). Every other
        // restart (real session change, transformed value, rejected edit)
        // leaves nothing deliverable.
        pendingSubmitContinuation = restart && ownEdit
        if (restart) {
            textInputConnection?.invalidate()
            textInputConnection = null
        }
        val active = textInputSession.current
        if (active == null) {
            if (restart) {
                inputMethodManager()?.hideSoftInputFromWindow(windowToken, 0)
                inputMethodManager()?.restartInput(this)
            }
            return
        }
        textInputConnection?.applyAuthoritative(active)
        if (restart && hasWindowFocus()) {
            requestFocus()
            inputMethodManager()?.restartInput(this)
            showKeyboard()
        }
        if (previous?.text != active.text || previous?.selection != active.selection || previous?.composing != active.composing || restart) {
            inputMethodManager()?.updateSelection(
                this, active.selection.base, active.selection.extent,
                active.composing?.start ?: -1, active.composing?.end ?: -1
            )
        }
    }

    private fun dispatchTextEdit(owner: TenunEngine, token: TextInputSessionState.Token, value: TextInputValue): Boolean {
        if (!isCurrentTextInput(owner, token)) return false
        val input = textInputSession.current ?: return false
        val payload = input.eventIdentity(sceneHolder.current?.sceneGen)
            .put("text", value.text)
            .put("selection", JSONObject().put("base", value.selection.base).put("extent", value.selection.extent))
            .put("composing", value.composing?.let { JSONObject().put("start", it.start).put("end", it.end) } ?: JSONObject.NULL)
        return dispatchTextEvent(owner, "TEXT_EDIT", textInputEventJson(payload), TextEditResponse(input, value, accepted = false))
    }

    private fun dispatchTextCommand(owner: TenunEngine, token: TextInputSessionState.Token, action: String): Boolean {
        // The captured-token check retires with the connection; an editor
        // action whose flush triggered an intent-only restart arrives from
        // that retired connection for the SAME logical session and must be
        // delivered (review P2). Everything else still requires the full
        // captured-token check.
        if (!isCurrentTextInput(owner, token) && !isPendingSubmitDeliverable(owner, token)) return false
        val input = textInputSession.current ?: return false
        return dispatchTextEvent(owner, action, textInputEventJson(input.eventIdentity(sceneHolder.current?.sceneGen)))
    }

    private fun dispatchTextEvent(owner: TenunEngine, action: String, payload: String, editResponse: TextEditResponse? = null): Boolean {
        return try {
            val result = owner.dispatchActionResult(action, payload)
            if (engine !== owner || owner.isDisposed) return false
            // A rejection is still followed by an authoritative resync; the
            // connection must not retain its unaccepted local edit.
            val acceptedScene = syncFromScene(owner.getLatestScene(), owner, editResponse?.copy(accepted = result != null))
            redraw()
            result != null && acceptedScene
        } catch (e: Exception) {
            Log.w(TAG, "text-input $action failed: ${e.message}")
            endDisplayTextInput(notifyRuntime = false)
            false
        }
    }

    private fun endDisplayTextInput(notifyRuntime: Boolean) {
        legacyInputGeneration++
        val input = textInputSession.current
        val owner = displaySceneEngine()
        val sceneGen = sceneHolder.current?.sceneGen
        val hadInput = input != null || textInputConnection != null
        textInputSession.invalidate()
        textInputConnection?.invalidate()
        textInputConnection = null
        if (hadInput) inputMethodManager()?.hideSoftInputFromWindow(windowToken, 0)
        if (notifyRuntime && input != null && owner != null) {
            try {
                owner.dispatchActionResult("TEXT_BLUR", textInputEventJson(input.eventIdentity(sceneGen)))
                // Use the normal acceptance path, but do not re-open the
                // platform editor while processing a lifecycle blur.
                syncFromScene(owner.getLatestScene(), owner, adoptTextInput = false)
                redraw()
            } catch (e: Exception) {
                Log.w(TAG, "text-input detach failed: ${e.message}")
            }
        }
    }

    /**
     * Acceptance-observation accessor: the committed display-list scene and
     * the current design-unit scroll offset. Observation only — installed-
     * device tests drive input through the real touch pipeline and use this
     * to assert what the renderer actually committed.
     */
    fun committedSceneForTest(): Pair<DisplayListScene?, Float> = sceneHolder.current to scrollY

    /**
     * TN-185 parity harness: paints a committed scene through the SAME
     * renderDisplayList the surface draw path uses, onto a caller-supplied
     * Canvas (e.g. one backed by a Bitmap). The view must be measured —
     * the painter scales by its own width/height. This is how the device
     * gate compares the platform Canvas painter against the framework-
     * owned Skia rasterizer pixel-for-pixel.
     */
    fun renderDisplayListForTest(canvas: Canvas, dl: DisplayListScene) {
        renderDisplayList(canvas, dl)
    }

    fun redraw() {
        if (!isSurfaceValid) return
        // TN-169: an in-flight route transition owns the surface — a plain
        // redraw here would blank its first frame; the transition settles
        // with its own final render.
        // Transition frames draw from the animation thread; the paint lock
        // keeps at most one thread between lock and post.
        synchronized(paintLock) {
            if (activeRouteTransition != null) return
            removeCallbacks(retrySettledPaint)
            val canvas = lockDrawCanvas()
            if (canvas == null) {
                // A cut to a plain scene still needs to post settled pixels.
                if (awaitingSettledPaint && isAttachedToWindow) postOnAnimation(retrySettledPaint)
                return
            }
            try {
                renderScene(canvas)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
            awaitingSettledPaint = false
        }
    }

    /**
     * TN-181: GPU rasterization. lockCanvas() is the SOFTWARE path — every
     * frame rasterizes on the CPU regardless of the device. lockHardwareCanvas()
     * (API 23+, minSdk 26) hands the surface to Android's hardware-accelerated
     * Skia GL backend; every paint op this host uses (rect/round-rect/text/
     * shaders/saveLayerAlpha) is hardware-supported and pixel-compatible.
     * Environments without a GPU backend (some emulators, low-end
     * headless configs) reject it — the software canvas stays the
     * unconditional fallback, so behavior is identical where hardware is
     * absent. unlockCanvasAndPost posts either kind.
     */
    private fun lockDrawCanvas(): Canvas? = try {
        // The software fallback covers BOTH rejection shapes: a thrown
        // exception AND a null return — SurfaceHolder's internal lock
        // catches hardware-backend failures itself and returns null
        // (AOSP SurfaceView.internalLockCanvas, API 26 through 36), so a
        // null-only helper silently dropped frames on GPU-less configs.
        holder.lockHardwareCanvas() ?: holder.lockCanvas()
    } catch (e: IllegalStateException) {
        holder.lockCanvas()
    } catch (e: RuntimeException) {
        holder.lockCanvas()
    }

    /* ---------------- TN-169: host-evaluated route transitions ---------------- */

    /** Serializes canvas access between the main thread and the transition
     *  animation thread (SurfaceView allows one drawer at a time). */
    private val paintLock = Object()

    private var transitionAnim: HandlerThread? = null
    private var transitionHandler: Handler? = null
    private var activeRouteTransition: RouteTransitionState? = null
    // Set if an animated layer was retired before posting settled pixels.
    private var awaitingSettledPaint = false
    private val retrySettledPaint = Runnable { redrawIfAwaitingSettledPaint() }

    private fun redrawIfAwaitingSettledPaint() {
        if (synchronized(paintLock) { awaitingSettledPaint }) redraw()
    }

    /** Acceptance observation: frames the animation thread evaluated. */
    @Volatile var transitionFrameCountForTest: Int = 0
        private set

    /** TN-169 acceptance observation: whether a route transition is in flight. */
    val isTransitionActiveForTest: Boolean
        get() = synchronized(paintLock) { activeRouteTransition != null }

    private fun transitionBlocksInput(): Boolean = synchronized(paintLock) {
        activeRouteTransition != null || (isSurfaceValid && awaitingSettledPaint)
    }

    /** TN-183 acceptance observation: the scroll offset the active route
     * transition snapshots its layers under (null when no transition runs). */
    val transitionScrollForTest: Float?
        get() = synchronized(paintLock) { activeRouteTransition?.scrollY }

    /** TN-183 acceptance observation: scrolls through the PRODUCTION
     * touch-path clamp (scrollBy), so tests exercise the same extent
     * math a finger drag does — not a parallel implementation. */
    fun dragScrollForTest(delta: Float) {
        scrollBy(delta)
    }

    private class RouteTransitionState(
        val from: DisplayListScene,
        val to: DisplayListScene,
        val spec: SceneTransition,
        val startUptimeMs: Long,
        /** Scroll position the route was entered from: every frame of the
         * transition paints BOTH layers under this offset (the browser
         * twin's paintScene(from/to, scrollY) rule), so a scrolled page
         * does not snap to its top the moment the animation starts. */
        val scrollY: Float
    )

    /** Starts (or replaces) the transition to [to]. Evaluated on the
     *  dedicated animation thread so a busy main thread — a long JS
     *  dispatch, a stalled capability call — cannot freeze route motion:
     *  JavaScript configured the transition; the host evaluates it. */
    private fun beginRouteTransition(from: DisplayListScene, to: DisplayListScene, spec: SceneTransition) {
        val state = RouteTransitionState(from, to, spec, SystemClock.uptimeMillis(), scrollY)
        val handler = ensureTransitionHandler()
        synchronized(paintLock) {
            activeRouteTransition = state
            handler.post(transitionFrames(state, handler))
        }
    }

    private fun transitionFrames(state: RouteTransitionState, handler: Handler): Runnable = object : Runnable {
        override fun run() {
            synchronized(paintLock) {
                if (activeRouteTransition !== state) return
                val elapsed = SystemClock.uptimeMillis() - state.startUptimeMs
                val raw = SceneTransitionEvaluator.progress(elapsed, state.spec.durationMs)
                transitionFrameCountForTest++
                val canvas = if (isSurfaceValid) lockDrawCanvas() else null
                if (canvas != null) {
                    try {
                        if (raw >= 1f) renderDisplayList(canvas, state.to)
                        else renderTransitionFrame(canvas, state, raw)
                    } finally {
                        holder.unlockCanvasAndPost(canvas)
                    }
                }
                // A live surface that couldn't post still has old pixels.
                // Keep input closed and retry rather than settling on time alone.
                if (raw < 1f || (isSurfaceValid && canvas == null)) {
                    handler.postDelayed(this, FRAME_DELAY_MS)
                } else {
                    activeRouteTransition = null
                    awaitingSettledPaint = false
                }
            }
        }
    }

    private fun clearRouteTransition() {
        synchronized(paintLock) {
            if (activeRouteTransition == null) return
            transitionHandler?.removeCallbacksAndMessages(null)
            activeRouteTransition = null
            awaitingSettledPaint = true
        }
    }

    private fun ensureTransitionHandler(): Handler {
        var thread = transitionAnim
        if (thread == null || !thread.isAlive) {
            thread = HandlerThread("tenun-route-transition").apply { start() }
            transitionAnim = thread
            transitionHandler = Handler(thread.looper)
        }
        return transitionHandler!!
    }

    /** One interpolated frame: the outgoing scene exits as the incoming
     *  enters, along the shared easing curve. Alpha rides saveLayerAlpha —
     *  the software canvas has no global alpha. */
    private fun renderTransitionFrame(canvas: Canvas, state: RouteTransitionState, rawProgress: Float) {
        val to = state.to
        val scale = if (to.designWidth > 0) width / to.designWidth else 1f
        val frame = SceneTransitionEvaluator.frame(state.spec, rawProgress, to.designWidth)
        canvas.drawColor(Color.parseColor(to.background))
        canvas.save()
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, to.designWidth, height / scale)
        drawSceneLayer(canvas, state.from, frame.fromDx, frame.fromAlpha, state.scrollY)
        drawSceneLayer(canvas, to, frame.toDx, frame.toAlpha, state.scrollY)
        canvas.restore()
    }

    /** One scene body under a horizontal translate and alpha, clipped to
     * the viewport. Design units (the caller scaled); alpha rides
     * saveLayerAlpha — the software canvas has no global alpha. The body
     * keeps the route's scroll offset (TN-183): both layers paint under
     * the SAME snapshotted scrollY, exactly like the settled renderer and
     * the browser twin's paintScene(from/to, scrollY). */
    private fun drawSceneLayer(canvas: Canvas, scene: DisplayListScene, dx: Float, alpha: Float, scrollY: Float) {
        val scale = if (scene.designWidth > 0) width / scene.designWidth else 1f
        val visibleHeight = height / scale
        val anchorBase = (visibleHeight - reservedBottomInset).coerceAtLeast(0f)
        canvas.save()
        var layered = false
        if (alpha < 1f) {
            canvas.saveLayerAlpha(dx, 0f, dx + scene.designWidth, visibleHeight, (alpha * 255).toInt())
            layered = true
        }
        canvas.translate(dx, 0f)
        canvas.clipRect(-dx, 0f, -dx + scene.designWidth, visibleHeight)
        renderDisplayListOps(canvas, scene, visibleHeight, scrollY, anchorBase)
        if (layered) canvas.restore()
        canvas.restore()
    }

    /** The ops body of renderDisplayList without background/bounds effects —
     * shared by plain rendering and transition layers. The scrollable body
     * translates by -scrollY INSIDE the caller's viewport clip (the settled
     * renderDisplayList rule); fixed overlays stay viewport-pinned. */
    private fun renderDisplayListOps(
        canvas: Canvas,
        dl: DisplayListScene,
        visibleHeight: Float,
        scrollY: Float,
        anchorBase: Float = (visibleHeight - reservedBottomInset).coerceAtLeast(0f)
    ) {
        canvas.save()
        canvas.translate(0f, -scrollY)
        for (op in dl.ops) {
            if (!op.isFixed()) paintDisplayListOp(canvas, op, visibleHeight)
        }
        canvas.restore()
        for (op in dl.ops) {
            if (op.isFixed()) paintDisplayOp(canvas, op, anchorBase)
        }
    }

    /**
     * Display-list touch handling: drag to scroll (in design units), tap
     * to dispatch the hit region's action back into the engine, and a
     * hold past the long-press timeout to dispatch a "long-press"
     * region (TN-148 — a fired long-press suppresses that press's tap).
     * The committed scene after the dispatch is what gets drawn.
     */
    /** TN-161: the region under a touch point, or null for whole-scene scroll. */
    private var activeScrollRegion: DisplayListScene.Op.ScrollRegionOp? = null

    private fun scrollRegionUnder(dl: DisplayListScene, x: Float, y: Float): DisplayListScene.Op.ScrollRegionOp? {
        val designX = x / dlScale
        val viewportY = y / dlScale
        var hit: DisplayListScene.Op.ScrollRegionOp? = null
        for (op in dl.ops) {
            if (op is DisplayListScene.Op.ScrollRegionOp) {
                val top = op.y - scrollY
                if (designX >= op.x && designX <= op.x + op.w &&
                    viewportY >= top && viewportY <= top + op.h
                ) {
                    hit = op // later regions paint above earlier ones
                }
            }
        }
        return hit
    }

    /** Routes a scroll delta: an active region scrolls itself (clamped);
     *  otherwise the whole scene scrolls as before. Paint-only, never layout. */
    private fun scrollBy(delta: Float) {
        val region = activeScrollRegion
        if (region != null) {
            val max = (region.contentHeight - region.h).coerceAtLeast(0f)
            regionOffsets[region.id] = ((regionOffsets[region.id] ?: 0f) + delta).coerceIn(0f, max)
        } else {
            scrollY = (scrollY + delta).coerceIn(0f, maxScroll)
        }
    }

    private fun onDisplayListTouch(action: Int, scene: DisplayListScene, x: Float, y: Float): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = x
                touchDownY = y
                touchLastY = y
                // TN-161: the region under the DOWN point owns this gesture.
                activeScrollRegion = scrollRegionUnder(scene, x, y)
                scheduleLongPress(scene, x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = touchLastY - y
                touchLastY = y
                // Slop is axis-agnostic: a horizontal drag past slop also
                // ends the long-press wait (the hold timer hit-tests the
                // DOWN point — a finger that wandered sideways must not
                // still trigger it).
                if (!isScrolling &&
                    (Math.abs(y - touchDownY) > touchSlop || Math.abs(x - touchDownX) > touchSlop)
                ) {
                    isScrolling = true
                    cancelLongPressTimer()
                }
                if (isScrolling) {
                    scrollBy(dy / dlScale)
                    redraw()
                }
            }
            MotionEvent.ACTION_UP -> {
                val tap = !isScrolling && !longPressFired
                cancelTouchGesture()
                if (tap) dispatchRegionHit(scene, x, y, action = "tap")
            }
        }
        return true
    }

    private fun scheduleLongPress(scene: DisplayListScene, downX: Float, downY: Float) {
        val runnable = Runnable {
            longPressRunnable = null
            val owner = touchOwner ?: return@Runnable
            // A replacement retires the press, including its delayed hold.
            if (!isScrolling && touchScene === scene && ownsTouch(owner, scene) &&
                dispatchRegionHit(scene, downX, downY, action = "long-press") && touchScene === scene
            ) longPressFired = true
        }
        longPressRunnable = runnable
        mainHandler.postDelayed(runnable, longPressTimeoutMs)
    }

    private fun cancelLongPressTimer() {
        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun cancelTouchGesture() {
        cancelLongPressTimer()
        touchOwner = null
        touchScene = null
        touchPointerId = -1
        activeScrollRegion = null
        isScrolling = false
        longPressFired = false
    }

    /** Hit-test the press's scene, not the scene a later commit may display. */
    private fun dispatchRegionHit(dl: DisplayListScene, x: Float, y: Float, action: String): Boolean {
        if (sceneHolder.current !== dl || displaySceneEngine() == null) return false
        val designX = x / dlScale
        val viewportY = y / dlScale
        // Hit regions mirror the paint anchors: fixed taps live above the
        // reserved IME inset, never behind the keyboard.
        val anchorBase = (height / dlScale - reservedBottomInset).coerceAtLeast(0f)
        // Topmost painted region wins: the LAST containing region is the
        // one the user sees — required for overlays. TN-161: taps tagged
        // with a scroll region resolve in that region's CONTENT space (the
        // region's viewport box scrolls with the scene; its own paint
        // offset translates content). One reverse scan keeps topmost-wins
        // across both kinds.
        val regions = HashMap<String, DisplayListScene.Op.ScrollRegionOp>()
        for (op in dl.ops) {
            if (op is DisplayListScene.Op.ScrollRegionOp) regions[op.id] = op
        }
        val hit = dl.taps.lastOrNull { tap ->
            if (tap.action != action) return@lastOrNull false
            if (tap.scroll == null) {
                return@lastOrNull tap.contains(designX, viewportY, anchorBase, scrollY)
            }
            val region = regions[tap.scroll] ?: return@lastOrNull false
            val regionTop = region.y - scrollY
            if (designX < region.x || designX > region.x + region.w) return@lastOrNull false
            if (viewportY < regionTop || viewportY > regionTop + region.h) return@lastOrNull false
            val contentY = viewportY - regionTop + regionOffset(region)
            val contentX = designX - region.x
            contentX >= tap.x && contentX <= tap.x + tap.w &&
                contentY >= tap.y && contentY <= tap.y + tap.h
        }
        if (hit == null) return false
        dispatchSceneAction(dl, hit.action, hit.payloadJson)
        // Matching a region consumes the gesture even if its handler throws.
        // In particular, a failed long-press must not become a tap on release.
        return true
    }

    /**
     * P1-01: tag a gesture payload with the ACCEPTED scene's generation
     * (the scene actually on screen), so JS routes it through exactly
     * that generation's bindings — never a rejected candidate's. Legacy
     * scenes carry no generation and dispatch untagged.
     */
    private fun taggedPayload(payloadJson: String?, sceneGen: Long?): String {
        if (sceneGen == null) return payloadJson ?: "{}"
        val payload = try {
            JSONObject(payloadJson ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        return payload.put("sceneGen", sceneGen).toString()
    }

    /**
     * TN-180: the ONE dispatch path touch and accessibility share —
     * semantic ACTION_CLICK dispatches the identical "tap"/"long-press"
     * a finger does (ADR-0025 rule 3).
     */
    private fun dispatchSceneAction(
        scene: DisplayListScene,
        action: String,
        payloadJson: String?,
        afterSync: ((DisplayListScene) -> Unit)? = null
    ): Boolean {
        if (transitionBlocksInput()) return false
        val eng = displaySceneEngine()?.takeIf { sceneHolder.ownsScene(it, scene) } ?: return false
        val payload = taggedPayload(payloadJson, scene.sceneGen)
        // A failed handler keeps the last committed scene and cannot satisfy
        // the OTA trial's dispatch criterion, regardless of input source.
        if (eng.dispatchActionResult(action, payload) == null || engine !== eng) return false
        // The committed scene arrives via tenun_commit;
        // the dispatch return value is engine state.
        if (syncFromEngine(eng) && afterSync != null) {
            sceneHolder.current?.takeIf { sceneHolder.ownsScene(eng, it) }?.let(afterSync)
        }
        redraw()
        // Trial evidence still records handler success, not acceptance of
        // the resulting scene. OTA confirmation policy is a separate slice.
        if (!dispatchedOnce) {
            dispatchedOnce = true
            onFirstSuccessfulDispatch?.invoke()
        }
        return true
    }

    /* ----------------- TN-180: accessibility bridge (TN-091 slice 1) ----------------- */

    private val semanticsBridgeState = SemanticsBridgeState()
    private var accessibilityProvider: TenunAccessibilityProvider? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? {
        val existing = accessibilityProvider
        if (existing != null) return existing
        val provider = TenunAccessibilityProvider(accessibilityHost, semanticsBridgeState)
        accessibilityProvider = provider
        return provider
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // The surface is a container of virtual semantic nodes; screen
        // readers enumerate them through the node provider above.
        info.className = "android.view.View"
    }

    private data class EditorViewport(
        val width: Int, val height: Int, val scale: Float, val inset: Float,
        val scrollY: Float, val regionScroll: Float?
    )

    private fun editorViewport(scene: DisplayListScene, node: SceneSemantics.Node) = EditorViewport(
        width, height, dlScale, reservedBottomInset, scrollY,
        scene.ops.filterIsInstance<DisplayListScene.Op.ScrollRegionOp>()
            .singleOrNull { it.id == node.scroll }?.let(::regionOffset)
    )

    private val accessibilityHost = object : AccessibilityHost {
        override val hostView: TenunSurfaceView get() = this@TenunSurfaceView

        private fun sceneFor(node: SceneSemantics.Node): DisplayListScene? =
            sceneHolder.current?.takeIf { scene -> scene.semantics?.nodes?.any { it === node } == true }

        override fun dispatchSemanticAction(node: SceneSemantics.Node, action: String): Boolean {
            val scene = sceneFor(node) ?: return false
            if (node.disabled) return false
            val tapId = (if (action == "long-press") node.longPressTapId else node.pressTapId) ?: return false
            // Use the generation that supplied this node and its tap id.
            return dispatchSceneAction(scene, action, "{\"id\":$tapId}")
        }

        override fun canSetSemanticText(node: SceneSemantics.Node): Boolean {
            val scene = sceneFor(node) ?: return false
            if (node.disabled || displaySceneEngine() == null) return false
            return textInputSession.current?.id == node.id ||
                (scene.semantics?.ownerId != null && !node.id.startsWith("sem@") && node.pressTapId != null) ||
                scene.canStartOwnerlessTextEdit(node)
        }

        override fun setSemanticText(node: SceneSemantics.Node, text: String): Boolean {
            if (transitionBlocksInput() || node.role != "textfield" || node.readOnly || node.disabled) return false
            val scene = sceneFor(node) ?: return false
            val owner = displaySceneEngine() ?: return false
            var editScene = scene
            var focusedToken = textInputSession.token()?.takeIf { it.id == node.id }
            val viewport = if (focusedToken == null && scene.semantics?.ownerId == null) editorViewport(scene, node) else null
            if (focusedToken == null) {
                val tapId = node.pressTapId ?: return false
                val virtualId = semanticsBridgeState.virtualIdFor(node.id) ?: return false
                // Only the accepted response to this exact tap can grant
                // a one-shot continuation, before dispatch callbacks run.
                if (!dispatchSceneAction(scene, "tap", "{\"id\":$tapId}") { applied ->
                    if (scene.semantics?.ownerId == null) {
                        if (!applied.isOwnerlessFocusResponseTo(scene, node)) return@dispatchSceneAction
                    } else if (semanticsBridgeState.virtualIdFor(node.id) != virtualId) {
                        return@dispatchSceneAction
                    }
                    val adopted = textInputSession.current ?: return@dispatchSceneAction
                    if (adopted.id != node.id || applied.focusedEditableInput()?.input !== adopted) return@dispatchSceneAction
                    editScene = applied
                    focusedToken = textInputSession.token()
                }) return false
            }
            val token = focusedToken ?: return false
            if (transitionBlocksInput() || !sceneHolder.ownsScene(owner, editScene) ||
                (viewport != null && viewport != editorViewport(editScene, node))
            ) return false
            // ACTION_SET_TEXT is a full replacement by Android contract:
            // selection collapses to the end and no composition survives.
            val value = TextInputValue(text, TextInputSelection(text.length, text.length), null)
            return dispatchTextEdit(owner, token, value)
        }

        override fun semanticBounds(node: SceneSemantics.Node): Rect {
            val scene = sceneHolder.current ?: return Rect()
            val scale = if (scene.designWidth > 0) dlScale else 1f
            // Where the node paints NOW: scene scroll for scene-space
            // nodes, the region's viewport + paint offset for content
            // nodes (the tap hit-test coordinate model).
            val dx: Float
            val dy: Float
            if (node.scroll != null) {
                val region = scene.ops.asSequence()
                    .filterIsInstance<DisplayListScene.Op.ScrollRegionOp>()
                    .firstOrNull { it.id == node.scroll }
                    ?: return Rect()
                dx = (region.x + node.x) * scale
                dy = (region.y - scrollY + node.y - regionOffset(region)) * scale
            } else {
                dx = node.x * scale
                dy = (node.y - scrollY) * scale
            }
            val left = dx.toInt()
            val top = dy.toInt()
            val right = (dx + node.w * scale).toInt()
            val bottom = (dy + node.h * scale).toInt()
            return Rect(left, top, right, bottom)
        }

        override fun screenOffset(): Pair<Int, Int> {
            val location = IntArray(2)
            hostView.getLocationOnScreen(location)
            return Pair(location[0], location[1])
        }

        override fun sendVirtualViewEvent(virtualViewId: Int, eventType: Int) {
            // Virtual-view events route through the parent (the framework
            // helper pattern): sendAccessibilityEvent takes a type int, and
            // a no-op when no service is connected is exactly right.
            val event = AccessibilityEvent.obtain(eventType)
            event.setSource(hostView, virtualViewId)
            event.packageName = hostView.context.packageName
            event.className = "android.view.View"
            event.isEnabled = true
            hostView.parent?.requestSendAccessibilityEvent(hostView, event) ?: event.recycle()
        }

        override fun announce(text: String) {
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT)
            event.setSource(hostView)
            event.packageName = hostView.context.packageName
            event.className = "android.view.View"
            event.isEnabled = true
            event.text.add(text)
            hostView.parent?.requestSendAccessibilityEvent(hostView, event) ?: event.recycle()
        }
    }

    /** Applied-scene hook: advance the bridge and emit its diff as events. */
    private fun onSemanticsCommitted(semantics: SceneSemantics?, legacyNavigation: Boolean = false) {
        val diff = semanticsBridgeState.onSceneCommitted(semantics, legacyNavigation)
        if (!isShown || context.getSystemService(AccessibilityManager::class.java)?.isEnabled != true) return
        if (diff.structureChanged) {
            // Services cache the host node's child list, not just individual nodes.
            sendAccessibilityEventUnchecked(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
                contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
            })
        }
        for (virtualId in diff.changedVirtualIds) {
            accessibilityHost.sendVirtualViewEvent(virtualId, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
        for (text in diff.announcements) {
            accessibilityHost.announce(text)
        }
    }

    private fun renderScene(canvas: Canvas) {
        val dl = sceneHolder.current
        if (dl != null) {
            renderDisplayList(canvas, dl)
            return
        }
        // A rejected first commit is an explicit incompatible-bundle state —
        // never the unrelated legacy notes screen, which would make the
        // application appear to have loaded.
        if (sceneHolder.hasRejection) {
            renderIncompatibleScene(canvas)
            return
        }
        renderNotesScene(canvas)
    }

    /** Explicit fail-closed outcome: the bundle needs a newer host APK. */
    private fun renderIncompatibleScene(canvas: Canvas) {
        canvas.drawColor(Color.parseColor("#101014"))
        textPaint.color = Color.parseColor("#FF5A5F")
        textPaint.textSize = 30f
        canvas.drawText("Application bundle incompatible with this host", 40f, 120f, textPaint)
        textPaint.color = Color.parseColor("#9AA3B2")
        textPaint.textSize = 22f
        canvas.drawText("Update the app to run this bundle.", 40f, 170f, textPaint)
        val reason = sceneHolder.lastRejection
        if (reason != null) {
            canvas.drawText(reason.take(60), 40f, 220f, textPaint)
        }
    }

    /** Design-unit scale and whole-scene scroll extent from the committed
     *  scene and the current view size — shared by the draw path (every
     *  frame) and syncFromScene (TN-183: bounds exist before first draw). */
    private fun recomputeScrollExtent(dl: DisplayListScene) {
        dlScale = if (dl.designWidth > 0) width / dl.designWidth else 1f
        val visibleHeight = height / dlScale
        maxScroll = (dl.contentHeight - visibleHeight).coerceAtLeast(0f)
    }

    private fun renderDisplayList(canvas: Canvas, dl: DisplayListScene) {
        recomputeScrollExtent(dl)
        val visibleHeight = height / dlScale
        // Fixed anchors anchor against the space the RUNTIME laid out for:
        // the IME inset the bundle reserved comes off the bottom (plan A2),
        // so bottom chrome paints above the keyboard instead of behind it.
        val anchorBase = (visibleHeight - reservedBottomInset).coerceAtLeast(0f)
        scrollY = scrollY.coerceIn(0f, maxScroll)

        canvas.drawColor(Color.parseColor(dl.background))
        canvas.save()
        canvas.scale(dlScale, dlScale)
        // TN-161 review fix (P1 #3): the clip is established in VIEWPORT
        // space BEFORE the content translate. Canvas fixes a clip in device
        // space when applied — clipping to [scrollY, scrollY+visible] and
        // then translating blanked the top scrollY units and could hide the
        // whole scrolling layer.
        canvas.clipRect(0f, 0f, dl.designWidth, visibleHeight)
        canvas.translate(0f, -scrollY)
        for (op in dl.ops) {
            if (!op.isFixed()) paintDisplayListOp(canvas, op, visibleHeight)
        }
        canvas.restore()

        canvas.save()
        canvas.scale(dlScale, dlScale)
        canvas.clipRect(0f, 0f, dl.designWidth, visibleHeight)
        for (op in dl.ops) {
            if (op.isFixed()) paintDisplayOp(canvas, op, anchorBase)
        }
        canvas.restore()
    }

    /** TN-161 per-region paint offsets — host-owned scroll state, keyed by region id. */
    private val regionOffsets = HashMap<String, Float>()

    private fun regionOffset(region: DisplayListScene.Op.ScrollRegionOp): Float {
        val max = (region.contentHeight - region.h).coerceAtLeast(0f)
        return (regionOffsets[region.id] ?: 0f).coerceIn(0f, max)
    }

    /** TN-161 scroll-region-aware dispatch into paintDisplayOp. */
    private fun paintDisplayListOp(canvas: Canvas, op: DisplayListScene.Op, visibleHeight: Float) {
        if (op is DisplayListScene.Op.ScrollRegionOp) {
            // The region's viewport box (already in scene coordinates, so it
            // scrolls with the scene) clips its content; the region's own
            // paint offset translates it. Scrolling changes paint only.
            val offset = regionOffset(op)
            canvas.save()
            canvas.clipRect(op.x, op.y, op.x + op.w, op.y + op.h)
            // TN-165: children are in content space RELATIVE TO THE REGION.
            // Hit-testing already subtracts the region origin; painting must
            // add it back, or a region at (20,100) clips its first rows away
            // (they painted at scene (0,0) while their taps still hit —
            // invisible content with working hit-testing).
            canvas.translate(op.x, op.y - offset)
            for (nested in op.ops) paintDisplayOp(canvas, nested, visibleHeight)
            canvas.restore()
            return
        }
        paintDisplayOp(canvas, op, visibleHeight)
    }

    private fun anchorOffset(anchor: String?, anchorSize: Float?, visibleHeight: Float): Float {
        if (anchorSize == null) return 0f
        return when (anchor) {
            "bottom" -> visibleHeight - anchorSize
            "center" -> (visibleHeight - anchorSize) / 2f
            else -> 0f
        }
    }

    private fun paintDisplayOp(canvas: Canvas, op: DisplayListScene.Op, visibleHeight: Float) {
        when (op) {
            // Scroll regions only reach paintDisplayListOp, never here.
            is DisplayListScene.Op.ScrollRegionOp -> return
            is DisplayListScene.Op.RectOp -> {
                val r = op.rect
                val dy = if (r.fixed) anchorOffset(r.anchor, r.anchorSize, visibleHeight) else 0f
                if (!r.stroked && r.shadow > 0f) {
                    val shadowPaint = fillPaint("#000000")
                    shadowPaint.alpha = 64
                    canvas.drawRoundRect(
                        r.x, r.y + dy + r.shadow / 2, r.x + r.w, r.y + dy + r.h + r.shadow / 2,
                        r.radius, r.radius, shadowPaint
                    )
                }
                val paint = if (r.stroked) {
                    outlinePaint(r.color, r.strokeWidth)
                } else if (r.colorTo != null) {
                    val gradient = android.graphics.LinearGradient(
                        r.x, r.y + dy, r.x, r.y + dy + r.h,
                        Color.parseColor(r.color),
                        Color.parseColor(r.colorTo),
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    fillPaint(r.color).apply { shader = gradient }
                } else {
                    fillPaint(r.color)
                }
                canvas.drawRoundRect(
                    r.x, r.y + dy, r.x + r.w, r.y + dy + r.h,
                    r.radius, r.radius, paint
                )
            }
            is DisplayListScene.Op.CircleOp -> {
                val dy = if (op.fixed) anchorOffset(op.anchor, op.anchorSize, visibleHeight) else 0f
                canvas.drawCircle(op.cx, op.cy + dy, op.r, fillPaint(op.color))
            }
            is DisplayListScene.Op.RingOp -> {
                val dy = if (op.fixed) anchorOffset(op.anchor, op.anchorSize, visibleHeight) else 0f
                val bounds = RectF(
                    op.cx - op.r, op.cy - op.r + dy, op.cx + op.r, op.cy + op.r + dy
                )
                if (op.track != null) {
                    val trackPaint = outlinePaint(op.track, op.strokeWidth).apply {
                        strokeCap = android.graphics.Paint.Cap.ROUND
                    }
                    canvas.drawArc(bounds, 0f, 360f, false, trackPaint)
                }
                if (op.progress > 0f) {
                    val sweep = 360f * op.progress.coerceAtMost(1f)
                    val arcPaint = outlinePaint(op.color, op.strokeWidth).apply {
                        strokeCap = android.graphics.Paint.Cap.ROUND
                    }
                    canvas.drawArc(bounds, -90f, sweep, false, arcPaint)
                }
            }
            is DisplayListScene.Op.LineOp -> {
                val dy = if (op.fixed) anchorOffset(op.anchor, op.anchorSize, visibleHeight) else 0f
                canvas.drawLine(op.x1, op.y1 + dy, op.x2, op.y2 + dy, outlinePaint(op.color, op.strokeWidth))
            }
            is DisplayListScene.Op.TextOp -> {
                val t = op.text
                val dy = if (t.fixed) anchorOffset(t.anchor, t.anchorSize, visibleHeight) else 0f
                textPaint.color = Color.parseColor(t.color)
                textPaint.textSize = t.size
                textPaint.typeface = if (t.weight >= 600) {
                    android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
                } else {
                    android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL)
                }
                var drawX = t.x
                if (t.width != null && t.align == "center") {
                    val measured = textPaint.measureText(t.text)
                    drawX = t.x + Math.max(0f, (t.width - measured) / 2f)
                }
                val clip = t.clip
                if (clip == null) {
                    canvas.drawText(t.text, drawX, t.y + dy, textPaint)
                } else {
                    val saved = canvas.save()
                    try {
                        canvas.clipRect(clip.x, clip.y + dy, clip.x + clip.w, clip.y + dy + clip.h)
                        canvas.drawText(t.text, drawX, t.y + dy, textPaint)
                    } finally {
                        canvas.restoreToCount(saved)
                    }
                }
            }
            is DisplayListScene.Op.TextInputOp -> Unit // Session metadata; normal ops paint it.
        }
    }

    private fun fillPaint(color: String): Paint =
        Paint().apply {
            this.color = Color.parseColor(color)
            style = Paint.Style.FILL
            isAntiAlias = true
        }

    private fun outlinePaint(color: String, width: Float): Paint =
        Paint().apply {
            this.color = Color.parseColor(color)
            style = Paint.Style.STROKE
            strokeWidth = width
            isAntiAlias = true
        }

    private fun renderNotesScene(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // Title Header
        canvas.drawText("TenunJS Mobile Prototype", 40f, 60f, textPaint)

        // Title Input Field
        canvas.drawRoundRect(titleRect, 12f, 12f, inputPaint)
        canvas.drawRoundRect(titleRect, 12f, 12f, if (activeField == "title") activeBorderPaint else inputBorderPaint)
        val displayTitle = if (titleField.displayText.isEmpty()) "Enter Title..." else titleField.displayText
        canvas.drawText(displayTitle, titleRect.left + 20f, titleRect.centerY() + 12f, if (titleField.displayText.isEmpty()) labelPaint else textPaint)

        // Details Input Field
        canvas.drawRoundRect(detailsRect, 12f, 12f, inputPaint)
        canvas.drawRoundRect(detailsRect, 12f, 12f, if (activeField == "details") activeBorderPaint else inputBorderPaint)
        val displayDetails = if (detailsField.displayText.isEmpty()) "Enter Details..." else detailsField.displayText
        canvas.drawText(displayDetails, detailsRect.left + 20f, detailsRect.centerY() + 12f, if (detailsField.displayText.isEmpty()) labelPaint else textPaint)

        // Add Button (label comes from the committed scene)
        canvas.drawRoundRect(buttonRect, 12f, 12f, buttonPaint)
        canvas.drawText(buttonLabel, buttonRect.left + 50f, buttonRect.centerY() + 12f, textPaint)

        // Entries List Header
        var currentY = 480f
        canvas.drawText("Committed Entries (${entries.size}):", 40f, currentY, labelPaint)
        currentY += 40f

        // Entry items
        for ((idx, entry) in entries.withIndex()) {
            canvas.drawText("${idx + 1}. $entry", 50f, currentY, textPaint)
            currentY += 45f
            if (currentY > height - 40f) break
        }
    }
}
