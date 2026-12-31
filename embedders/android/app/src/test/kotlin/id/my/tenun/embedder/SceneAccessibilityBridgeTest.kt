package id.my.tenun.embedder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TN-180 (TN-091 slice 1): scene-semantics parsing and the bridge state
 * machine — virtual-id stability, commit diffing, live-region
 * announcements, and focus bookkeeping. Pure JVM; no Android types.
 */
class SceneAccessibilityBridgeTest {

    private fun scene(semanticsJson: String?): String {
        val semantics = semanticsJson?.let { """"semantics":$it,""" } ?: ""
        return """{"tenun":"display-list","version":1,"designWidth":320,"contentHeight":100,
            "background":"#101014","ops":[],"taps":[],$semantics"transition":null}"""
    }

    private fun node(
        id: String, role: String = "text", label: String? = null, value: String? = null,
        liveRegion: Boolean = false, pressTapId: Int? = null, scroll: String? = null
    ): SceneSemantics.Node = SceneSemantics.Node(
        id = id, role = role, label = label, value = value, hint = null,
        focused = false, readOnly = false, disabled = false,
        x = 0f, y = 0f, w = 10f, h = 10f,
        pressTapId = pressTapId, longPressTapId = null, scroll = scroll, liveRegion = liveRegion
    )

    @Test
    fun ownerIdentityRetiresHandlesWithoutBreakingFieldUpdates() {
        val state = SemanticsBridgeState()
        val button = node("bounds", role = "button", label = "Open", pressTapId = 0)
        val field = node("field", role = "textfield", value = "one", pressTapId = 1)
        state.onSceneCommitted(SceneSemantics(listOf(button, field), "A#0"))
        val oldButton = state.virtualIdFor("bounds")!!
        val oldField = state.virtualIdFor("field")!!
        assertTrue(state.setAccessibilityFocus(oldField))
        state.onSceneCommitted(SceneSemantics(listOf(button, field.copy(value = "two", focused = true)), "A#0"))
        assertEquals(oldField, state.virtualIdFor("field"))
        assertEquals(oldField, state.focusedVirtualId())
        val diff = state.onSceneCommitted(SceneSemantics(listOf(button, field), "B#1"))
        assertTrue(diff.structureChanged)
        assertTrue(diff.focusCleared)
        assertTrue(diff.announcements.isEmpty())
        assertNull(state.nodeByVirtualId(oldButton))
        assertNull(state.nodeByVirtualId(oldField))
        val second = state.virtualIdFor("bounds")!!
        assertTrue(second != oldButton)
        state.onSceneCommitted(SceneSemantics(listOf(button, field), "A#2"))
        assertNull(state.nodeByVirtualId(second))
        assertTrue(state.virtualIdFor("bounds") != oldButton)
    }

    @Test
    fun legacyTransitionRetiresIdenticalNodes() {
        val state = SemanticsBridgeState()
        val semantics = SceneSemantics(listOf(node("button", role = "button", label = "Open", pressTapId = 0)))
        state.onSceneCommitted(semantics)
        val old = state.virtualIdFor("button")!!
        assertTrue(state.setAccessibilityFocus(old))
        val diff = state.onSceneCommitted(semantics, forceRetireAll = true)
        assertTrue(diff.structureChanged)
        assertTrue(diff.focusCleared)
        assertNull(state.nodeByVirtualId(old))
        assertTrue(state.virtualIdFor("button") != old)
    }

    @Test
    fun ownerIdParsingIsStrict() {
        assertEquals("route#1", DisplayListScene.parse(scene("""{"semanticsVersion":1,"ownerId":"route#1","nodes":[]}"""))!!.semantics!!.ownerId)
        for (bad in listOf("\"\"", "42", "null", "false")) {
            assertThrows(SceneContractException::class.java) {
                DisplayListScene.parse(scene("""{"semanticsVersion":1,"ownerId":$bad,"nodes":[]}"""))
            }
        }
    }

    @Test
    fun parsesSemanticsBlockStrictly() {
        val semantics = """{"semanticsVersion":1,"nodes":[
            {"id":"plus","role":"button","label":"Plus","bounds":{"x":0,"y":0,"w":96,"h":64},
             "actions":[{"name":"press","tapId":3}]},
            {"id":"status","role":"alert","value":"idle","liveRegion":true,
             "bounds":{"x":0,"y":64,"w":200,"h":40}},
            {"id":"item","role":"button","label":"Item","scroll":"list",
             "bounds":{"x":0,"y":0,"w":100,"h":50},"state":{"focused":false},
             "actions":[{"name":"long-press","tapId":7}]}
        ]}"""
        val parsed = DisplayListScene.parse(scene(semantics))!!.semantics!!
        assertEquals(3, parsed.nodes.size)
        val plus = parsed.nodes[0]
        assertEquals("button", plus.role)
        assertEquals("Plus", plus.label)
        assertEquals(3, plus.pressTapId)
        val status = parsed.nodes[1]
        assertTrue(status.liveRegion)
        assertEquals("idle", status.value)
        val item = parsed.nodes[2]
        assertEquals("list", item.scroll)
        assertEquals(7, item.longPressTapId)
        assertNull(item.pressTapId)
    }

    @Test
    fun absentSemanticsIsNullAndMalformedFailsVisibly() {
        assertNull(DisplayListScene.parse(scene(null))!!.semantics)
        // Unknown version: a contract violation, not a silent skip.
        assertThrows(SceneContractException::class.java) {
            DisplayListScene.parse(scene("""{"semanticsVersion":2,"nodes":[]}"""))
        }
        // Duplicate ids, missing ids, unknown actions.
        assertThrows(SceneContractException::class.java) {
            DisplayListScene.parse(scene(
                """{"semanticsVersion":1,"nodes":[
                    {"id":"a","role":"text","bounds":{"x":0,"y":0,"w":1,"h":1}},
                    {"id":"a","role":"text","bounds":{"x":0,"y":0,"w":1,"h":1}}]}"""))
        }
        assertThrows(SceneContractException::class.java) {
            DisplayListScene.parse(scene(
                """{"semanticsVersion":1,"nodes":[{"role":"text","bounds":{"x":0,"y":0,"w":1,"h":1}}]}"""))
        }
        assertThrows(SceneContractException::class.java) {
            DisplayListScene.parse(scene(
                """{"semanticsVersion":1,"nodes":[
                    {"id":"a","role":"text","bounds":{"x":0,"y":0,"w":1,"h":1},
                     "actions":[{"name":"shout","tapId":1}]}]}"""))
        }
    }

    @Test
    fun virtualIdsAreStableAcrossCommitsAndRetiredIdsNeverReuse() {
        val state = SemanticsBridgeState()
        val first = state.onSceneCommitted(SceneSemantics(listOf(node("a"), node("b"))))
        val idA1 = state.virtualIdFor("a")!!
        val idB1 = state.virtualIdFor("b")!!
        // b disappears, c arrives: a keeps its id, c does NOT inherit b's.
        state.onSceneCommitted(SceneSemantics(listOf(node("a"), node("c"))))
        assertEquals(idA1, state.virtualIdFor("a"))
        val idC = state.virtualIdFor("c")!!
        assertTrue(idC != idB1)
        assertEquals(node("c").id, state.nodeByVirtualId(idC)!!.id)
        assertNull(state.nodeByVirtualId(idB1))
        assertEquals(0, first.changedVirtualIds.size) // first commit: nothing to diff
    }

    @Test
    fun staleActionHandlesDoNotResolveAfterAControlIsRebound() {
        val state = SemanticsBridgeState()
        val button = node("bounds-derived-id", role = "button", label = "Open A", pressTapId = 0)
        val field = node("title", role = "textfield", value = "A", pressTapId = 1)
        state.onSceneCommitted(SceneSemantics(listOf(button, field)))
        val oldButton = state.virtualIdFor(button.id)!!
        val oldField = state.virtualIdFor(field.id)!!
        assertTrue(state.setAccessibilityFocus(oldButton))

        // Same semantic id and tap slot, different control at those bounds.
        val replacement = button.copy(label = "Open C")
        val edited = field.copy(value = "typed", focused = true)
        val changed = state.onSceneCommitted(SceneSemantics(listOf(replacement, edited)))
        assertTrue(changed.structureChanged)
        assertTrue(changed.focusCleared)
        assertNull(state.nodeByVirtualId(oldButton))
        assertEquals(replacement, state.nodeByVirtualId(state.virtualIdFor(button.id)!!))
        assertEquals(edited, state.nodeByVirtualId(oldField)) // ordinary edits retain focus/identity

        // A different focus tap must not receive an old ACTION_SET_TEXT.
        state.onSceneCommitted(SceneSemantics(listOf(replacement, edited.copy(pressTapId = 2))))
        assertNull(state.nodeByVirtualId(oldField))
    }

    @Test
    fun childListFollowsSceneOrderAndInvalidatesOnlyOnStructureChanges() {
        val state = SemanticsBridgeState()
        val a = node("a")
        val b = node("b")
        assertTrue(state.onSceneCommitted(SceneSemantics(listOf(a, b))).structureChanged)
        val firstOrder = state.virtualIdsInOrder()
        assertEquals(listOf(state.virtualIdFor("a"), state.virtualIdFor("b")), firstOrder)

        val labelled = a.copy(label = "new label")
        assertFalse(state.onSceneCommitted(SceneSemantics(listOf(labelled, b))).structureChanged)
        assertEquals(firstOrder, state.virtualIdsInOrder())

        assertTrue(state.onSceneCommitted(SceneSemantics(listOf(b, labelled))).structureChanged)
        assertEquals(firstOrder.reversed(), state.virtualIdsInOrder())
        assertTrue(state.onSceneCommitted(SceneSemantics(listOf(b))).structureChanged)
        assertEquals(listOf(firstOrder.last()), state.virtualIdsInOrder())
        assertTrue(state.onSceneCommitted(null).structureChanged)
        assertTrue(state.virtualIdsInOrder().isEmpty())
        assertFalse(state.onSceneCommitted(null).structureChanged)
    }

    @Test
    fun changedContentDiffsAndLiveRegionsAnnounceExplicitly() {
        val state = SemanticsBridgeState()
        state.onSceneCommitted(SceneSemantics(listOf(
            node("counter", role = "text", label = "count 0"),
            node("status", role = "alert", value = "idle", liveRegion = true)
        )))
        val diff = state.onSceneCommitted(SceneSemantics(listOf(
            node("counter", role = "text", label = "count 1"),
            node("status", role = "alert", value = "running", liveRegion = true)
        )))
        // Ordinary text change: a content-changed event, no announcement.
        assertEquals(listOf(state.virtualIdFor("counter")), diff.changedVirtualIds)
        // Live region: an explicit announcement carrying the new value.
        assertEquals(listOf("running"), diff.announcements)
        // Unchanged commit: quiet.
        val quiet = state.onSceneCommitted(SceneSemantics(listOf(
            node("counter", role = "text", label = "count 1"),
            node("status", role = "alert", value = "running", liveRegion = true)
        )))
        assertTrue(quiet.changedVirtualIds.isEmpty() && quiet.announcements.isEmpty())
    }

    @Test
    fun announcementsAreRateLimitedPerCommit() {
        val state = SemanticsBridgeState()
        state.onSceneCommitted(SceneSemantics(listOf(
            node("a", value = "1", liveRegion = true),
            node("b", value = "1", liveRegion = true),
            node("c", value = "1", liveRegion = true)
        )))
        val diff = state.onSceneCommitted(SceneSemantics(listOf(
            node("a", value = "2", liveRegion = true),
            node("b", value = "2", liveRegion = true),
            node("c", value = "2", liveRegion = true)
        )))
        assertEquals(SemanticsBridgeState.MAX_ANNOUNCEMENTS_PER_COMMIT, diff.announcements.size)
    }

    @Test
    fun focusSurvivesIdStabilityAndClearsWhenTheNodeDisappears() {
        val state = SemanticsBridgeState()
        state.onSceneCommitted(SceneSemantics(listOf(node("a", role = "button", pressTapId = 0))))
        val idA = state.virtualIdFor("a")!!
        assertTrue(state.setAccessibilityFocus(idA))
        assertEquals(idA, state.focusedVirtualId())
        // Same id on the next commit: focus persists.
        state.onSceneCommitted(SceneSemantics(listOf(node("a", role = "button", pressTapId = 0))))
        assertEquals(idA, state.focusedVirtualId())
        // The focused node leaves the scene: focus clears.
        val diff = state.onSceneCommitted(SceneSemantics(listOf(node("z"))))
        assertNull(state.focusedVirtualId())
        assertTrue(diff.focusCleared)
        // A null semantics commit (engine swap) clears everything.
        state.onSceneCommitted(SceneSemantics(listOf(node("q"))))
        state.setAccessibilityFocus(state.virtualIdFor("q"))
        state.onSceneCommitted(null)
        assertNull(state.focusedVirtualId())
        assertNull(state.virtualIdFor("q"))
    }

    private fun assertThrows(type: Class<out Throwable>, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            assertTrue("expected ${type.simpleName}, got ${e.javaClass.simpleName}", type.isInstance(e))
            return
        }
        throw AssertionError("expected ${type.simpleName} was not thrown")
    }
}
