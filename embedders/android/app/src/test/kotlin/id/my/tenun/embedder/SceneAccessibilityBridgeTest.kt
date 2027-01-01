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
    fun routeOwnerChangeRetiresTheWholeTreeWithoutDiffingAcrossRoutes() {
        val state = SemanticsBridgeState()
        val action = node("go", role = "button", label = "Go", pressTapId = 0).copy(longPressTapId = 1)
        val status = node("status", value = "one", liveRegion = true)
        state.onSceneCommitted(SceneSemantics(listOf(action, status), ownerId = "A#1"))
        val oldAction = state.virtualIdFor(action.id)!!
        val oldStatus = state.virtualIdFor(status.id)!!
        assertTrue(state.setAccessibilityFocus(oldStatus))
        val diff = state.onSceneCommitted(SceneSemantics(listOf(action.copy(), status.copy(value = "two")), ownerId = "B#2"))
        assertTrue(diff.structureChanged)
        assertTrue(diff.focusCleared)
        assertTrue(diff.announcements.isEmpty())
        assertNull(state.nodeByVirtualId(oldAction))
        assertNull(state.nodeByVirtualId(oldStatus))
        val second = state.virtualIdFor(action.id)!!
        assertEquals(action, state.nodeByVirtualId(second))
        state.onSceneCommitted(SceneSemantics(listOf(action, status), ownerId = "A#3"))
        assertNull(state.nodeByVirtualId(second))
        assertTrue(state.virtualIdFor(action.id) != oldAction)
    }

    @Test
    fun legacyTransitionRetiresIdenticalNodes() {
        val state = SemanticsBridgeState()
        val semantics = SceneSemantics(listOf(node("title", label = "Details")))
        state.onSceneCommitted(semantics)
        val old = state.virtualIdFor("title")!!
        assertTrue(state.setAccessibilityFocus(old))
        val diff = state.onSceneCommitted(semantics.copy(), legacyNavigation = true)
        assertTrue(diff.structureChanged)
        assertTrue(diff.focusCleared)
        assertNull(state.nodeByVirtualId(old))
        assertTrue(state.virtualIdFor("title") != old)
    }

    @Test
    fun ownerIdParsingIsStrictWhenPresent() {
        assertNull(DisplayListScene.parse(scene("""{"semanticsVersion":1,"nodes":[]}"""))!!.semantics!!.ownerId)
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
    fun identicalFallbackActionIsRetiredOnReplacementButNotOnReplay() {
        val state = SemanticsBridgeState()
        val button = node("sem@0,0,10,10", role = "button", label = "Remove", pressTapId = 0)
        val initial = SceneSemantics(listOf(button), ownerId = "cart#1")
        state.onSceneCommitted(initial)
        val stale = state.virtualIdFor(button.id)!!
        assertFalse(state.onSceneCommitted(initial).structureChanged) // acknowledged replay
        assertEquals(stale, state.virtualIdFor(button.id))

        // Another item inherits the exact same bounds-derived node.
        val changed = state.onSceneCommitted(SceneSemantics(listOf(button.copy()), ownerId = "cart#1"))
        assertNull(state.nodeByVirtualId(stale))
        assertTrue(changed.structureChanged)
        assertEquals(button, state.nodeByVirtualId(state.virtualIdFor(button.id)!!))
    }

    @Test
    fun explicitFieldKeepsFocusThroughUpdatesAndReindexedTapsButNotAcrossOwners() {
        val state = SemanticsBridgeState()
        val field = node("title", role = "textfield", value = "A", pressTapId = 1)
        state.onSceneCommitted(SceneSemantics(listOf(field), ownerId = "A#1"))
        val oldField = state.virtualIdFor(field.id)!!
        assertTrue(state.setAccessibilityFocus(oldField))
        val edited = field.copy(value = "typed", focused = true, pressTapId = 2)
        val changed = state.onSceneCommitted(SceneSemantics(listOf(edited), ownerId = "A#1"))
        assertFalse(changed.focusCleared)
        assertEquals(edited, state.nodeByVirtualId(oldField))
        assertEquals(oldField, state.focusedVirtualId())

        val onOtherRoute = state.onSceneCommitted(SceneSemantics(listOf(edited), ownerId = "B#2"))
        assertTrue(onOtherRoute.focusCleared)
        assertNull(state.nodeByVirtualId(oldField))
        assertEquals(edited, state.nodeByVirtualId(state.virtualIdFor(field.id)!!))
    }

    @Test
    fun ownerlessFocusResponseCanFinishOnlyTheInFlightEdit() {
        val field = node("title", role = "textfield", label = "Title", value = "A", pressTapId = 0).copy(pressIsFocus = true)
        val input = TextInputDescriptor(
            id = field.id, x = field.x.toDouble(), y = field.y.toDouble(), w = field.w.toDouble(), h = field.h.toDouble(), text = "A",
            selection = TextInputSelection(0, 0), composing = null, focused = false,
            sessionId = 0, revision = 0, keyboardType = "text", returnAction = "done", readOnly = false, label = "Title"
        )
        val before = DisplayListScene(320f, 480f, "#101014", listOf(DisplayListScene.Op.TextInputOp(input)),
            emptyList(), semantics = SceneSemantics(listOf(field)))
        val focused = input.copy(focused = true, sessionId = 7, selection = TextInputSelection(1, 1))
        val after = before.copy(ops = listOf(DisplayListScene.Op.TextInputOp(focused)),
            semantics = SceneSemantics(listOf(field.copy(focused = true))))
        val state = SemanticsBridgeState()
        state.onSceneCommitted(before.semantics)
        val stale = state.virtualIdFor(field.id)!!
        state.onSceneCommitted(after.semantics)
        assertNull(state.nodeByVirtualId(stale))
        assertTrue(after.isOwnerlessFocusResponseTo(before, field))
        assertFalse(after.isOwnerlessFocusResponseTo(before, field.copy()))
        val genericPress = field.copy(pressIsFocus = false)
        val genericBefore = before.copy(semantics = SceneSemantics(listOf(genericPress)))
        val genericAfter = after.copy(semantics = SceneSemantics(listOf(genericPress.copy(focused = true))))
        assertFalse(genericAfter.isOwnerlessFocusResponseTo(genericBefore, genericPress))
        assertFalse(after.copy(transition = SceneTransition("slide", 400, "forward")).isOwnerlessFocusResponseTo(before, field))
        assertFalse(after.copy(taps = listOf(DisplayListScene.Tap(0f, 0f, 10f, 10f, "tap", "{}")))
            .isOwnerlessFocusResponseTo(before, field))
        assertFalse(after.copy(ops = listOf(DisplayListScene.Op.TextInputOp(focused.copy(text = "B"))))
            .isOwnerlessFocusResponseTo(before, field))
        assertFalse(after.copy(semantics = SceneSemantics(listOf(field.copy(focused = true, label = "Replacement"))))
            .isOwnerlessFocusResponseTo(before, field))
    }

    @Test
    fun ownerlessFocusKeepsTheViewportAndSurroundingRecordPaint() {
        val field = node("title", role = "textfield", value = "Same", pressTapId = 0, scroll = "record")
            .copy(x = 10f, y = 30f, w = 100f, h = 40f, pressIsFocus = true)
        val input = TextInputDescriptor(
            field.id, 10.0, 30.0, 100.0, 40.0, "Same", TextInputSelection(4, 4), null,
            false, 0, 0, "text", "done", false, "Title"
        )
        val heading = DisplayListScene.Op.TextOp(DisplayListScene.Text(10f, 20f, "Record A", 14f, 500, "#ffffff"))
        val region = DisplayListScene.Op.ScrollRegionOp("record", 20f, 100f, 200f, 120f, 220f,
            listOf(heading, DisplayListScene.Op.TextInputOp(input)))
        val before = DisplayListScene(320f, 480f, "#101014", listOf(region),
            listOf(DisplayListScene.Tap(field.x, field.y, field.w, field.h, "tap", "{\"id\":0}", scroll = "record")),
            semantics = SceneSemantics(listOf(field)))
        val focused = region.copy(ops = listOf(heading,
            DisplayListScene.Op.TextInputOp(input.copy(focused = true, sessionId = 1))))
        val after = before.copy(ops = listOf(focused), semantics = SceneSemantics(listOf(field.copy(focused = true))))
        val moved = after.copy(ops = listOf(focused.copy(y = 200f)))
        val relabeled = after.copy(ops = listOf(focused.copy(ops = listOf(
            heading.copy(text = heading.text.copy(text = "Record B"))) + focused.ops.drop(1))))
        assertTrue("the editor stayed in the same viewport", after.isOwnerlessFocusResponseTo(before, field))
        assertFalse("same local field in a moved viewport is not continuity", moved.isOwnerlessFocusResponseTo(before, field))
        assertFalse("paint-only record label changed", relabeled.isOwnerlessFocusResponseTo(before, field))
        val resized = after.copy(ops = listOf(focused.copy(h = 80f)))
        assertFalse("viewport clip changed", resized.isOwnerlessFocusResponseTo(before, field))
        val reanchored = heading.copy(text = heading.text.copy(fixed = true, anchor = "bottom", anchorSize = 15f))
        val anchored = after.copy(ops = listOf(focused.copy(ops = listOf(reanchored) + focused.ops.drop(1))))
        assertFalse("paint anchor changed", anchored.isOwnerlessFocusResponseTo(before, field))
        assertFalse("region identity changed", after.copy(ops = listOf(focused.copy(id = "other-record")))
            .isOwnerlessFocusResponseTo(before, field))
        assertFalse("descriptor left its enclosing viewport", after.copy(ops = listOf(
            focused.copy(ops = focused.ops.dropLast(1)), focused.ops.last()
        )).isOwnerlessFocusResponseTo(before, field))
        assertFalse("duplicate scroll tags cannot identify one viewport", before.copy(ops = listOf(region,
            region.copy(ops = emptyList()))).canStartOwnerlessTextEdit(field))
    }

    @Test
    fun ownerlessFocusDoesNotHidePaintOnlyChangesInsideTheFieldBounds() {
        val field = node("title", role = "textfield", value = "Record AB", pressTapId = 0)
            .copy(x = 10f, y = 30f, w = 100f, h = 40f, pressIsFocus = true)
        val input = TextInputDescriptor(field.id, 10.0, 30.0, 100.0, 40.0, "Record AB",
            TextInputSelection(9, 9), null, false, 0, 0, "text", "done", false, "Title")
        val text = DisplayListScene.Op.TextOp(DisplayListScene.Text(22f, 60f, "Record A", 14f, 400, "#ffffff",
            clip = DisplayListScene.Clip(22f, 32f, 76f, 36f)))
        val fill = DisplayListScene.Op.RectOp(
            DisplayListScene.Rect(22f, 38f, 32f, 12f, 0f, "#123456", false, 0f, null, 0f))
        val rule = DisplayListScene.Op.LineOp(23f, 34f, 55f, 34f, "#ffffff", 1f)
        val before = DisplayListScene(320f, 480f, "#101014", listOf(text, fill, rule, DisplayListScene.Op.TextInputOp(input)),
            emptyList(), semantics = SceneSemantics(listOf(field)))
        val after = before.copy(ops = before.ops.dropLast(1) + DisplayListScene.Op.TextInputOp(input.copy(focused = true, sessionId = 1)),
            semantics = SceneSemantics(listOf(field.copy(focused = true))))
        assertTrue(after.isOwnerlessFocusResponseTo(before, field))
        assertFalse("clipped value paint must not disappear", after.copy(ops = after.ops.drop(1))
            .isOwnerlessFocusResponseTo(before, field))
        assertFalse("record highlight changed", after.copy(ops = after.ops.filterNot { it == fill })
            .isOwnerlessFocusResponseTo(before, field))
        assertFalse("an ordinary line is not a caret", after.copy(ops = after.ops.filterNot { it == rule })
            .isOwnerlessFocusResponseTo(before, field))
    }

    @Test
    fun ownerlessFocusOnlyIgnoresChromeFromTheTextFieldPaintRun() {
        val field = node("title", role = "textfield", pressTapId = 0).copy(
            x = 10f, y = 30f, w = 100f, h = 40f, pressIsFocus = true
        )
        val focusColor = "#4455cc"
        val input = TextInputDescriptor(field.id, 10.0, 30.0, 100.0, 40.0, "",
            TextInputSelection(0, 0), null, false, 0, 0, "text", "done", false, "Title",
            placeholder = "Go", outlineColors = TextInputDescriptor.OutlineColors("#222222", focusColor))
        val fill = DisplayListScene.Rect(10f, 30f, 100f, 40f, 8f, "#ffffff", false, 3f, null, 0f)
        val outline = fill.copy(stroked = true, strokeWidth = 1f, color = "#222222")
        val label = DisplayListScene.Text(22f, 47f, "Title", 12f, 500, "#222222",
            clip = DisplayListScene.Clip(22f, 32f, 76f, 36f))
        val value = DisplayListScene.Op.TextOp(label.copy(y = 58.8f, text = "Go", size = 40f / 3f, weight = 400))
        val caret = DisplayListScene.Op.LineOp(22f, 45.466667f, 22f, 60.8f, focusColor, 1f)
        val beforePaint = listOf(DisplayListScene.Op.RectOp(fill), DisplayListScene.Op.RectOp(outline),
            DisplayListScene.Op.TextOp(label), value, DisplayListScene.Op.TextInputOp(input))
        val afterPaint = listOf(DisplayListScene.Op.RectOp(fill),
            DisplayListScene.Op.RectOp(outline.copy(color = focusColor, strokeWidth = 2f)),
            DisplayListScene.Op.TextOp(label.copy(color = focusColor)), value, caret,
            DisplayListScene.Op.TextInputOp(input.copy(focused = true, sessionId = 1)))
        val before = DisplayListScene(320f, 480f, "#101014", beforePaint, emptyList(),
            semantics = SceneSemantics(listOf(field)))
        val after = before.copy(ops = afterPaint, semantics = SceneSemantics(listOf(field.copy(focused = true))))
        assertTrue("TextField focus chrome alone preserves continuity", after.isOwnerlessFocusResponseTo(before, field))

        fun rejectsSeparatePaint(old: DisplayListScene.Op, new: DisplayListScene.Op) {
            for (prefix in listOf(true, false)) {
                fun withDecoration(paint: List<DisplayListScene.Op>, decoration: DisplayListScene.Op) =
                    if (prefix) listOf(decoration) + paint else paint + decoration
                val original = before.copy(ops = withDecoration(beforePaint, old))
                assertTrue("unchanged overlapping paint is allowed",
                    after.copy(ops = withDecoration(afterPaint, old)).isOwnerlessFocusResponseTo(original, field))
                assertFalse("separate paint changed: $old → $new",
                    after.copy(ops = withDecoration(afterPaint, new)).isOwnerlessFocusResponseTo(original, field))
            }
        }
        for (radius in listOf(0f, 8f)) {
            val red = outline.copy(radius = radius, color = "#ff0000")
            rejectsSeparatePaint(DisplayListScene.Op.RectOp(red), DisplayListScene.Op.RectOp(red.copy(color = "#00ff00")))
        }
        rejectsSeparatePaint(DisplayListScene.Op.TextOp(label), DisplayListScene.Op.TextOp(label.copy(color = "#00ff00")))
        rejectsSeparatePaint(DisplayListScene.Op.RectOp(fill), DisplayListScene.Op.RectOp(fill.copy(color = "#00ff00")))
        rejectsSeparatePaint(DisplayListScene.Op.RectOp(outline), DisplayListScene.Op.RectOp(outline.copy(shadow = 2f)))
        rejectsSeparatePaint(caret, caret.copy(color = "#00ff00"))

        val displacedCaret = caret.copy(x1 = 50f, x2 = 50f)
        assertFalse("caret-shaped paint at the wrong text offset is not editor chrome",
            after.copy(ops = afterPaint.map { if (it == caret) displacedCaret else it })
                .isOwnerlessFocusResponseTo(before, field))
        val wrongColorCaret = caret.copy(color = "#00ff00")
        assertFalse("an adjacent line must use the editor outline's focus color",
            after.copy(ops = afterPaint.map { if (it == caret) wrongColorCaret else it })
                .isOwnerlessFocusResponseTo(before, field))

        fun rejectsInRunBoxChange(index: Int, rect: DisplayListScene.Rect) {
            val changed = afterPaint.toMutableList().apply { this[index] = DisplayListScene.Op.RectOp(rect) }
            assertFalse(after.copy(ops = changed).isOwnerlessFocusResponseTo(before, field))
        }
        rejectsInRunBoxChange(0, fill.copy(color = "#00ff00"))
        rejectsInRunBoxChange(0, fill.copy(colorTo = "#00ff00"))
        rejectsInRunBoxChange(1, outline.copy(color = focusColor, strokeWidth = 1f))
        rejectsInRunBoxChange(1, outline.copy(color = "#00ff00", strokeWidth = 2f))
    }

    @Test
    fun ownerlessFocusKeepsAnUnfocusedLabelCueDistinctFromTheValueForeground() {
        val field = node("title", role = "textfield", pressTapId = 0).copy(
            x = 10f, y = 30f, w = 52f, h = 60f, pressIsFocus = true
        )
        val input = TextInputDescriptor(field.id, 10.0, 30.0, 52.0, 60.0, "",
            TextInputSelection(0, 0), null, false, 0, 0, "text", "done", false, "A😀BC", placeholder = "Go",
            outlineColors = TextInputDescriptor.OutlineColors("#80859a", "#4059b8"))
        val fill = DisplayListScene.Rect(10f, 30f, 52f, 60f, 8f, "#ffffff", false, 3f, null, 0f)
        val outline = fill.copy(stroked = true, strokeWidth = 1f, color = "#80859a")
        val foreground = "#1b243b"
        val focusColor = "#4059b8"
        val clip = DisplayListScene.Clip(22f, 32f, 28f, 56f)
        // The label window fits four UTF-16 units, including the whole emoji.
        val label = DisplayListScene.Text(22f, 47f, "A😀B", 12f, 500, foreground, clip = clip)
        val placeholder = DisplayListScene.Op.TextOp(
            DisplayListScene.Text(22f, 73.2f, "Go", 17f, 400, foreground, clip = clip)
        )
        val caret = DisplayListScene.Op.LineOp(22f, 56.2f, 22f, 75.2f, focusColor, 1f)
        fun run(focused: Boolean, labelText: String = label.text, unfocusedColor: String = foreground): DisplayListScene {
            val ops = buildList {
                add(DisplayListScene.Op.RectOp(fill))
                add(DisplayListScene.Op.RectOp(if (focused) outline.copy(color = focusColor, strokeWidth = 2f) else outline))
                add(DisplayListScene.Op.TextOp(label.copy(text = labelText, color = if (focused) focusColor else unfocusedColor)))
                add(placeholder)
                if (focused) add(caret)
                add(DisplayListScene.Op.TextInputOp(if (focused) input.copy(focused = true, sessionId = 1) else input))
            }
            return DisplayListScene(320f, 480f, "#101014", ops, emptyList(),
                semantics = SceneSemantics(listOf(if (focused) field.copy(focused = true) else field)))
        }
        val focused = run(true)
        assertTrue("clipped label with a shared foreground is canonical", focused.isOwnerlessFocusResponseTo(run(false), field))
        assertFalse("the unfocused label's red cue is not editor foreground",
            focused.isOwnerlessFocusResponseTo(run(false, unfocusedColor = "#ff0000"), field))
        for (noncanonical in listOf("", "A😀", "A😀BC")) {
            assertFalse("a shared prefix is not the emitted label window: '$noncanonical'",
                run(true, noncanonical).isOwnerlessFocusResponseTo(run(false, noncanonical), field))
        }
    }

    @Test
    fun ownerlessFocusRequiresTheEmittedValueOrPlaceholderAtWirePrecision() {
        // Matches placeTextField at width 57.6: the inner width is 33.6,
        // exactly enough for Title, but the Float width rounds down.
        fun scene(
            focused: Boolean,
            labelText: String = "Title",
            labelColor: String = if (focused) "#4059b8" else "#1b243b",
            valueText: String? = "Go",
            valueColor: String = "#1b243b",
            valueX: Double = 22.0,
            inputText: String = "Go",
            placeholder: String? = null,
            selection: Int = inputText.length,
            width: Double = 57.6,
            restingColor: String? = "#80859a",
            outlineColor: String = if (focused) "#4059b8" else "#80859a",
            caretColor: String = "#4059b8"
        ): DisplayListScene {
            val innerWidth = width - 24
            val clip = """"clip":{"x":22,"y":32,"w":$innerWidth,"h":56}"""
            val caretX = 22 + (selection * 17 * 0.56).let { it - maxOf(0.0, it - innerWidth + 1) }
            return DisplayListScene.parse("""
                {"tenun":"display-list","ops":[
                  {"op":"rect","x":10,"y":30,"w":$width,"h":60,"r":8,"color":"#ffffff"},
                  {"op":"outline","x":10,"y":30,"w":$width,"h":60,"r":8,"width":${if (focused) 2 else 1},
                   "color":"$outlineColor"},
                  {"op":"text","x":22,"y":47,"size":12,"weight":500,"text":"$labelText","color":"$labelColor",$clip},
                  ${if (valueText == null) "" else """{"op":"text","x":$valueX,"y":73.2,"size":17,"weight":400,
                    "text":"$valueText","color":"$valueColor",$clip},"""}
                  ${if (!focused) "" else """{"op":"line","x1":$caretX,"x2":$caretX,"y1":56.2,"y2":75.2,
                    "width":1,"color":"$caretColor"},"""}
                  {"op":"text-input","id":"title","x":10,"y":30,"w":$width,"h":60,"text":"$inputText",
                   ${if (placeholder == null) "" else """"placeholder":"$placeholder","""}
                   ${if (restingColor == null) "" else """"outlineColors":{"resting":"$restingColor","focused":"#4059b8"},"""}
                   "selection":{"base":$selection,"extent":$selection},"composing":null,"focused":$focused,
                   "sessionId":${if (focused) 1 else 0},"revision":0,"keyboardType":"text","returnAction":"done",
                   "readOnly":false,"label":"Title"}
                ],"semantics":{"semanticsVersion":1,"nodes":[{"id":"title","role":"textfield","value":"$inputText",
                  "state":{"focused":$focused},"bounds":{"x":10,"y":30,"w":$width,"h":60},
                  "actions":[{"name":"focus","tapId":0}]}]}}
            """.trimIndent())!!
        }
        fun continues(before: DisplayListScene, after: DisplayListScene) =
            after.isOwnerlessFocusResponseTo(before, before.semantics!!.nodes.single())

        assertTrue("exactly fitting label is canonical", continues(scene(false), scene(true)))
        assertFalse("an arbitrary prefix does not paint Title",
            continues(scene(false, labelText = "Titl"), scene(true, labelText = "Titl")))
        assertFalse("a caption cannot vouch for the unfocused label",
            continues(scene(false, labelColor = "#ff0000", valueText = "Ad", valueColor = "#ff0000"),
                scene(true, valueText = "Ad", valueColor = "#ff0000")))
        assertFalse("a required value cannot be omitted",
            continues(scene(false, labelColor = "#ff0000", valueText = null), scene(true, valueText = null)))
        assertFalse("matching text at the wrong x is not the emitted value",
            continues(scene(false, valueX = 23.0), scene(true, valueX = 23.0)))
        assertTrue("clipped values can keep their full value in the descriptor",
            continues(scene(false, inputText = "Go now", selection = 0, valueText = "Go "),
                scene(true, inputText = "Go now", selection = 0, valueText = "Go ")))
        assertFalse("focus that reveals a different window still requires reacquisition",
            continues(scene(false, inputText = "Go now", valueText = "Go "),
                scene(true, inputText = "Go now", selection = 4, valueText = "o n", valueX = 26.04)))
        assertTrue("declared placeholder can vouch for the label",
            continues(scene(false, inputText = "", placeholder = "Go"), scene(true, inputText = "", placeholder = "Go")))
        assertFalse("an old descriptor cannot vouch for same-slot placeholder paint",
            continues(scene(false, inputText = "", labelColor = "#ff0000", valueColor = "#ff0000"),
                scene(true, inputText = "", valueColor = "#ff0000")))
        assertFalse("substituted placeholder paint is not a foreground witness",
            continues(scene(false, inputText = "", placeholder = "Go", labelColor = "#ff0000", valueText = "Ad", valueColor = "#ff0000"),
                scene(true, inputText = "", placeholder = "Go", valueText = "Ad", valueColor = "#ff0000")))
        assertFalse("a visible declared placeholder cannot be omitted",
            continues(scene(false, inputText = "", placeholder = "Go", valueText = null),
                scene(true, inputText = "", placeholder = "Go", valueText = null)))
        assertFalse("a labeled empty field without a foreground witness must be reacquired",
            continues(scene(false, inputText = "", valueText = null, labelColor = "#ff0000"),
                scene(true, inputText = "", valueText = null)))
        assertFalse("a fully clipped placeholder does not vouch for the label",
            continues(scene(false, width = 40.0, inputText = "", placeholder = "😀", labelText = "Ti",
                valueText = null, labelColor = "#ff0000"),
                scene(true, width = 40.0, inputText = "", placeholder = "😀", labelText = "Ti", valueText = null)))
        assertFalse("a fully clipped nonempty value does not vouch for the label either",
            continues(scene(false, width = 40.0, inputText = "😀", selection = 0, labelText = "Ti", valueText = null),
                scene(true, width = 40.0, inputText = "😀", selection = 0, labelText = "Ti", valueText = null)))
        assertFalse("a resting outline with no witness must stay exact",
            continues(scene(false, restingColor = null), scene(true, restingColor = null)))
        assertFalse("a resting outline does not match the declared role",
            continues(scene(false, outlineColor = "#ff0000"), scene(true)))
        assertFalse("focus must not change the declared palette to account for a replaced cue",
            continues(scene(false, restingColor = "#ff0000", outlineColor = "#ff0000"), scene(true)))
        assertFalse("agreeing focused outline/caret/label still need the declared focus role",
            continues(scene(false), scene(true, outlineColor = "#00ff00", labelColor = "#00ff00", caretColor = "#00ff00")))
    }

    @Test
    fun ownerlessFocusCannotUseInvisibleValuePaintAsAForegroundWitness() {
        val foreground = "#1b243b"
        val focusedColor = "#4059b8"
        fun scene(
            focused: Boolean,
            value: String = "Go",
            asPlaceholder: Boolean = false,
            window: String = value,
            color: String = foreground,
            fillColor: String = "#ffffff",
            background: String = "#101014",
            width: Double = 57.6,
            height: Double = 60.0,
            valueWidth: Float = (width - 24).toFloat(),
            valueHeight: Float = (height - 4).coerceAtLeast(0.0).toFloat(),
            size: Float = minOf(17.0, height / 3).toFloat()
        ): DisplayListScene {
            val text = if (asPlaceholder) "" else value
            val field = node("title", role = "textfield", pressTapId = 0).copy(
                x = 10f, y = 30f, w = width.toFloat(), h = height.toFloat(), value = text,
                focused = focused, pressIsFocus = true
            )
            val input = TextInputDescriptor(field.id, 10.0, 30.0, width, height, text,
                TextInputSelection(0, 0), null, focused, if (focused) 1 else 0, 0, "text", "done", false, "T",
                placeholder = value.takeIf { asPlaceholder },
                outlineColors = TextInputDescriptor.OutlineColors("#80859a", focusedColor))
            val fill = DisplayListScene.Rect(10f, 30f, width.toFloat(), height.toFloat(),
                minOf(8.0, width / 2, height / 2).toFloat(), fillColor, false, 3f, null, 0f)
            val clip = DisplayListScene.Clip(22f, (30 + minOf(2.0, height / 2)).toFloat(),
                (width - 24).toFloat(), (height - 4).coerceAtLeast(0.0).toFloat())
            val baseline = 30 + height * 0.72
            val expectedSize = minOf(17.0, height / 3)
            val ops = buildList {
                add(DisplayListScene.Op.RectOp(fill))
                add(DisplayListScene.Op.RectOp(fill.copy(stroked = true, strokeWidth = if (focused) 2f else 1f,
                    color = if (focused) focusedColor else "#80859a")))
                add(DisplayListScene.Op.TextOp(DisplayListScene.Text(22f, (30 + minOf(height, 17.0)).toFloat(),
                    if (expectedSize * 0.56 <= clip.w) "T" else "", minOf(12.0, expectedSize).toFloat(), 500,
                    if (focused) focusedColor else color, clip = clip)))
                add(DisplayListScene.Op.TextOp(DisplayListScene.Text(22f, baseline.toFloat(), window,
                    size, 400, color, clip = clip.copy(w = valueWidth, h = valueHeight))))
                if (focused) add(DisplayListScene.Op.LineOp(22f, maxOf(30.0, baseline - expectedSize).toFloat(),
                    22f, minOf(30 + height, baseline + 2).toFloat(), focusedColor, 1f))
                add(DisplayListScene.Op.TextInputOp(input))
            }
            return DisplayListScene(320f, 480f, background, ops, emptyList(), semantics = SceneSemantics(listOf(field)))
        }
        fun continues(before: DisplayListScene, after: DisplayListScene) =
            after.isOwnerlessFocusResponseTo(before, before.semantics!!.nodes.single())
        fun rejects(reason: String, pair: (Boolean) -> DisplayListScene) =
            assertFalse(reason, continues(pair(false), pair(true)))

        assertTrue("visible value is the control", continues(scene(false), scene(true)))
        assertTrue("mixed whitespace with real text can witness",
            continues(scene(false, value = " A "), scene(true, value = " A ")))
        for (blank in listOf(" ", "\u00a0", "\u200b", "\u00a0\u200d\ufeff", "\ufe0f", "\u2800")) {
            for (asPlaceholder in listOf(false, true)) {
                rejects("blank window $blank cannot witness, placeholder=$asPlaceholder") {
                    scene(it, value = blank, asPlaceholder = asPlaceholder)
                }
            }
        }
        rejects("only the emitted window counts, even if the full value contains ink") {
            scene(it, value = "   A", window = "   ")
        }
        for (color in listOf("#001b243b", "#00000000", "transparent", "#80FFFFFF", "#ff101014")) {
            rejects("invisible or non-palette foreground $color cannot witness") { scene(it, color = color) }
        }
        // Deliberately within textAt's float tolerance. Each op used to
        // be recognized as canonical even though Android paints no ink.
        rejects("zero-height clip") { scene(it, height = 4.0005, valueHeight = 0f) }
        rejects("zero-width clip") { scene(it, width = 24.0005, height = 0.0015, value = "G", valueWidth = 0f) }
        rejects("zero-size text") { scene(it, height = 0.002, size = 0f) }
    }

    @Test
    fun missingOwnerCannotProveContinuityEvenWithTheSameNamedButton() {
        val state = SemanticsBridgeState()
        val action = node("go", role = "button", label = "Go", pressTapId = 0)
        state.onSceneCommitted(SceneSemantics(listOf(action)))
        val stale = state.virtualIdFor(action.id)!!
        state.onSceneCommitted(SceneSemantics(listOf(action.copy())))
        assertNull(state.nodeByVirtualId(stale))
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
        val action = node("a", role = "button", pressTapId = 0)
        state.onSceneCommitted(SceneSemantics(listOf(action), ownerId = "A#1"))
        val idA = state.virtualIdFor("a")!!
        assertTrue(state.setAccessibilityFocus(idA))
        assertEquals(idA, state.focusedVirtualId())
        // Same explicit id and owner on the next commit: focus persists.
        state.onSceneCommitted(SceneSemantics(listOf(action.copy()), ownerId = "A#1"))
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
