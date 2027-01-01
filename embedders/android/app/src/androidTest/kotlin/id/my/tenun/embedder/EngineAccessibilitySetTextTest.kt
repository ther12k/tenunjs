package id.my.tenun.embedder

import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TN-186 (TN-091 remainder): accessibility text entry. ACTION_SET_TEXT on
 * an editable textfield node must reach the revisioned TEXT_EDIT contract
 * — focusing the field through its ORDINARY tap when no session is live
 * (accessibility activation ≡ touch), committing full replacements, and
 * refusing read-only fields and contract violations fail-visibly.
 *
 * The controlled bundle speaks the frozen descriptor/event contract: the
 * focus tap bumps sessionId and resets revision exactly like the
 * ApplicationRuntime focus path, and TEXT_EDIT validates
 * id/sessionId/baseRevision like the production runtime.
 */
@RunWith(AndroidJUnit4::class)
class EngineAccessibilitySetTextTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private enum class ValuePaint {
        NORMAL, SUBSTITUTED, OMITTED, EMPTY, CLIPPED_PLACEHOLDER, BLANK_VALUE, BLANK_PLACEHOLDER, VISIBLE_PLACEHOLDER
    }

    private fun bundle(
        hasOwner: Boolean = true,
        replaceOnTap: Boolean = false,
        declaresFocus: Boolean = true,
        moveViewportOnFocus: Boolean = false,
        changeRecordOutlineOnFocus: Boolean = false,
        replaceLabelCueOnFocus: Boolean = false,
        valuePaint: ValuePaint = ValuePaint.NORMAL,
        replaceOutlineCueOnFocus: Boolean = false
    ): ByteArray = """
        (function () {
          var nextSession = 1, routeEpoch = 1, generation = 0, accepted = 0, editCount = 0;
          var input = {op:'text-input', id:'title', x:10, y:20, w:280, h:64,
            text:'', selection:{base:0,extent:0}, composing:null,
            focused:false, sessionId:0, revision:0, keyboardType:'text',
            returnAction:'done', readOnly:false, label:'Title'};
          var valuePaint = '${valuePaint.name}';
          if (valuePaint === 'CLIPPED_PLACEHOLDER') {
            input.w = 40;
            input.placeholder = '😀'; // 19.04 units, with only 16 available.
          } else if (valuePaint === 'BLANK_VALUE') {
            input.text = ' ';
            input.selection = {base:1, extent:1};
          } else if (valuePaint === 'BLANK_PLACEHOLDER') {
            input.placeholder = ' ';
          } else if (valuePaint === 'VISIBLE_PLACEHOLDER') {
            input.placeholder = 'Plan';
          } else if (($replaceLabelCueOnFocus || $replaceOutlineCueOnFocus) && valuePaint !== 'EMPTY') {
            input.text = 'Same';
            input.selection = {base:4, extent:4};
          }
          var notes = {op:'text-input', id:'notes', x:10, y:100, w:280, h:64,
            text:'keep', selection:{base:4,extent:4}, composing:null,
            focused:false, sessionId:0, revision:0, keyboardType:'text',
            returnAction:'done', readOnly:true, label:'Notes'};
          function commit(durationMs) {
            var scene={tenun:'display-list', version:1,
              designWidth:320, contentHeight:480, background:'#101014',
              ops:[input, notes],
              taps:[{x:10,y:20,w:input.w,h:64,action:'tap',payload:{id:0}}],
              semantics:{semanticsVersion:1, nodes:[
                {id:'title', role:'textfield', label:'Title', value:input.text,
                 state:{focused:input.focused, readOnly:input.readOnly},
                 bounds:{x:10,y:20,w:input.w,h:64},
                 actions:[{name:$declaresFocus ? 'focus' : 'press', tapId:0}]},
                {id:'notes', role:'textfield', label:'Notes', value:notes.text,
                 state:{focused:false, readOnly:true},
                 bounds:{x:10,y:100,w:280,h:64}}
              ]}};
            if ($moveViewportOnFocus) {
              scene.ops = [{op:'scroll-region', id:'record', x:20, y:input.focused ? 180 : 60,
                w:300, h:150, contentHeight:220, ops:[
                  {op:'text', x:10, y:16, text:input.focused ? 'Record B' : 'Record A'}, input]}, notes];
              scene.taps[0].scroll = scene.semantics.nodes[0].scroll = 'record';
            }
            if ($changeRecordOutlineOnFocus || $replaceLabelCueOnFocus || $replaceOutlineCueOnFocus || valuePaint === 'VISIBLE_PLACEHOLDER') {
              var focusColor = '#4455cc', foreground = '#222222';
              // The blank op agrees with the old label's red cue, but draws no ink.
              if (valuePaint === 'BLANK_VALUE' || valuePaint === 'BLANK_PLACEHOLDER') foreground = '#ff0000';
              var clip = {x:22,y:22,w:input.w-24,h:60};
              input.outlineColors = {resting:'#80859a', focused:focusColor};
              scene.ops = [
                {op:'rect', x:10, y:20, w:input.w, h:64, r:8, color:'#ffffff'},
                {op:'outline', x:10, y:20, w:input.w, h:64, r:8, width:input.focused ? 2 : 1,
                  color:input.focused ? focusColor : ($replaceOutlineCueOnFocus ? '#ff0000' : input.outlineColors.resting)},
                {op:'text', x:22, y:37, size:12, text:input.w === 40 ? 'Ti' : 'Title', weight:500,
                  color:input.focused ? focusColor : ($replaceLabelCueOnFocus ? '#ff0000' : foreground), clip:clip}
              ];
              if ($changeRecordOutlineOnFocus) scene.ops.unshift(
                {op:'outline', x:10, y:20, w:input.w, h:64, r:0, width:1, color:input.focused ? '#00ff00' : '#ff0000'});
              var shown = input.text || (valuePaint === 'CLIPPED_PLACEHOLDER' ? '' : input.placeholder);
              if (shown && valuePaint !== 'OMITTED') scene.ops.push(
                {op:'text', x:22, y:66.08, size:17, weight:400, clip:clip,
                  text:valuePaint === 'SUBSTITUTED' ? 'Caption' : shown,
                  color:valuePaint === 'SUBSTITUTED' ? '#ff0000' : foreground});
              var caretX = 22 + Math.min(clip.w, input.selection.extent * 17 * 0.56);
              if (input.focused) scene.ops.push(
                {op:'line', x1:caretX, x2:caretX, y1:49.08, y2:68.08, width:1, color:focusColor});
              scene.ops.push(input, notes);
            }
            if ($hasOwner) {
              scene.semantics.ownerId='editor#'+routeEpoch;
              scene.sceneGen=++generation;
            }
            if (durationMs) scene.transition={kind:'slide',direction:'forward',durationMs:durationMs};
            tenun_commit(JSON.stringify(scene));
          }
          globalThis.__tenun_dispatch_action = function (action, payloadJson) {
            var p = JSON.parse(payloadJson || '{}');
            if (action === '__TENUN_SCENE_RESULT') {
              var applied = $hasOwner && p.sceneGen===generation && p.status==='accepted';
              if (applied) accepted=p.sceneGen;
              return JSON.stringify({applied:applied});
            }
            if (action === 'TEST_EDIT_COUNT') return String(editCount);
            var a = action.toLowerCase();
            if ($hasOwner && action!=='TEST_NEXT_ROUTE' && p.sceneGen!==accepted) throw new Error('stale scene');
            if (action === 'TEST_NEXT_ROUTE') {
              routeEpoch++;
              input.focused=false; input.sessionId=0; input.revision=0; input.composing=null;
            } else if (a === 'tap' && p.id === 0) {
              if (input.readOnly) throw new Error('read-only field');
              if (!input.focused) { input.focused=true; input.sessionId=++nextSession; input.revision=0; }
              if ($replaceOnTap) input.text='replacement';
            } else if (action === 'TEXT_EDIT') {
              editCount++;
              if (!input.focused || p.id !== input.id || p.sessionId !== input.sessionId || p.baseRevision !== input.revision)
                throw new Error('stale text session/revision');
              if (/[\r\n]/.test(p.text)) throw new Error('single-line input');
              input.text=p.text; input.selection=p.selection; input.composing=p.composing; input.revision++;
            } else if (action === 'TEXT_BLUR' || action === 'TEXT_SUBMIT') {
              if (input.focused) { input.focused=false; input.sessionId=0; input.revision=0; input.composing=null; }
            } else throw new Error('unknown action ' + action);
            commit(action === 'TEST_NEXT_ROUTE' ? p.durationMs : null);
            return JSON.stringify({route:'a11y-set-text'});
          };
          commit();
        })();
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private fun descriptorOf(view: TenunSurfaceView, id: String): TextInputDescriptor =
        view.committedSceneForTest().first!!
            .ops.filterIsInstance<DisplayListScene.Op.TextInputOp>()
            .single { it.input.id == id }.input

    private fun findNodeByLabel(provider: android.view.accessibility.AccessibilityNodeProvider, label: String): Pair<Int, AccessibilityNodeInfo> {
        // A virtual id with no node must advance the search. With `continue`
        // in a hand-rolled while loop it skipped the increment, so a scene
        // without the label looped forever instead of reaching the failure.
        for (id in 1 until 64) {
            val info = provider.createAccessibilityNodeInfo(id) ?: continue
            if (label == info.hintText?.toString() || label == info.contentDescription?.toString()) return id to info
        }
        throw AssertionError("no semantic node with hint/contentDescription \"$label\"")
    }

    private fun setTextArguments(text: String): Bundle = Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }

    @Test
    fun setTextFocusesThenReplacesThroughTheRevisionedContract() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle())
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (nodeId, info) = findNodeByLabel(provider, "Title")
                assertNotNull(view.committedSceneForTest().first!!.sceneGen)

                // A label no node carries must fail the test, not hang it.
                val missing = assertThrows(AssertionError::class.java) { findNodeByLabel(provider, "No such label") }
                assertEquals("no semantic node with hint/contentDescription \"No such label\"", missing.message)

                assertTrue("editable node exposes ACTION_SET_TEXT",
                    info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertTrue(info.isEditable)

                // Field starts UNFOCUSED: the set must first run the focus
                // tap (the same activation TalkBack's double-tap runs),
                // then commit through the freshly adopted session.
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("hello a11y")))
                var descriptor = descriptorOf(view, "title")
                assertTrue("focus tap adopted the session", descriptor.focused)
                assertEquals("hello a11y", descriptor.text)
                assertEquals(TextInputSelection("hello a11y".length, "hello a11y".length), descriptor.selection)

                // The semantic node's announced value follows the commit.
                assertEquals("hello a11y", provider.createAccessibilityNodeInfo(nodeId)!!.text.toString())

                // A second write rides the LIVE session without re-focusing.
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("second write")))
                descriptor = descriptorOf(view, "title")
                assertEquals("second write", descriptor.text)

                // Empty string is a legitimate full replacement (clear).
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("")))
                assertEquals("", descriptorOf(view, "title").text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextFinishesItsOwnFocusTapButCannotReuseItsRetiredHandle() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                assertNull(view.committedSceneForTest().first!!.semantics!!.ownerId)
                assertNull(view.committedSceneForTest().first!!.sceneGen)
                val (stale, info) = findNodeByLabel(provider, "Title")
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertFalse(descriptorOf(view, "title").focused)
                assertTrue(provider.performAction(stale, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("first write")))
                val focused = descriptorOf(view, "title")
                assertTrue(focused.focused)
                assertEquals("first write", focused.text)
                assertNull(provider.createAccessibilityNodeInfo(stale))
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("stale write")))
                assertEquals(focused, descriptorOf(view, "title"))
                val (fresh, _) = findNodeByLabel(provider, "Title")
                assertTrue(provider.performAction(fresh, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("second write")))
                assertEquals("second write", descriptorOf(view, "title").text)
                assertEquals(focused.sessionId, descriptorOf(view, "title").sessionId)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessFocusTapCannotContinueIntoAReplacementThatReusesTheFieldId() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, replaceOnTap = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (old, _) = findNodeByLabel(provider, "Title")
                assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong field")))
                assertTrue(descriptorOf(view, "title").focused)
                assertEquals("replacement", descriptorOf(view, "title").text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun realDayPlanAllowsOneShotSetTextAcrossFocusPaint() {
        val dayPlan = instrumentation.context.assets.open("framework_feel_app.js").use { it.readBytes() }
        instrumentation.runOnMainSync {
            val engine = TenunEngine(dayPlan)
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 720, 1000)
                view.engine = engine
                assertNull(view.committedSceneForTest().first!!.semantics!!.ownerId)
                val provider = view.accessibilityNodeProvider!!
                val (title, info) = findNodeByLabel(provider, "Plan title")
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertTrue(provider.performAction(title, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("Weekend plan")))
                assertEquals("Weekend plan", descriptorOf(view, "plan-title").text)
                assertNull(provider.createAccessibilityNodeInfo(title))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextDoesNotEditTheReplacementInAMovedViewport() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, moveViewportOnFocus = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (old, info) = findNodeByLabel(provider, "Title")
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                val scene = view.committedSceneForTest().first!!
                val region = scene.ops.filterIsInstance<DisplayListScene.Op.ScrollRegionOp>().single()
                assertEquals(180f, region.y, 0f)
                assertEquals("Record B", region.ops.filterIsInstance<DisplayListScene.Op.TextOp>().single().text.text)
                assertEquals("", scene.focusedEditableInput()!!.input.text)
                assertEquals("0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                assertNull(provider.createAccessibilityNodeInfo(old))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextDoesNotEditAfterASeparateRecordOutlineChanges() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, changeRecordOutlineOnFocus = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (old, info) = findNodeByLabel(provider, "Title")
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                val scene = view.committedSceneForTest().first!!
                val changed = (scene.ops.first() as DisplayListScene.Op.RectOp).rect
                assertEquals(0f, changed.radius, 0f)
                assertEquals("#00ff00", changed.color)
                assertTrue("the focus tap committed", descriptorOf(view, "title").focused)
                assertEquals("", descriptorOf(view, "title").text)
                assertEquals("0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                assertNull(provider.createAccessibilityNodeInfo(old))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextDoesNotEditAfterFocusReplacesAnInRunLabelCue() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, replaceLabelCueOnFocus = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                fun textPaint() = view.committedSceneForTest().first!!.ops
                    .filterIsInstance<DisplayListScene.Op.TextOp>().map { it.text }
                val provider = view.accessibilityNodeProvider!!
                val (old, info) = findNodeByLabel(provider, "Title")
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                val (label, value) = textPaint()
                assertEquals("#ff0000", label.color)
                assertEquals("#222222", value.color)
                assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                assertTrue("the focus tap committed", descriptorOf(view, "title").focused)
                assertEquals(listOf(label.copy(color = "#4455cc"), value), textPaint())
                assertEquals("Same", descriptorOf(view, "title").text)
                assertEquals("0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                assertNull(provider.createAccessibilityNodeInfo(old))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextDoesNotEditWhenTheValuePaintIsSubstitutedOrMissing() {
        instrumentation.runOnMainSync {
            for (paint in listOf(ValuePaint.SUBSTITUTED, ValuePaint.OMITTED)) {
                val engine = TenunEngine(bundle(hasOwner = false, replaceLabelCueOnFocus = true, valuePaint = paint))
                val view = TenunSurfaceView(instrumentation.targetContext)
                try {
                    view.layout(0, 0, 320, 480)
                    view.engine = engine
                    val provider = view.accessibilityNodeProvider!!
                    val (old, info) = findNodeByLabel(provider, "Title")
                    assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                    assertFalse("$paint must block continuation",
                        provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                    assertTrue("the focus tap committed", descriptorOf(view, "title").focused)
                    assertEquals("Same", descriptorOf(view, "title").text)
                    assertEquals("$paint must not dispatch TEXT_EDIT", "0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                    assertNull(provider.createAccessibilityNodeInfo(old))
                } finally {
                    view.engine = null
                    engine.destroy()
                }
            }
        }
    }

    @Test
    fun ownerlessSetTextRequiresReacquisitionWhenLabelHasNoForegroundWitness() {
        instrumentation.runOnMainSync {
            for (paint in listOf(ValuePaint.EMPTY, ValuePaint.CLIPPED_PLACEHOLDER, ValuePaint.BLANK_VALUE, ValuePaint.BLANK_PLACEHOLDER)) {
                val engine = TenunEngine(bundle(hasOwner = false, replaceLabelCueOnFocus = true, valuePaint = paint))
                val view = TenunSurfaceView(instrumentation.targetContext)
                try {
                    view.layout(0, 0, 320, 480)
                    view.engine = engine
                    val provider = view.accessibilityNodeProvider!!
                    fun textPaint() = view.committedSceneForTest().first!!.ops
                        .filterIsInstance<DisplayListScene.Op.TextOp>().map { it.text }
                    val (old, info) = findNodeByLabel(provider, "Title")
                    assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                    val restingPaint = textPaint()
                    val label = restingPaint.first()
                    val blank = paint == ValuePaint.BLANK_VALUE || paint == ValuePaint.BLANK_PLACEHOLDER
                    assertEquals("#ff0000", label.color)
                    assertEquals(if (blank) listOf(" " to label.color) else emptyList(),
                        restingPaint.drop(1).map { it.text to it.color })
                    val originalText = if (paint == ValuePaint.BLANK_VALUE) " " else ""
                    val originalPlaceholder = when (paint) {
                        ValuePaint.CLIPPED_PLACEHOLDER -> "😀"
                        ValuePaint.BLANK_PLACEHOLDER -> " "
                        else -> null
                    }
                    assertEquals(originalText, descriptorOf(view, "title").text)
                    assertEquals(originalPlaceholder, descriptorOf(view, "title").placeholder)
                    assertFalse("$paint has no foreground witness",
                        provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                    assertTrue("the focus tap committed", descriptorOf(view, "title").focused)
                    assertEquals(listOf(label.copy(color = "#4455cc")) + restingPaint.drop(1), textPaint())
                    assertEquals(originalText, descriptorOf(view, "title").text)
                    assertNull(provider.createAccessibilityNodeInfo(old))
                    assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("stale")))
                    assertEquals("$paint must not dispatch TEXT_EDIT", "0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                    val (fresh, focusedInfo) = findNodeByLabel(provider, "Title")
                    assertTrue(focusedInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                    assertTrue(provider.performAction(fresh, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("safe edit")))
                    assertEquals("safe edit", descriptorOf(view, "title").text)
                    assertEquals("1", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                } finally {
                    view.engine = null
                    engine.destroy()
                }
            }
        }
    }

    @Test
    fun ownerlessSetTextAcceptsVerifiedVisiblePlaceholder() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, valuePaint = ValuePaint.VISIBLE_PLACEHOLDER))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (old, _) = findNodeByLabel(provider, "Title")
                assertTrue(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("First plan")))
                assertEquals("First plan", descriptorOf(view, "title").text)
                assertEquals("1", engine.dispatchActionResult("TEST_EDIT_COUNT"))
                assertNull(provider.createAccessibilityNodeInfo(old))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessSetTextDoesNotEditAfterFocusReplacesAnInRunOutlineCue() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, replaceOutlineCueOnFocus = true))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (old, _) = findNodeByLabel(provider, "Title")
                assertFalse(provider.performAction(old, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong record")))
                assertTrue(descriptorOf(view, "title").focused)
                assertEquals("Same", descriptorOf(view, "title").text)
                assertEquals("0", engine.dispatchActionResult("TEST_EDIT_COUNT"))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun setTextCannotFocusAnIdenticalFieldOnAnotherRoute() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle())
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                val (stale, _) = findNodeByLabel(provider, "Title")
                val before = view.committedSceneForTest().first!!.semantics!!.nodes
                assertNotNull(engine.dispatchActionResult("TEST_NEXT_ROUTE"))
                view.syncFromEngine(engine)
                assertEquals(before, view.committedSceneForTest().first!!.semantics!!.nodes)
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_FOCUS, null))
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("wrong route")))
                assertFalse(descriptorOf(view, "title").focused)
                assertEquals("", descriptorOf(view, "title").text)
                val (current, _) = findNodeByLabel(provider, "Title")
                assertTrue(provider.performAction(current, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("right route")))
                assertEquals("right route", descriptorOf(view, "title").text)
                assertTrue(provider.performAction(current, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("same field")))
                assertEquals("same field", descriptorOf(view, "title").text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun setTextCannotFocusAnIncomingFieldUntilItsTransitionSettles() {
        lateinit var engine: TenunEngine
        lateinit var view: TenunSurfaceView
        var incomingId = 0
        instrumentation.runOnMainSync {
            engine = TenunEngine(bundle())
            view = TenunSurfaceView(instrumentation.targetContext)
            view.engine = engine
        }
        try {
            instrumentation.runOnMainSync {
                assertNotNull(engine.dispatchActionResult("TEST_NEXT_ROUTE", """{"durationMs":1000}"""))
                view.syncFromEngine(engine)
                assertTrue(view.isTransitionActiveForTest)
                val provider = view.accessibilityNodeProvider!!
                incomingId = findNodeByLabel(provider, "Title").first
                assertFalse(provider.performAction(incomingId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("too soon")))
                assertFalse(descriptorOf(view, "title").focused)
                assertEquals("", descriptorOf(view, "title").text)
            }
            val deadline = SystemClock.uptimeMillis() + 4_000L
            while (view.isTransitionActiveForTest && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            instrumentation.runOnMainSync {
                assertFalse(view.isTransitionActiveForTest)
                assertTrue(view.accessibilityNodeProvider!!.performAction(
                    incomingId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("settled")))
                assertEquals("settled", descriptorOf(view, "title").text)
            }
        } finally {
            instrumentation.runOnMainSync {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun ownerlessFieldWithGenericPressRequiresReacquire() {
        // A generic press can navigate or retarget; it is not a focus
        // declaration. The live editor is usable only after reacquiring it.
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle(hasOwner = false, declaresFocus = false))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                assertTrue(view.committedSceneForTest().first!!.semantics!!.ownerId == null)
                val provider = view.accessibilityNodeProvider!!
                val (stale, info) = findNodeByLabel(provider, "Title")
                assertTrue(info.isEditable)
                assertFalse(
                    "a generic press must not advertise one-shot set-text without an owner",
                    info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
                )
                assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS })

                // Direct attempt (a service that ignores the action list):
                // focuses via the ordinary tap, applies nothing, false.
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("legacy")))
                assertTrue("focus tap adopted the session", descriptorOf(view, "title").focused)
                assertEquals("text must not cross the focus commit", "", descriptorOf(view, "title").text)

                // The original handle stays retired; it cannot complete
                // the write late against whatever now holds the session.
                assertTrue(provider.createAccessibilityNodeInfo(stale) == null)
                assertFalse(provider.performAction(stale, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("stale")))

                // Reacquire: the fresh focused node advertises set-text
                // and the write rides the live session.
                val (current, currentInfo) = findNodeByLabel(provider, "Title")
                assertTrue(current != stale)
                assertTrue(currentInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertTrue(provider.performAction(current, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("legacy")))
                assertEquals("legacy", descriptorOf(view, "title").text)

                // Each ownerless commit retires the handle again; a second
                // write reacquires the same way instead of reusing it.
                assertFalse(provider.performAction(current, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("reuse")))
                val (again, _) = findNodeByLabel(provider, "Title")
                assertTrue(provider.performAction(again, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("second")))
                assertEquals("second", descriptorOf(view, "title").text)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun readOnlyFieldsAndContractViolationsRefuseFailVisibly() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle())
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!

                // Read-only field: no ACTION_SET_TEXT offered, refusal on attempt.
                val (roId, roInfo) = findNodeByLabel(provider, "Notes")
                assertFalse(roInfo.isEditable)
                assertFalse("read-only node offers no set-text action",
                    roInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                assertFalse("read-only set refused", provider.performAction(roId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("nope")))
                assertEquals("keep", descriptorOf(view, "notes").text)

                // Single-line contract: the runtime rejects the multiline
                // replacement; the previous text survives unchanged.
                val (nodeId, _) = findNodeByLabel(provider, "Title")
                assertTrue(provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("first")))
                assertFalse("multiline text rejected by the runtime contract",
                    provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArguments("bad\ntext")))
                assertEquals("first", descriptorOf(view, "title").text)
                assertNotNull(view.committedSceneForTest().first)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }
}
