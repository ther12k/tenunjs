package id.my.tenun.embedder

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct installed-adapter evidence: real Android Editable/InputConnection and
 * the production JNI/QuickJS transport. The controlled script speaks the frozen
 * descriptor/event contract; framework TSX lowering has its separate shared-
 * bundle replay. These are NOT live soft-keyboard or rendered-screen journeys.
 */
@RunWith(AndroidJUnit4::class)
class DisplayListTextInputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun descriptor(view: TenunSurfaceView): TextInputDescriptor = view.committedSceneForTest().first!!
        .ops.filterIsInstance<DisplayListScene.Op.TextInputOp>().single().input

    private fun connection(view: TenunSurfaceView): InputConnection =
        view.onCreateInputConnection(EditorInfo()) ?: throw AssertionError("focused descriptor has no InputConnection")

    private fun command(view: TenunSurfaceView, action: String, payload: JSONObject = JSONObject()) {
        val engine = view.engine!!
        assertNotNull(engine.dispatchActionResult(action, textInputEventJson(payload)))
        view.syncFromScene(engine.getLatestScene())
    }

    private fun replace(view: TenunSurfaceView, text: String, base: Int, extent: Int = base): InputConnection {
        command(view, "TEST_VALUE", JSONObject().put("text", text)
            .put("selection", JSONObject().put("base", base).put("extent", extent)))
        return connection(view)
    }

    @Test
    fun selectionCompositionAndUtf16EditsRoundTripThroughProductionBridge() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                var ic = connection(view)
                assertEquals("A😀", ic.getTextBeforeCursor(20, 0).toString())
                assertEquals("BC", ic.getTextAfterCursor(20, 0).toString())
                assertTrue(ic.setSelection(4, 3))
                assertEquals("B", ic.getSelectedText(0).toString())
                assertEquals(TextInputSelection(4, 3), descriptor(view).selection)
                assertTrue(ic.commitText("Q", 1))
                assertEquals("A😀QC", descriptor(view).text)
                assertEquals(TextInputSelection(4, 4), descriptor(view).selection)

                assertTrue(ic.setSelection(1, 3))
                assertTrue(ic.setComposingText("k", 1))
                assertEquals("AkQC", descriptor(view).text)
                assertTrue(ic.setComposingText("ka", 1))
                assertEquals("AkaQC", descriptor(view).text)
                assertEquals(TextInputComposition(1, 3), descriptor(view).composing)
                assertTrue(ic.commitText("か", 1))
                assertEquals("AかQC", descriptor(view).text)
                assertNull(descriptor(view).composing)
                assertTrue(ic.setComposingRegion(0, 1))
                assertEquals(TextInputComposition(0, 1), descriptor(view).composing)
                assertTrue(ic.finishComposingText())
                assertEquals("AかQC", descriptor(view).text)
                assertNull(descriptor(view).composing)

                val obsolete = ic
                ic = replace(view, "a😀bc", 3)
                assertFalse(obsolete.commitText("stale", 1))
                assertNull(obsolete.getTextBeforeCursor(20, 0))
                assertTrue(ic.deleteSurroundingText(2, 1))
                assertEquals("ac", descriptor(view).text)
                assertEquals(TextInputSelection(1, 1), descriptor(view).selection)
                ic = replace(view, "a😀bc", 3)
                assertTrue(ic.deleteSurroundingTextInCodePoints(1, 1))
                assertEquals("ac", descriptor(view).text)
                ic = replace(view, "a😀bc", 3)
                assertTrue(ic.deleteSurroundingText(1, 0))
                assertEquals("a\uD83Dbc", descriptor(view).text)
                assertEquals("a\uD83D", ic.getTextBeforeCursor(20, 0).toString())

                ic = replace(view, "", 0)
                assertTrue(ic.setComposingText("チーム😀", 1))
                assertEquals(TextInputComposition(0, 5), descriptor(view).composing)
                assertTrue(ic.commitText("チーム🎉", 1))
                assertEquals("チーム🎉", descriptor(view).text)
                assertNull(descriptor(view).composing)

                ic = replace(view, "abcd", 1, 3)
                assertTrue(ic.commitText("XY", 0))
                assertEquals("aXYd", descriptor(view).text)
                assertEquals(TextInputSelection(1, 1), descriptor(view).selection)

                ic = replace(view, "ab", 1)
                val revision = descriptor(view).revision
                assertTrue(ic.beginBatchEdit())
                assertTrue(ic.setComposingText("k", 1))
                assertTrue(ic.setComposingText("ka", 1))
                assertEquals("ab", descriptor(view).text)
                ic.endBatchEdit()
                assertEquals("akab", descriptor(view).text)
                assertEquals(revision + 1, descriptor(view).revision)
                assertEquals(TextInputComposition(1, 3), descriptor(view).composing)
                val beforeRejected = descriptor(view)
                assertFalse(ic.commitText("bad\nline", 1))
                assertEquals(beforeRejected, descriptor(view))
                assertNull(ic.getExtractedText(null, 0))
                ic = connection(view)
                assertEquals(beforeRejected.text, ic.getExtractedText(null, 0)!!.text.toString())

                assertTrue(ic.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertFalse(descriptor(view).focused)
                assertNull(descriptor(view).composing)
                assertNull(view.onCreateInputConnection(EditorInfo()))
                assertFalse(ic.commitText("after submit", 1))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun controlledRewriteRetiresTheComposingConnectionBeforeItsNextEdit() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val ic = replace(view, "", 0)
                command(view, "TEST_TRANSFORM")
                assertTrue(ic.setComposingText("k", 1))
                assertEquals("K", descriptor(view).text)
                assertNull(descriptor(view).composing)
                assertFalse(ic.setComposingText("ka", 1))
                assertNull(ic.getTextBeforeCursor(10, 0))
                val replacement = connection(view)
                assertEquals("K", replacement.getTextBeforeCursor(10, 0).toString())
                assertTrue(replacement.setSelection(0, 1))
                assertTrue(replacement.setComposingText("か", 1))
                assertEquals("か", descriptor(view).text)
                assertEquals(TextInputComposition(0, 1), descriptor(view).composing)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun connectionsCannotCrossFieldRemovalRestoreSwapOrEngineDisposal() {
        instrumentation.runOnMainSync {
            val firstEngine = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8))
            val secondEngine = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = firstEngine
                var old = connection(view)
                // Both engines begin at session 1: numeric equality is not ownership.
                view.engine = secondEngine
                assertFalse(old.setSelection(0, 0))
                assertNull(old.getSelectedText(0))
                old = connection(view)
                command(view, "TEST_FOCUS", JSONObject().put("id", "details"))
                assertFalse(old.setComposingText("wrong field", 1))
                assertEquals("details", descriptor(view).id)
                old = connection(view)
                command(view, "TEST_READONLY")
                assertFalse(old.commitText("readonly", 1))
                assertNull(view.onCreateInputConnection(EditorInfo()))
                command(view, "TEST_FOCUS", JSONObject().put("id", "title"))
                old = connection(view)
                command(view, "TEST_RESTORE")
                assertFalse(old.deleteSurroundingText(1, 0))
                assertNull(old.getTextAfterCursor(10, 0))
                command(view, "TEST_FOCUS", JSONObject().put("id", "title"))
                old = connection(view)
                command(view, "TEST_REMOVE")
                assertFalse(old.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertNull(view.onCreateInputConnection(EditorInfo()))
                command(view, "TEST_FOCUS", JSONObject().put("id", "title"))
                old = connection(view)
                view.onWindowFocusChanged(false)
                assertFalse(old.setComposingText("inactive window", 1))
                assertNull(old.getTextBeforeCursor(10, 0))
                assertFalse(descriptor(view).focused)
                assertNull(view.onCreateInputConnection(EditorInfo()))
                view.onWindowFocusChanged(true)
                command(view, "TEST_FOCUS", JSONObject().put("id", "title"))
                old = connection(view)
                secondEngine.destroy()
                assertTrue(secondEngine.isDisposed)
                // Deliberately retain view.engine here: the disposed guard
                // still prevents native dispatch and surrounding-text queries.
                assertFalse(old.commitText("disposed", 1))
                assertNull(old.getTextBeforeCursor(10, 0))
                assertNull(view.onCreateInputConnection(EditorInfo()))
            } finally {
                view.engine = null
                firstEngine.destroy()
                secondEngine.destroy()
            }
        }
    }

    @Test
    fun retainedLegacyConnectionCannotEditReplacementOrReviveAfterSwappingBack() {
        instrumentation.runOnMainSync {
            val first = TenunEngine(LEGACY_BUNDLE.toByteArray(Charsets.UTF_8))
            val second = TenunEngine(LEGACY_BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            fun value(engine: TenunEngine) = engine.dispatchActionResult("TEST_VALUE", "{}")
            try {
                view.engine = first
                val old = connection(view)
                assertTrue(old.commitText("first", 1))
                assertEquals("first", value(first))
                view.engine = second
                val current = connection(view)
                assertTrue(current.commitText("next", 1))
                assertTrue(current.setComposingText("!", 1))
                assertEquals("next!", value(second))
                assertFalse(old.commitText("wrong engine", 1))
                assertFalse(old.setComposingText("wrong composition", 1))
                assertFalse(old.deleteSurroundingText(1, 0))
                assertEquals("next!", value(second))
                assertEquals("next!", view.getActiveFieldState().displayText)
                assertEquals("first", value(first))

                view.engine = first
                assertFalse(old.commitText("still retired", 1))
                assertFalse(current.deleteSurroundingText(1, 0))
                assertEquals("first", value(first))
            } finally {
                view.engine = null
                first.destroy()
                second.destroy()
            }
        }
    }

    @Test
    fun liveLegacyKeysEditSynchronouslyAndNeverReachTheReplacementEditor() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var view: TenunSurfaceView
        val engines = mutableListOf<TenunEngine>()
        lateinit var old: InputConnection
        var windowKeys = 0
        try {
            scenario.onActivity { activity ->
                view = TenunSurfaceView(activity)
                val legacy = TenunEngine(LEGACY_BUNDLE.toByteArray(Charsets.UTF_8)).also { engines.add(it) }
                val match = ViewGroup.LayoutParams.MATCH_PARENT
                activity.addContentView(view, ViewGroup.LayoutParams(match, match))
                assertTrue(view.requestFocus())
                view.setOnKeyListener { _, keyCode, _ ->
                    if (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_ENTER) windowKeys++
                    false
                }
                view.engine = legacy
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                old = connection(view)
                assertTrue(old.commitText("A😀", 1))
                val now = SystemClock.uptimeMillis()
                assertFalse(old.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_DEL, 0, KeyEvent.META_CTRL_ON)))
                assertEquals("A😀", engines.first().dispatchActionResult("TEST_VALUE", "{}"))
                assertTrue(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
                assertTrue(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
                assertEquals("A", engines.first().dispatchActionResult("TEST_VALUE", "{}"))
                assertTrue(old.setComposingText("B", 1))
                assertFalse(old.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON)))
                assertEquals("B", view.getActiveFieldState().composingText)
                assertFalse(old.setComposingRegion(0, 1))
                assertTrue(old.finishComposingText())
                assertEquals("AB", view.getActiveFieldState().committedText)
                assertEquals("", view.getActiveFieldState().composingText)
                assertTrue(old.setComposingText("C", 1))
                assertTrue(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                assertTrue(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                assertEquals("ABC", view.getActiveFieldState().committedText)
                assertEquals("ABC", engines.first().dispatchActionResult("TEST_VALUE", "{}"))
                assertTrue(old.setComposingText("D", 1))
                assertTrue(old.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertEquals("ABCD", view.getActiveFieldState().committedText)

                // Swap in the same main-thread turn as sendKeyEvent/Done,
                // before any queued window event would have been delivered.
                val replacement = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8)).also { engines.add(it) }
                view.engine = replacement
                connection(view)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertFalse(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
                assertFalse(old.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
                assertFalse(old.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertFalse(old.setComposingRegion(0, 0))
                assertFalse(old.finishComposingText())
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals("no legacy key reached the window's key target", 0, windowKeys)
                assertEquals("A😀BC", descriptor(view).text)
                assertEquals(0L, descriptor(view).revision)
                assertTrue(descriptor(view).focused)
            }
        } finally {
            try {
                scenario.onActivity {
                    if (engines.isNotEmpty()) view.engine = null
                    engines.forEach { it.destroy() }
                }
            } finally {
                scenario.close()
            }
        }
    }

    @Test
    fun retiredLegacyConnectionCannotWriteToAnotherFieldInTheSameEngine() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(LEGACY_BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val title = connection(view)
                assertTrue(title.setComposingText("title", 1))
                view.transferFocus("details")
                assertFalse(title.commitText("wrong field", 1))
                assertFalse(title.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
                assertFalse(title.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertEquals("title", view.titleField.committedText)
                assertEquals("", view.detailsField.displayText)
                assertTrue(connection(view).commitText("details", 1))
                assertEquals("details", view.detailsField.displayText)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    private fun touch(view: TenunSurfaceView, action: Int, y: Float = 30f) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 20f, y, 0)
        try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun retainedSceneDoesNotSendInputToReplacementEngineEvenWhenGenerationMatches() {
        instrumentation.runOnMainSync {
            val first = TenunEngine(generationBundle(initialVersion = 1))
            val second = TenunEngine(generationBundle(initialVersion = 999))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = first
                assertEquals(1L, view.committedSceneForTest().first!!.sceneGen!!)
                val oldConnection = connection(view)
                touch(view, MotionEvent.ACTION_DOWN)
                view.engine = second
                assertEquals(1L, view.committedSceneForTest().first!!.sceneGen!!)
                touch(view, MotionEvent.ACTION_UP)
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP)
                assertFalse(oldConnection.commitText("wrong engine", 1))
                view.onWindowFocusChanged(true)
                assertNull(view.onCreateInputConnection(EditorInfo()))
                assertEquals(0, generationStats(first).getInt("taps"))
                assertEquals(0, generationStats(second).getInt("taps"))
                assertEquals(1, generationStats(second).getInt("rejections"))

                command(view, "TEST_RECOVER")
                assertEquals(2L, view.committedSceneForTest().first!!.sceneGen!!)
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP)
                assertEquals(1, generationStats(second).getInt("taps"))
            } finally {
                view.engine = null
                first.destroy()
                second.destroy()
            }
        }
    }

    @Test
    fun releaseAndScrollStayWithTheirDownSceneForBothWireModes() {
        instrumentation.runOnMainSync {
            for (versioned in listOf(true, false)) {
                val engine = TenunEngine(gestureBundle(versioned))
                val view = TenunSurfaceView(instrumentation.targetContext)
                try {
                    view.layout(0, 0, 320, 200)
                    view.engine = engine
                    touch(view, MotionEvent.ACTION_DOWN)
                    command(view, "TEST_REJECT")
                    touch(view, MotionEvent.ACTION_UP)
                    assertEquals("1", engine.dispatchActionResult("TEST_HITS"))
                    touch(view, MotionEvent.ACTION_DOWN)
                    command(view, "TEST_REPLACE")
                    touch(view, MotionEvent.ACTION_MOVE, y = -80f)
                    assertEquals(0f, view.committedSceneForTest().second, 0f)
                    val provider = view.accessibilityNodeProvider!!
                    val (_, item) = findNodeByLabel(provider, "Item")
                    val bounds = android.graphics.Rect()
                    item.getBoundsInParent(bounds)
                    assertEquals("stale drag must not move C's reused scroll region", 30, bounds.top)
                    touch(view, MotionEvent.ACTION_UP)
                    // Exercise an independent stale release, with no drag.
                    touch(view, MotionEvent.ACTION_DOWN)
                    command(view, "TEST_REPLACE")
                    touch(view, MotionEvent.ACTION_UP)
                    assertEquals("1", engine.dispatchActionResult("TEST_HITS"))
                    touch(view, MotionEvent.ACTION_DOWN)
                    touch(view, MotionEvent.ACTION_UP)
                    assertEquals("1,4", engine.dispatchActionResult("TEST_HITS"))
                } finally {
                    view.engine = null
                    engine.destroy()
                }
            }
        }
    }

    @Test
    fun holdTimerCannotDispatchToAnAcceptedReplacement() {
        lateinit var engine: TenunEngine
        lateinit var view: TenunSurfaceView
        instrumentation.runOnMainSync {
            engine = TenunEngine(gestureBundle(versioned = true))
            view = TenunSurfaceView(instrumentation.targetContext)
            view.layout(0, 0, 320, 200)
            view.engine = engine
            touch(view, MotionEvent.ACTION_DOWN)
            command(view, "TEST_REPLACE")
        }
        try {
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 100L)
            instrumentation.runOnMainSync {
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("", engine.dispatchActionResult("TEST_HITS"))
                touch(view, MotionEvent.ACTION_DOWN)
            }
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 100L)
            instrumentation.runOnMainSync {
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("hold:2", engine.dispatchActionResult("TEST_HITS")) // fresh hold; UP suppressed
            }
        } finally {
            instrumentation.runOnMainSync {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun secondPointerCannotInheritTapHoldOrDrag() {
        var downTime = 0L
        lateinit var view: TenunSurfaceView
        lateinit var engine: TenunEngine
        fun send(action: Int, vararg pointers: Triple<Int, Float, Float>) {
            if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
            val properties = Array(pointers.size) { i -> MotionEvent.PointerProperties().apply {
                id = pointers[i].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coordinates = Array(pointers.size) { i -> MotionEvent.PointerCoords().apply {
                x = pointers[i].second
                y = pointers[i].third
                pressure = 1f
                size = 1f
            } }
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, pointers.size,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        fun itemTop(): Int {
            val (_, item) = findNodeByLabel(view.accessibilityNodeProvider!!, "Item")
            val bounds = android.graphics.Rect()
            item.getBoundsInParent(bounds)
            return bounds.top
        }
        val first = Triple(7, 20f, 30f)
        val second = Triple(9, 180f, 30f)
        fun replacePointer() {
            send(MotionEvent.ACTION_DOWN, first)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, second)
            send(MotionEvent.ACTION_POINTER_UP, first, second) // pointer index 0 leaves
        }
        instrumentation.runOnMainSync {
            engine = TenunEngine(gestureBundle(versioned = true))
            view = TenunSurfaceView(instrumentation.targetContext)
            view.layout(0, 0, 320, 200)
            view.engine = engine
        }
        try {
            instrumentation.runOnMainSync {
                replacePointer()
                send(MotionEvent.ACTION_UP, second)
                assertEquals("neither finger's target is tapped", "", engine.dispatchActionResult("TEST_HITS"))
                // Separate the hold from the quick release so the old hold
                // couldn't mask a tap-substitution failure by consuming UP.
                replacePointer()
            }
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 100L)
            instrumentation.runOnMainSync {
                send(MotionEvent.ACTION_UP, second)
                assertEquals("the hold timer was canceled", "", engine.dispatchActionResult("TEST_HITS"))

                replacePointer()
                send(MotionEvent.ACTION_MOVE, Triple(9, 180f, -80f))
                send(MotionEvent.ACTION_CANCEL, second)
                assertEquals("no inherited scroll", 30, itemTop())

                send(MotionEvent.ACTION_DOWN, first)
                send(MotionEvent.ACTION_CANCEL, first)
                send(MotionEvent.ACTION_UP, first)
                assertEquals("cancel also retires ordinary presses", "", engine.dispatchActionResult("TEST_HITS"))
                send(MotionEvent.ACTION_DOWN, first)
                send(MotionEvent.ACTION_UP, second)
                assertEquals("a mismatched pointer ID cannot finish a press", "", engine.dispatchActionResult("TEST_HITS"))
                send(MotionEvent.ACTION_DOWN, first)
                send(MotionEvent.ACTION_UP, first)
                assertEquals("single-pointer tap still works", "1", engine.dispatchActionResult("TEST_HITS"))
                send(MotionEvent.ACTION_DOWN, first)
                send(MotionEvent.ACTION_MOVE, Triple(7, 20f, -80f))
                send(MotionEvent.ACTION_UP, first)
                assertEquals("single-pointer drag still works", -80, itemTop())
                assertEquals("drag did not tap", "1", engine.dispatchActionResult("TEST_HITS"))
            }
        } finally {
            instrumentation.runOnMainSync {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun transitionBlocksIncomingActionsUntilSettleAndPlainCommitRetiresItsPainter() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var engine: TenunEngine
        lateinit var view: TenunSurfaceView
        var engineCreated = false
        fun transition(durationMs: Int) = command(view, "TEST_TRANSITION", JSONObject().put("durationMs", durationMs))
        try {
            scenario.onActivity { activity ->
                view = TenunSurfaceView(activity)
                engine = TenunEngine(gestureBundle(versioned = true))
                engineCreated = true
                activity.addContentView(view, ViewGroup.LayoutParams(320, 200))
                view.engine = engine
            }
            val surfaceDeadline = SystemClock.uptimeMillis() + 4_000L
            var surfaceReady: Boolean
            do {
                surfaceReady = false
                instrumentation.runOnMainSync { surfaceReady = view.holder.surface.isValid && view.width == 320 }
                if (!surfaceReady) SystemClock.sleep(20)
            } while (!surfaceReady && SystemClock.uptimeMillis() < surfaceDeadline)
            assertTrue("transition test requires a drawable surface", surfaceReady)
            instrumentation.runOnMainSync {
                touch(view, MotionEvent.ACTION_DOWN)
                transition(1000)
                view.syncFromEngine(engine) // exact replay must not retire the painter
                assertTrue(view.isTransitionActiveForTest)
                touch(view, MotionEvent.ACTION_UP) // press started on outgoing scene
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP) // entirely during interpolation
                val provider = view.accessibilityNodeProvider!!
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_MOVE, y = -80f)
                touch(view, MotionEvent.ACTION_UP, y = -80f)
                val bounds = android.graphics.Rect()
                findNodeByLabel(provider, "Item").second.getBoundsInParent(bounds)
                assertEquals("the incoming scroll region cannot move yet", 30, bounds.top)
                val (incoming, _) = findNodeByLabel(provider, "Action")
                assertFalse(provider.performAction(incoming, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertFalse(provider.performAction(incoming, AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
                assertEquals("", engine.dispatchActionResult("TEST_HITS"))
                touch(view, MotionEvent.ACTION_DOWN) // held through settle
            }
            val deadline = SystemClock.uptimeMillis() + 4_000L
            while (view.isTransitionActiveForTest && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            instrumentation.runOnMainSync {
                assertFalse(view.isTransitionActiveForTest)
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("", engine.dispatchActionResult("TEST_HITS"))
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("2", engine.dispatchActionResult("TEST_HITS"))

                touch(view, MotionEvent.ACTION_DOWN)
                transition(5000)
                assertTrue(view.isTransitionActiveForTest)
            }
            val frameStart = view.transitionFrameCountForTest
            val frameDeadline = SystemClock.uptimeMillis() + 2_000L
            while (view.transitionFrameCountForTest == frameStart && SystemClock.uptimeMillis() < frameDeadline) {
                SystemClock.sleep(20)
            }
            assertTrue("the superseded painter was running", view.transitionFrameCountForTest > frameStart)
            instrumentation.runOnMainSync {
                command(view, "TEST_REJECT")
                assertTrue("rejection does not retire accepted animation", view.isTransitionActiveForTest)
                command(view, "TEST_REPLACE")
                assertFalse("plain replacement retires the old painter", view.isTransitionActiveForTest)
                touch(view, MotionEvent.ACTION_UP) // outgoing press released after retirement
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("2,5", engine.dispatchActionResult("TEST_HITS"))
            }
            val retiredFrameCount = view.transitionFrameCountForTest
            SystemClock.sleep(100L)
            assertEquals("no frames from the retired painter", retiredFrameCount, view.transitionFrameCountForTest)
        } finally {
            try {
                if (engineCreated) instrumentation.runOnMainSync {
                    view.engine = null
                    engine.destroy()
                }
            } finally {
                scenario.close()
            }
        }
    }

    @Test
    fun cachedRemoveCannotActivateTheIdenticalCartRowThatTakesItsPlace() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(cartBundle())
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (lamp, _) = findNodeByLabel(provider, "Remove")
                val before = view.committedSceneForTest().first!!.semantics!!.nodes.first()
                command(view, "TEST_REJECT")
                assertEquals(listOf("lamp", "chair"), view.committedSceneForTest().first!!.ops
                    .filterIsInstance<DisplayListScene.Op.TextOp>().map { it.text.text })
                assertTrue(provider.performAction(lamp, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals("chair", engine.dispatchActionResult("TEST_CART"))
                assertEquals(before, view.committedSceneForTest().first!!.semantics!!.nodes.single())
                assertNull(provider.createAccessibilityNodeInfo(lamp))
                assertFalse(provider.performAction(lamp, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertFalse(provider.performAction(lamp, AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
                assertFalse(provider.performAction(lamp, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                assertEquals("chair", engine.dispatchActionResult("TEST_CART"))
                val (chair, _) = findNodeByLabel(provider, "Remove")
                // Virtual scroll isn't implemented; even a current handle cannot scroll.
                assertFalse(provider.performAction(chair, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                assertTrue(provider.performAction(chair, AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
                assertEquals("chair", engine.dispatchActionResult("TEST_HOLD"))
                assertTrue(provider.performAction(chair, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals("", engine.dispatchActionResult("TEST_CART"))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    private fun cartBundle(): ByteArray = """
        (function () {
          var items=['lamp','chair'], hold='', candidate=0, accepted=0;
          function commit(version) {
            candidate++;
            tenun_commit(JSON.stringify({tenun:'display-list',version:version,sceneGen:candidate,
              designWidth:320,contentHeight:200,
              ops:items.map(function(item,i) { return {op:'text',x:10,y:25+30*i,text:item,color:'#FFFFFF'}; }),
              semantics:{semanticsVersion:1,ownerId:'cart#1',nodes:items.map(function(item,i) {
                var y=30*i;
                return {id:'sem@150,'+y+',100,30',role:'button',label:'Remove',bounds:{x:150,y:y,w:100,h:30},
                  actions:[{name:'press',tapId:2*i},{name:'long-press',tapId:2*i+1}]};
              })},
              taps:items.flatMap(function(item,i) { return ['tap','long-press'].map(function(action,j) {
                return {x:150,y:30*i,w:100,h:30,action:action,payload:{id:2*i+j}};
              }); })}));
          }
          globalThis.__tenun_dispatch_action=function(action,payloadJson) {
            var p=JSON.parse(payloadJson || '{}');
            if (action==='__TENUN_SCENE_RESULT') {
              if (p.sceneGen!==candidate) return JSON.stringify({applied:false});
              if (p.status==='accepted') accepted=candidate;
              return JSON.stringify({applied:true});
            }
            if (action==='TEST_CART') return items.join(',');
            if (action==='TEST_HOLD') return hold;
            if (action==='TEST_REJECT') commit(999);
            else {
              var i=Math.floor(p.id/2);
              if (p.sceneGen!==accepted || !items[i]) throw new Error('invalid target');
              if (action==='tap') { items.splice(i,1); commit(1); }
              else if (action==='long-press') hold=items[i];
              else throw new Error('unknown action');
            }
            return '{}';
          };
          commit(1);
        })();
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private fun gestureBundle(versioned: Boolean): ByteArray = """
        (function () {
          var generation=1, accepted=1, hits=[];
          function commit(version, durationMs) {
            var scene={tenun:'display-list',version:version,designWidth:320,contentHeight:800,
              ops:[{op:'scroll-region',id:'list',x:0,y:20,w:320,h:100,contentHeight:500,ops:[
                {op:'text',x:10,y:20,text:'Action '+generation,color:'#FFFFFF'}]}],
              semantics:{semanticsVersion:1,ownerId:'route#1',nodes:[{id:'item',role:'text',label:'Item',hint:'Item',scroll:'list',
                bounds:{x:10,y:10,w:280,h:64}},{id:'action',role:'button',label:'Action',
                scroll:'list',bounds:{x:10,y:0,w:140,h:64},
                actions:[{name:'press',tapId:0},{name:'long-press',tapId:1}]}]},
              taps:[{x:10,y:0,w:140,h:64,scroll:'list',action:'tap',payload:{id:0}},
                {x:10,y:0,w:140,h:64,scroll:'list',action:'long-press',payload:{id:1}},
                {x:150,y:0,w:140,h:64,scroll:'list',action:'tap',payload:{id:2}}]};
            if ($versioned) scene.sceneGen=generation;
            if (durationMs) scene.transition={kind:'slide',direction:'forward',durationMs:durationMs};
            tenun_commit(JSON.stringify(scene));
          }
          globalThis.__tenun_dispatch_action=function(action,payloadJson) {
            var p=JSON.parse(payloadJson || '{}');
            if (action==='__TENUN_SCENE_RESULT') {
              if (p.sceneGen!==generation) return JSON.stringify({applied:false});
              if (p.status==='accepted') accepted=generation;
              return JSON.stringify({applied:true});
            }
            if (action==='TEST_HITS') return hits.join(',');
            if (action==='TEST_REPLACE' || action==='TEST_REJECT' || action==='TEST_TRANSITION') {
              generation++;
              if (!$versioned && action!=='TEST_REJECT') accepted=generation;
              commit(action==='TEST_REJECT' ? 999 : 1, action==='TEST_TRANSITION' ? p.durationMs : null);
            } else if (action==='tap' || action==='long-press') {
              if ($versioned && p.sceneGen!==accepted) throw new Error('wrong scene generation');
              hits.push(action==='long-press' ? 'hold:'+accepted : p.id===2 ? 'other' : accepted);
            } else throw new Error('unknown action');
            return '{}';
          };
          commit(1);
        })();
    """.trimIndent().toByteArray(Charsets.UTF_8)

    @Test
    fun windowBlurAcknowledgesItsSceneBeforeNextTapWithoutReopeningEditor() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(generationBundle(initialVersion = 1))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val oldConnection = connection(view)
                view.onWindowFocusChanged(false)
                assertFalse(oldConnection.commitText("stale", 1))
                assertNull(view.onCreateInputConnection(EditorInfo()))
                assertEquals(2L, view.committedSceneForTest().first!!.sceneGen!!)
                assertFalse(descriptor(view).focused)
                assertEquals(2, generationStats(engine).getInt("accepted"))
                assertEquals(1, generationStats(engine).getInt("blurs"))
                view.onWindowFocusChanged(true)
                touch(view, MotionEvent.ACTION_DOWN)
                touch(view, MotionEvent.ACTION_UP)
                assertEquals(1, generationStats(engine).getInt("taps"))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun malformedLegacyCandidateDoesNotRetireAnAcceptedTransition() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(gestureBundle(versioned = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                command(view, "TEST_TRANSITION", JSONObject().put("durationMs", 5000))
                val accepted = view.committedSceneForTest().first!!
                assertTrue(view.isTransitionActiveForTest)
                assertFalse(view.syncFromScene("""{"root":{"children":[{"type":"button","text":"Not applied"},null]}}"""))
                assertSame(accepted, view.committedSceneForTest().first)
                assertTrue(view.isTransitionActiveForTest)
                assertTrue(view.syncFromScene("""{"root":{"children":[]}}"""))
                assertNull(view.committedSceneForTest().first)
                assertFalse(view.isTransitionActiveForTest)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    private fun generationStats(engine: TenunEngine): JSONObject =
        JSONObject(engine.dispatchActionResult("TEST_STATS", "{}")!!)

    private fun generationBundle(initialVersion: Int): ByteArray = """
        (function () {
          var generation=1, accepted=0, rejections=0, taps=0, blurs=0, focused=true;
          function commit(version) {
            tenun_commit(JSON.stringify({tenun:'display-list',version:version,sceneGen:generation,
              designWidth:320,contentHeight:480,background:'#101014',
              ops:[{op:'text-input',id:'title',x:10,y:20,w:280,h:64,text:'A',
                selection:{base:1,extent:1},composing:null,focused:focused,sessionId:focused?1:0,
                revision:0,keyboardType:'text',returnAction:'done',readOnly:false,label:'Title'}],
              taps:[{x:10,y:20,w:280,h:64,action:'tap',payload:{id:0}}]}));
          }
          globalThis.__tenun_dispatch_action=function(action,payloadJson) {
            var p=JSON.parse(payloadJson || '{}');
            if (action==='__TENUN_SCENE_RESULT') {
              var applied=p.sceneGen===generation && p.sceneGen!==accepted;
              if (applied && p.status==='accepted') accepted=p.sceneGen;
              if (applied && p.status==='rejected') rejections++;
              return JSON.stringify({applied:applied});
            }
            if (action==='TEST_STATS') return JSON.stringify({accepted:accepted,taps:taps,blurs:blurs,rejections:rejections});
            if (action==='tap') {
              // Count every invocation to expose cross-engine dispatch even if rejected.
              taps++;
              if (p.id!==0 || p.sceneGen!==accepted) throw new Error('wrong tap owner');
            } else if (action==='TEXT_BLUR') {
              if (!focused || p.sceneGen!==accepted || p.id!=='title' || p.sessionId!==1 || p.baseRevision!==0)
                throw new Error('wrong blur owner');
              blurs++; focused=false; generation++; commit(1);
            } else if (action==='TEST_RECOVER') {
              generation++; commit(1);
            } else throw new Error('unknown action');
            return '{}';
          };
          commit($initialVersion);
        })();
    """.trimIndent().toByteArray(Charsets.UTF_8)

    @Test
    fun focusedInputInsideAScrollRegionGetsAWorkingEditorSession() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(NESTED_BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                // Pre-TN-165 root-only discovery found no descriptor inside
                // the scroll region and the field silently had no editor.
                val ic = connection(view)
                assertEquals("A", ic.getTextBeforeCursor(20, 0).toString())
                assertTrue(ic.commitText("B", 1))
                assertEquals("AB", nestedDescriptor(view).text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun editorActionSurvivesAnIntentOnlyRestartOfItsOwnFlush() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val ic = connection(view)
                // The next accepted edit flips keyboard intent (text -> number):
                // the exact acknowledgement retires THIS connection mid-action.
                command(view, "TEST_FLIP_INTENT")
                assertTrue(ic.beginBatchEdit())
                assertTrue(ic.commitText("2", 1))
                // Done arrives before the batch closes (IMEs do this): the
                // flush adopts "A😀2BC" AND flips the intent. Pre-fix, the
                // retired connection refused its own trailing submit and the
                // Done press was silently swallowed.
                assertTrue(ic.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertEquals("A😀2BC", descriptor(view).text)
                assertFalse("submit ended the session", descriptor(view).focused)
                assertFalse("retired connection is inert", ic.commitText("after", 1))
                assertNull(view.onCreateInputConnection(EditorInfo()))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun accessibilityReplacementDuringABatchReconcilesAtTheBoundaryAndIsNotOverwritten() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(A11Y_BATCH_BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val ic = connection(view)
                val provider = view.accessibilityNodeProvider!!
                val (nodeId, _) = findNodeByLabel(provider, "Title")

                // A label no node carries must fail the test, not hang it.
                val missing = assertThrows(AssertionError::class.java) { findNodeByLabel(provider, "No such label") }
                assertEquals("no semantic node with hint/contentDescription \"No such label\"", missing.message)

                assertTrue(ic.beginBatchEdit())
                assertTrue(ic.setComposingText("k", 1))
                // Accessibility ACTION_SET_TEXT lands THROUGH the revisioned
                // contract WHILE the IME batch is open: accepted authority is
                // "900" but this connection's batch guard used to drop it
                // permanently, so the stale buffer overwrote it on the next
                // keystroke.
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("900")))
                assertEquals("900", descriptor(view).text)
                // Mid-batch the editor still shows its own buffered content —
                // the replacement must defer, not clobber.
                assertEquals("A😀kBC", ic.getExtractedText(null, 0)!!.text.toString())
                ic.endBatchEdit()
                // At the boundary the deferred replacement is applied; flush
                // sends nothing (the editor mirrors authority).
                assertEquals("900", ic.getExtractedText(null, 0)!!.text.toString())
                assertEquals("900", descriptor(view).text)
                // Subsequent typing builds on the accepted value.
                assertTrue(ic.commitText("2", 1))
                assertEquals("9002", descriptor(view).text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun newerEqualityAcknowledgementDuringABatchSupersedesOlderDeferredReplacement() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(A11Y_BATCH_BUNDLE.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val ic = connection(view)
                val provider = view.accessibilityNodeProvider!!
                val (nodeId, _) = findNodeByLabel(provider, "Title")
                // Move the cursor to the end (a real, exactly-acknowledged
                // TEXT_EDIT), so a later full replacement EQUAL to the buffer
                // becomes an exact acknowledgement (value() == next) — the
                // path where an older deferred replacement must be retired.
                assertTrue(ic.setSelection(5, 5))
                assertEquals(1, descriptor(view).revision)
                assertTrue(ic.beginBatchEdit())
                // An older external replacement is accepted and DEFERRED...
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("900")))
                assertEquals(2, descriptor(view).revision)
                // ...then a NEWER replacement equals the live buffer: an exact
                // acknowledgement that must RETIRE the deferred "900".
                // Draining the older replacement at the boundary used to roll
                // the editor back over this newer authority, and the next
                // keystroke then overwrote it in the runtime (review fix).
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("A😀BC")))
                assertEquals("A😀BC", descriptor(view).text)
                assertEquals(3, descriptor(view).revision)
                ic.endBatchEdit()
                // The boundary keeps the NEWEST authority: the buffer mirrors
                // it exactly and nothing is dispatched.
                assertEquals("A😀BC", ic.getExtractedText(null, 0)!!.text.toString())
                assertEquals("A😀BC", descriptor(view).text)
                // Subsequent typing builds on the newest authority — pre-fix
                // this committed "9002", silently overwriting "A😀BC".
                assertTrue(ic.commitText("2", 1))
                assertEquals("A😀BC2", descriptor(view).text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    private fun findNodeByLabel(provider: android.view.accessibility.AccessibilityNodeProvider, label: String): Pair<Int, android.view.accessibility.AccessibilityNodeInfo> {
        // A virtual id with no node must advance the search. With `continue`
        // in a hand-rolled while loop it skipped the increment, so a scene
        // without the label looped forever instead of reaching the failure.
        for (id in 1 until 64) {
            val info = provider.createAccessibilityNodeInfo(id) ?: continue
            if (label == info.hintText?.toString() || label == info.contentDescription?.toString()) return id to info
        }
        throw AssertionError("no semantic node with hint/contentDescription \"$label\"")
    }

    private fun setTextArguments(text: String): android.os.Bundle = android.os.Bundle().apply {
        putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }

    private fun nestedDescriptor(view: TenunSurfaceView): TextInputDescriptor =
        view.committedSceneForTest().first!!
            .ops.filterIsInstance<DisplayListScene.Op.ScrollRegionOp>().single()
            .ops.filterIsInstance<DisplayListScene.Op.TextInputOp>().single().input

    companion object {
        private val LEGACY_BUNDLE = """
            (function () {
              var value = '';
              function commit() {
                tenun_commit(JSON.stringify({root:{children:[{type:'input',field:'title',value:value}]}}));
              }
              globalThis.__tenun_dispatch_action = function (action, payloadJson) {
                if (action === 'TEST_VALUE') return value;
                if (action !== 'SET_FIELD') throw new Error('unknown action');
                value = JSON.parse(payloadJson).value;
                commit();
                return '{}';
              };
              commit();
            })();
        """.trimIndent()

        private val NESTED_BUNDLE = """
            (function () {
              var input = {op:'text-input', id:'title', x:10, y:20, w:280, h:64,
                text:'A', selection:{base:1,extent:1}, composing:null,
                focused:true, sessionId:1, revision:0, keyboardType:'text',
                returnAction:'done', readOnly:false, label:'Title'};
              function commit() {
                tenun_commit(JSON.stringify({tenun:'display-list', version:1,
                  designWidth:320, contentHeight:480, background:'#101014',
                  ops:[{op:'scroll-region', id:'editor-list', x:0, y:96, w:320, h:384,
                        contentHeight:800, ops:[input]}],
                  taps:[]}));
              }
              globalThis.__tenun_dispatch_action = function (action, payloadJson) {
                var p=JSON.parse(payloadJson || '{}');
                if (action === 'TEXT_EDIT' || action === 'TEXT_SUBMIT') {
                  if (!input.focused || p.id !== input.id || p.sessionId !== input.sessionId || p.baseRevision !== input.revision)
                    throw new Error('stale text session/revision');
                  input.text=p.text; input.selection=p.selection; input.composing=p.composing; input.revision++;
                } else if (action === 'TEXT_BLUR') {
                  input.focused=false; input.sessionId=0; input.revision=0; input.composing=null;
                } else if (action !== 'VIEWPORT') throw new Error('unknown action');
                commit(); return JSON.stringify({route:'nested-test'});
              };
              commit();
            })();
        """.trimIndent()

        private val BUNDLE = """
            (function () {
              var nextSession = 1, present = true, transformNextEdit = false, flipNextEdit = false;
              var input = {op:'text-input', id:'title', x:10, y:20, w:280, h:64,
                text:'A😀BC', selection:{base:3,extent:3}, composing:null,
                focused:true, sessionId:1, revision:0, keyboardType:'text',
                returnAction:'done', readOnly:false, label:'Title'};
              function commit() {
                tenun_commit(JSON.stringify({tenun:'display-list', version:1,
                  designWidth:320, contentHeight:480, background:'#101014',
                  ops:present ? [input] : [], taps:[]}));
              }
              function blur() { input.focused=false; input.sessionId=0; input.revision=0; input.composing=null; }
              globalThis.__tenun_dispatch_action = function (action, payloadJson) {
                var p=JSON.parse(payloadJson || '{}');
                if (action === 'TEXT_EDIT' || action === 'TEXT_BLUR' || action === 'TEXT_SUBMIT') {
                  if (!present || !input.focused || p.id !== input.id || p.sessionId !== input.sessionId || p.baseRevision !== input.revision)
                    throw new Error('stale text session/revision');
                  if (action === 'TEXT_EDIT') {
                    if (/[\r\n]/.test(p.text)) throw new Error('single-line input');
                    input.text=p.text; input.selection=p.selection; input.composing=p.composing; input.revision++;
                    if (transformNextEdit) {
                      input.text=input.text.toUpperCase(); input.composing=null; transformNextEdit=false;
                    }
                    if (flipNextEdit) {
                      input.keyboardType='number'; flipNextEdit=false;
                    }
                  } else blur();
                } else if (action === 'TEST_VALUE') {
                  input.text=p.text; input.selection=p.selection; input.composing=null; input.revision++;
                } else if (action === 'TEST_TRANSFORM') { transformNextEdit=true;
                } else if (action === 'TEST_FLIP_INTENT') { flipNextEdit=true;
                } else if (action === 'TEST_FOCUS') {
                  present=true; input.id=p.id; input.focused=true; input.readOnly=false;
                  input.sessionId=++nextSession; input.revision=0; input.composing=null;
                } else if (action === 'TEST_READONLY') { blur(); input.readOnly=true;
                } else if (action === 'TEST_RESTORE') { blur();
                } else if (action === 'TEST_REMOVE') { blur(); present=false;
                } else if (action !== 'VIEWPORT') throw new Error('unknown action');
                commit(); return JSON.stringify({route:'adapter-test'});
              };
              commit();
            })();
        """.trimIndent()

        /**
         * A textfield WITH a semantics projection, mirroring what a real
         * controller commits for an accessibility ACTION_SET_TEXT: the
         * replacement adopts with selection collapsed to the end and no
         * composition. Used to drive the real setSemanticText path against
         * a live, batched IME connection.
         */
        private val A11Y_BATCH_BUNDLE = """
            (function () {
              var input = {op:'text-input', id:'title', x:10, y:20, w:280, h:64,
                text:'A😀BC', selection:{base:3,extent:3}, composing:null,
                focused:true, sessionId:1, revision:0, keyboardType:'text',
                returnAction:'done', readOnly:false, label:'Title'};
              function commit() {
                tenun_commit(JSON.stringify({tenun:'display-list', version:1,
                  designWidth:320, contentHeight:480, background:'#101014',
                  ops:[input],
                  taps:[{x:10,y:20,w:280,h:64,action:'tap',payload:{id:0}}],
                  semantics:{semanticsVersion:1,ownerId:'editor#1',nodes:[
                    {id:'title', role:'textfield', label:'Title', value:input.text,
                     state:{focused:input.focused, readOnly:input.readOnly},
                     bounds:{x:10,y:20,w:280,h:64},
                     actions:[{name:'press', tapId:0}]}
                  ]}}));
              }
              globalThis.__tenun_dispatch_action = function (action, payloadJson) {
                var p=JSON.parse(payloadJson || '{}');
                if (action === 'TEXT_EDIT') {
                  if (!input.focused || p.id !== input.id || p.sessionId !== input.sessionId || p.baseRevision !== input.revision)
                    throw new Error('stale text session/revision');
                  input.text=p.text; input.composing=null; input.revision++;
                  input.selection={base:input.text.length, extent:input.text.length};
                } else throw new Error('unknown action ' + action);
                commit(); return JSON.stringify({route:'a11y-batch'});
              };
              commit();
            })();
        """.trimIndent()
    }
}
