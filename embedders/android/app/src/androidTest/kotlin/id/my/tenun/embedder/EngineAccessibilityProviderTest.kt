package id.my.tenun.embedder

import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TN-180 (TN-091 slice 1): the accessibility node provider over the
 * production engine + view. Covers window-level discovery of scene
 * semantics, ACTION_CLICK dispatching the same tap a finger does, and
 * focus queries on the provider.
 */
@RunWith(AndroidJUnit4::class)
class EngineAccessibilityProviderTest : DeviceAcceptanceBase() {

    private val bundle = """
        (function () {
          var count = 0;
          var failedTaps = 0;
          function commit() {
            tenun_commit(JSON.stringify({tenun:'display-list', version:1,
              designWidth:320, contentHeight:200, background:'#101014',
              ops:[
                {op:'text', x:16, y:40, text:'count '+count, size:22, weight:600, color:'#F2F2F7'},
                {op:'rect', x:16, y:64, w:96, h:64, r:32, color:'#4C8DFF'},
                {op:'text', x:28, y:104, text:'Plus', size:17, weight:600, color:'#FFFFFF'},
                {op:'text', x:156, y:104, text:'Reject', size:17, weight:600, color:'#FFFFFF'}
              ],
              taps:[{x:16, y:64, w:96, h:64, action:'tap', payload:{id:0}},
                    {x:144, y:64, w:96, h:64, action:'tap', payload:{id:1}}],
              semantics:{semanticsVersion:1,ownerId:'counter#1',nodes:[
                {id:'counter', role:'text', label:'count '+count,
                 bounds:{x:16, y:16, w:200, h:36}},
                {id:'plus', role:'button', label:'Plus',
                 bounds:{x:16, y:64, w:96, h:64},
                 actions:[{name:'press', tapId:0}]}
              ]}}));
          }
          globalThis.__tenun_dispatch_action = function (action, payloadJson) {
            if (action === 'FAILED_TAPS') return String(failedTaps);
            var p = JSON.parse(payloadJson || '{}');
            if (action.toLowerCase() === 'tap' && p.id === 0) count++;
            else if (action.toLowerCase() === 'tap' && p.id === 1) {
              failedTaps++;
              throw new Error('intentional test failure');
            } else throw new Error('unknown action');
            commit();
            return JSON.stringify({route:'a11y-test'});
          };
          commit();
        })();
    """.trimIndent()

    private fun findButtonNode(provider: android.view.accessibility.AccessibilityNodeProvider): Pair<Int, AccessibilityNodeInfo>? {
        var id = 1
        while (id < 64) {
            val info = provider.createAccessibilityNodeInfo(id) ?: return null
            if ("android.widget.Button" == info.className.toString()) return id to info
            id++
        }
        return null
    }

    private fun findWindowLabel(label: String): AccessibilityNodeInfo? {
        fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.contentDescription?.toString() == label) return AccessibilityNodeInfo.obtain(node)
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try {
                    search(child)?.let { return it }
                } finally {
                    child.recycle()
                }
            }
            return null
        }

        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        try {
            if (root.packageName != instrumentation.targetContext.packageName) return null
            return search(root)
        } finally {
            root.recycle()
        }
    }

    private fun awaitWindowLabel(label: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        do {
            findWindowLabel(label)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("No node labelled '$label' was reachable from the active window")
    }

    @Test
    fun dayPlanCanBeDiscoveredAndOperatedFromTheWindowTree() {
        val scenario = launchApp()
        val packagedEngine = onViewSurface(scenario) { it.engine }
        val dayPlan = instrumentation.context.assets.open("framework_feel_app.js").use { it.readBytes() }
        var testEngine: TenunEngine? = null
        try {
            onViewSurface(scenario) { view ->
                val engine = TenunEngine(dayPlan)
                testEngine = engine
                view.engine = engine
            }
            awaitWindowLabel("0 / 3").recycle()
            val complete = awaitWindowLabel("Complete task")
            try {
                assertEquals("android.widget.Button", complete.className.toString())
                assertTrue(complete.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            } finally {
                complete.recycle()
            }
            awaitWindowLabel("1 / 3").recycle()

            val progress = awaitWindowLabel("View progress")
            val host = progress.parent
            try {
                assertNotNull("the virtual button has an Android host parent", host)
                // A route changes the root's children, so the service must
                // be told to invalidate the host's cached subtree.
                val event = instrumentation.uiAutomation.executeAndWaitForEvent({
                    assertTrue(progress.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                }, { change ->
                    if (change.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                        (change.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) == 0
                    ) return@executeAndWaitForEvent false
                    val source = change.source
                    try {
                        source != null && source == host
                    } finally {
                        source?.recycle()
                    }
                }, 5_000L)
                event.recycle()
            } finally {
                host?.recycle()
                progress.recycle()
            }
            awaitWindowLabel("Back to today").recycle()
            assertNull("the outgoing route is no longer in the tree", findWindowLabel("Complete task"))
        } finally {
            onViewSurface(scenario) { view ->
                view.engine = packagedEngine
                testEngine?.destroy()
            }
        }
    }

    @Test
    fun providerExposesSceneSemanticsAsFrameworkNodes() {
        instrumentation.runOnMainSync {
            val engine = TenunEngine(bundle.toByteArray(Charsets.UTF_8))
            val view = TenunSurfaceView(instrumentation.targetContext)
            try {
                view.engine = engine
                val provider = view.accessibilityNodeProvider!!
                assertNotNull(provider)

                val (buttonId, button) = findButtonNode(provider)!!
                assertEquals("Plus", button.contentDescription.toString())
                assertTrue(button.isClickable)
                assertTrue(button.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                val screenBounds = android.graphics.Rect()
                button.getBoundsInScreen(screenBounds)
                assertTrue("bounds must be populated", !screenBounds.isEmpty)

                // The static text node reads through with its label.
                var textId = 1
                var textNode: AccessibilityNodeInfo? = null
                while (textId < 64) {
                    val info = provider.createAccessibilityNodeInfo(textId)!!
                    if ("android.widget.TextView" == info.className.toString() &&
                        info.contentDescription?.toString()?.startsWith("count ") == true
                    ) {
                        textNode = info
                        break
                    }
                    textId++
                }
                assertNotNull(textNode)
                assertEquals("count 0", textNode!!.contentDescription.toString())
                assertNull("unallocated virtual id must yield no node", provider.createAccessibilityNodeInfo(9999))

                var healthyDispatches = 0
                view.onFirstSuccessfulDispatch = { healthyDispatches++ }
                view.layout(0, 0, 320, 200)
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val touch = MotionEvent.obtain(now, now, action, 180f, 96f, 0)
                    try {
                        assertTrue(view.dispatchTouchEvent(touch))
                    } finally {
                        touch.recycle()
                    }
                }
                assertEquals("the failing touch reached the JS handler", "1", engine.dispatchActionResult("FAILED_TAPS"))
                assertEquals("a consumed touch that threw is not evidence of trial health", 0, healthyDispatches)

                // ACTION_CLICK dispatches the same tap a finger does and
                // satisfies the same OTA interaction check.
                assertTrue(provider.performAction(buttonId, AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(1, healthyDispatches)
                val after = findButtonNode(provider)!!
                // The re-committed scene re-reads through the same virtual id.
                assertEquals(buttonId, after.first)
                val updatedText = provider.createAccessibilityNodeInfo(textId)!!
                assertEquals("count 1", updatedText.contentDescription.toString())

                // Accessibility focus round trip through the provider.
                assertTrue(provider.performAction(buttonId, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                val focused = provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                assertNotNull(focused)
                assertEquals("Plus", focused!!.contentDescription.toString())
                assertTrue(provider.performAction(buttonId, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null))
                assertNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
            } finally {
                view.engine = null
                engine.destroy()
            }
        }
    }
}
