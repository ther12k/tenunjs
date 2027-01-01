package id.my.tenun.embedder

import android.os.SystemClock
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F-LEGACY-SCENE-ATOMICITY: switching from an accepted display-list scene
 * to a legacy root-tree scene is prepare-then-commit. A malformed legacy
 * candidate (valid children first, then a non-object child — the shape
 * that used to throw AFTER the incumbent was cleared) must leave the
 * accepted scene, the in-flight gesture, the editor session, semantics,
 * entries, and button label intact. A valid legacy candidate still
 * commits and retires the display-list mode whole.
 */
@RunWith(AndroidJUnit4::class)
class LegacySceneAtomicityTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private val bundle = """
        (function () {
          var generation = 1, hits = [];
          function commit() {
            tenun_commit(JSON.stringify({tenun:'display-list', version:1,
              sceneGen:generation, designWidth:320, contentHeight:480,
              background:'#101014',
              ops:[{op:'text-input', id:'title', x:10, y:20, w:280, h:64,
                text:'A', selection:{base:1,extent:1}, composing:null,
                focused:true, sessionId:1, revision:0, keyboardType:'text',
                returnAction:'done', readOnly:false, label:'Title'}],
              taps:[{x:10,y:20,w:280,h:64,action:'tap',payload:{id:0}}],
              semantics:{semanticsVersion:1, ownerId:'editor#1', nodes:[
                {id:'title', role:'textfield', label:'Title', value:'A',
                 state:{focused:true, readOnly:false},
                 bounds:{x:10,y:20,w:280,h:64},
                 actions:[{name:'press', tapId:0}]}
              ]}}));
          }
          globalThis.__tenun_dispatch_action = function (action, payloadJson) {
            if (action === '__TENUN_SCENE_RESULT') return JSON.stringify({applied:true});
            if (action === 'TEST_HITS') return hits.join(',');
            if (action !== 'tap') throw new Error('unknown action ' + action);
            hits.push(JSON.parse(payloadJson || '{}').id);
            generation++;
            commit();
            return '{}';
          };
          commit();
        })();
    """.trimIndent()

    private fun touch(view: TenunSurfaceView, action: Int, x: Float = 20f, y: Float = 30f) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun titleNodeId(view: TenunSurfaceView): Int? {
        val provider = view.accessibilityNodeProvider!!
        for (id in 1 until 64) {
            val info = provider.createAccessibilityNodeInfo(id) ?: continue
            if ("Title" == info.hintText?.toString() ||
                "Title" == info.contentDescription?.toString()
            ) return id
        }
        return null
    }

    @Test
    fun malformedLegacyValuePreservesDraftUntilRealAddEntry() {
        val context = instrumentation.targetContext
        val notes = context.assets.open("tenun_app.js").use { it.readBytes() }
        instrumentation.runOnMainSync {
            val engine = TenunEngine(notes)
            val view = TenunSurfaceView(context)
            try {
                view.engine = engine
                val editor = view.onCreateInputConnection(EditorInfo()) ?: error("no legacy editor")
                assertTrue(editor.commitText("Local title", 1))
                assertFalse(view.syncFromScene(
                    """{"root":{"children":[{"type":"listItem","title":"Partial"},
                        {"type":"input","field":"title"}]}}"""
                ))
                assertEquals("Local title", view.titleField.displayText)
                assertTrue(view.entries.isEmpty())

                val button = view.buttonRect
                touch(view, MotionEvent.ACTION_DOWN, button.centerX(), button.centerY())
                touch(view, MotionEvent.ACTION_UP, button.centerX(), button.centerY())
                assertEquals(listOf("Local title"), view.entries)
                assertEquals("", view.titleField.displayText)
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }

    @Test
    fun malformedLegacyCandidateLeavesIncumbentWholeAndValidLegacyCommits() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 320, 480)
                view.engine = engine
                val incumbent = view.committedSceneForTest().first!!
                assertTrue("focused descriptor adopted an editor session", view.hasActiveTextInputSession())
                val editor = view.onCreateInputConnection(EditorInfo()) ?: error("no editor for incumbent field")
                val titleId = titleNodeId(view)
                assertTrue("incumbent semantics expose the field", titleId != null)
                // Retained legacy state from before the mode switch: a
                // failed candidate must not empty or relabel it.
                view.entries.add("incumbent entry")
                view.titleField.commit("local title")

                // Arm a gesture against the incumbent scene, then feed
                // malformed legacy candidates mid-press.
                touch(view, MotionEvent.ACTION_DOWN)
                val malformed = listOf(
                    "not json",
                    """{"root":{"children":[
                      {"type":"input","field":"title","value":""},
                      {"type":"listItem","title":"Partial","details":""},
                      {"type":"button","text":"Partial"},
                      "malformed child"
                    ]}}""",
                    """{"root":{"children":[
                      {"type":"listItem","title":"Partial"},
                      {"type":"input","field":"title"}
                    ]}}"""
                )
                for (candidate in malformed) {
                    assertFalse(view.syncFromScene(candidate))
                    assertSame("accepted scene survives a malformed legacy candidate",
                        incumbent, view.committedSceneForTest().first)
                    assertTrue("editor session survives", view.hasActiveTextInputSession())
                    assertEquals("A", editor.getTextBeforeCursor(20, 0).toString())
                    assertEquals("semantics survive", titleId, titleNodeId(view))
                    assertEquals(listOf("incumbent entry"), view.entries)
                    assertEquals("Add Entry", view.buttonLabel)
                    assertEquals("local title", view.titleField.displayText)
                }

                // Gesture ownership survived too: the release still
                // dispatches against the incumbent scene.
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("0", engine.dispatchActionResult("TEST_HITS"))

                // A valid legacy replacement commits whole: display-list
                // mode, editor, and semantics retire; entries, label, and
                // the ADD_ENTRY field reset apply together.
                touch(view, MotionEvent.ACTION_DOWN)
                assertTrue(view.syncFromScene(
                    """{"root":{"children":[
                      {"type":"input","field":"title","value":""},
                      {"type":"listItem","title":"Buy Milk","details":"2 Gallons"},
                      {"type":"button","text":"Add"}
                    ]}}"""
                ))
                assertNull(view.committedSceneForTest().first)
                assertFalse(view.hasActiveTextInputSession())
                assertNull(editor.getTextBeforeCursor(20, 0))
                assertNull("semantics retire with the display-list scene", titleNodeId(view))
                assertEquals(listOf("Buy Milk - 2 Gallons"), view.entries)
                assertEquals("Add", view.buttonLabel)
                assertEquals("", view.titleField.displayText)

                // The press armed against the retired scene cannot
                // dispatch after the mode switch.
                touch(view, MotionEvent.ACTION_UP)
                assertEquals("0", engine.dispatchActionResult("TEST_HITS"))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }
}
