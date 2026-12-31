package id.my.tenun.embedder

import org.junit.Assert.*
import org.junit.Test

class TenunSurfaceViewTest {

    @Test
    fun testCompositionReplacementNotAppend() {
        val state = EditableFieldState()

        // 1. Initial empty
        assertEquals("", state.displayText)

        // 2. Composing "k"
        state.setComposing("k")
        assertEquals("k", state.displayText)

        // 3. Composing "ka" - replaces "k", does NOT append to "kka"
        state.setComposing("ka")
        assertEquals("ka", state.displayText)

        // 4. Commit "か" - replaces composing region
        state.commit("か")
        assertEquals("か", state.displayText)
        assertEquals("", state.composingText)
        assertEquals("か", state.committedText)

        // 5. Subsequent composing "na"
        state.setComposing("na")
        assertEquals("かna", state.displayText)

        // 6. Commit "な"
        state.commit("な")
        assertEquals("かな", state.displayText)
        assertEquals("", state.composingText)
    }

    @Test
    fun testDeleteSurroundingText() {
        val state = EditableFieldState()
        state.commit("Hello")
        state.setComposing(" World")
        assertEquals("Hello World", state.displayText)

        // Deletes from composing region first
        state.deleteSurrounding(3)
        assertEquals("Hello Wo", state.displayText)

        // Deletes all composing
        state.deleteSurrounding(10)
        assertEquals("Hello", state.displayText)

        // Deletes from committed text
        state.deleteSurrounding(2)
        assertEquals("Hel", state.displayText)
    }

    @Test
    fun testSyncFromScene() {
        // Mirrors TenunSurfaceView.syncFromScene semantics (kept in sync by
        // hand; the view itself cannot be instantiated on the JVM):
        //  - non-empty scene values do NOT overwrite local field text (the JS
        //    application is the state authority; the view renders its own
        //    editing state),
        //  - an EMPTY scene value against non-empty local text resets the
        //    field (the app clears state only in ADD_ENTRY),
        //  - listItems rebuild the entries list.
        val titleField = EditableFieldState()
        val detailsField = EditableFieldState()
        val entries = mutableListOf<String>()

        fun syncFromScene(sceneJson: String) {
            val root = org.json.JSONObject(sceneJson)
            val children = root.getJSONObject("root").getJSONArray("children")
            entries.clear()
            for (i in 0 until children.length()) {
                val node = children.getJSONObject(i)
                when (node.getString("type")) {
                    "input" -> {
                        val f = node.getString("field")
                        val v = node.getString("value")
                        if (f == "title" && v.isEmpty() && titleField.displayText.isNotEmpty()) titleField.reset()
                        if (f == "details" && v.isEmpty() && detailsField.displayText.isNotEmpty()) detailsField.reset()
                    }
                    "listItem" -> {
                        val t = node.getString("title")
                        val d = node.getString("details")
                        entries.add(if (d.isNotEmpty()) "$t - $d" else t)
                    }
                }
            }
        }

        // Scene echoing non-empty values while the user is typing: local
        // editing state must be preserved, not replaced.
        titleField.commit("Buy Milk")
        detailsField.commit("2 Gallons")
        syncFromScene(
            """
            {
              "root": {
                "id": 0,
                "type": "column",
                "children": [
                  { "id": 1, "type": "input", "field": "title", "value": "Buy Milk" },
                  { "id": 2, "type": "input", "field": "details", "value": "2 Gallons" },
                  { "id": 3, "type": "button", "text": "Add Entry", "action": "ADD_ENTRY" },
                  { "id": 100, "type": "listItem", "title": "First Item", "details": "Notes" }
                ]
              },
              "entryCount": 1
            }
            """.trimIndent()
        )
        assertEquals("Buy Milk", titleField.displayText)
        assertEquals("2 Gallons", detailsField.displayText)
        assertEquals(1, entries.size)
        assertEquals("First Item - Notes", entries[0])

        // Post-ADD_ENTRY scene on the FIRST add: both values empty, first
        // listItem present, local entries list still empty before this sync.
        // Regression for the first-add clearing defect: the reset must not
        // depend on the entries list already being non-empty.
        syncFromScene(
            """
            {
              "root": {
                "id": 0,
                "type": "column",
                "children": [
                  { "id": 1, "type": "input", "field": "title", "value": "" },
                  { "id": 2, "type": "input", "field": "details", "value": "" },
                  { "id": 3, "type": "button", "text": "Add Entry", "action": "ADD_ENTRY" },
                  { "id": 100, "type": "listItem", "title": "Buy Milk", "details": "2 Gallons" }
                ]
              },
              "entryCount": 1
            }
            """.trimIndent()
        )
        assertEquals("", titleField.displayText)
        assertEquals("", detailsField.displayText)
        assertEquals(1, entries.size)
        assertEquals("Buy Milk - 2 Gallons", entries[0])
    }

    @Test
    fun testScrollRegionChildPaintTransform_tn165() {
        // Mirrors TenunSurfaceView.paintDisplayListOp (kept in sync by hand;
        // the view itself cannot be instantiated on the JVM): after clipping
        // to the region's scene box, children paint translated by
        // (region.x, region.y - offset). Pre-TN-165 the origin was missing —
        // a region at (20,100) painted its first rows at scene (0,0),
        // outside its own clip: invisible content whose taps still hit.
        data class Region(val x: Float, val y: Float, val w: Float, val h: Float, val contentHeight: Float)
        data class Child(val x: Float, val y: Float, val w: Float, val h: Float)

        fun paintedRect(region: Region, child: Child, offset: Float, withOrigin: Boolean): Pair<Float, Float>? {
            val px = (if (withOrigin) region.x else 0f) + child.x
            val py = (if (withOrigin) region.y else 0f) + child.y - offset
            val visible = px < region.x + region.w && px + child.w > region.x &&
                py < region.y + region.h && py + child.h > region.y
            return if (visible) px to py else null
        }

        val region = Region(20f, 100f, 280f, 200f, 1000f)
        val firstRow = Child(0f, 0f, 280f, 64f)

        // The pre-TN-165 shape paints the first row at (0,0) — clipped away.
        assertNull(paintedRect(region, firstRow, offset = 0f, withOrigin = false))
        // With the origin, the first row starts AT the region box.
        assertEquals(20f to 100f, paintedRect(region, firstRow, offset = 0f, withOrigin = true))
        // Scrolling by 40 moves the same first row up by exactly the offset.
        assertEquals(20f to 60f, paintedRect(region, firstRow, offset = 40f, withOrigin = true))
    }

    @Test
    fun testEmojiTextRoundTrip() {
        val field = EditableFieldState()
        field.commit("Note 😀")
        assertEquals("Note 😀", field.displayText)

        field.setComposing(" with チーム 🎉")
        assertEquals("Note 😀 with チーム 🎉", field.displayText)

        field.commit("")
        assertEquals("Note 😀 with チーム 🎉", field.displayText)
    }

    @Test
    fun testFocusTransferCommitsPreviousFieldWithoutBleed() {
        val titleField = EditableFieldState()
        val detailsField = EditableFieldState()

        // 1. User types in title
        titleField.commit("Project")
        titleField.setComposing(" Alpha")
        titleField.commit("")
        assertEquals("Project Alpha", titleField.displayText)

        // 2. Focus transfers to details
        detailsField.commit("Review ")
        detailsField.setComposing("Documentation")
        detailsField.commit("")

        // 3. Verify no bleed across fields
        assertEquals("Project Alpha", titleField.displayText)
        assertEquals("Review Documentation", detailsField.displayText)
    }

    @Test
    fun testRejectedCandidateKeepsTheEntireCommittedScene() {
        // The targeted rejection regression: commit a valid scene A WITH hit
        // regions, then submit candidate B whose first op is valid but whose
        // LAST op violates the contract (and whose taps differ). Rejection
        // must leave A fully active — no partial B drawing, no B hit region.
        val holder = SceneHolder()

        val sceneA = """
        {
          "tenun": "display-list", "version": 1,
          "designWidth": 720, "contentHeight": 900, "background": "#101014",
          "ops": [ { "op": "text", "x": 40, "y": 60, "text": "Scene A", "size": 30, "weight": 700, "color": "#F2F2F7" } ],
          "taps": [ { "x": 0, "y": 0, "w": 720, "h": 96, "action": "tap", "payload": { "id": 7 } } ]
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(sceneA))
        assertEquals(1, holder.current!!.taps.size)

        val candidateB = """
        {
          "tenun": "display-list", "version": 1,
          "designWidth": 720, "contentHeight": 900, "background": "#101014",
          "ops": [
            { "op": "text", "x": 0, "y": 0, "text": "B first op is fine", "size": 17, "weight": 400, "color": "#FFFFFF" },
            { "op": "hologram", "x": 1 }
          ],
          "taps": [ { "x": 0, "y": 0, "w": 720, "h": 96, "action": "tap", "payload": { "id": 99 } } ]
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(candidateB))

        // A survives whole: its ops, its tap payload, and none of B's.
        val active = holder.current!!
        assertEquals(1, active.ops.size)
        assertEquals(1, active.taps.size)
        assertEquals("""{"id":7}""", active.taps[0].payloadJson)
        assertTrue(holder.hasRejection)
        assertTrue(holder.lastRejection!!.contains("hologram"))
    }

    @Test
    fun testFirstCommitRejectionIsExplicitNotTheNotesFallback() {
        // Initial launch with no previously committed scene: the rejection
        // must surface as the incompatible-bundle state (hasRejection with a
        // null scene), never as the legacy notes screen.
        val holder = SceneHolder()
        val invalid = """
        {
          "tenun": "display-list", "version": 2,
          "ops": [ { "op": "text", "x": 0, "y": 0, "text": "future", "size": 16, "weight": 400, "color": "#FFFFFF" } ]
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(invalid))
        assertNull(holder.current)
        assertTrue(holder.hasRejection)
        assertTrue(holder.lastRejection!!.contains("version 2"))
        // renderScene's policy: current==null && hasRejection -> incompatible
        // state screen; the notes screen only renders when hasRejection is
        // false and no display list was ever committed.
    }

    @Test
    fun testSceneGenerationSurvivesRejectedCandidate() {
        // P1-01: the retained scene keeps ITS generation after a rejected
        // candidate, so gesture tagging names the accepted bindings.
        val holder = SceneHolder()
        val sceneA = """
        {
          "tenun": "display-list", "version": 1, "sceneGen": 41,
          "designWidth": 720, "contentHeight": 900, "background": "#101014",
          "ops": [ { "op": "text", "x": 40, "y": 60, "text": "Scene A", "size": 30, "weight": 700, "color": "#F2F2F7" } ],
          "taps": [ { "x": 0, "y": 0, "w": 720, "h": 96, "action": "tap", "payload": { "id": 0 } } ]
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(sceneA))
        assertEquals(41L, holder.current!!.sceneGen)

        val candidateB = """
        {
          "tenun": "display-list", "version": 1, "sceneGen": 42,
          "designWidth": 720, "contentHeight": 900, "background": "#101014",
          "ops": [ { "op": "hologram", "x": 1 } ],
          "taps": [ { "x": 0, "y": 0, "w": 720, "h": 96, "action": "tap", "payload": { "id": 0 } } ]
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(candidateB))
        assertEquals(41L, holder.current!!.sceneGen)
        assertEquals(42L, DisplayListScene.declaredSceneGen(candidateB))
    }

    @Test
    fun testVersionedSceneKeepsItsSourceUntilReplacementAcknowledges() {
        val holder = SceneHolder()
        val a = Any()
        val b = Any()
        val scene = """{"tenun":"display-list","version":1,"sceneGen":1,"ops":[],"taps":[]}"""
        var acks = 0
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(scene, a) { acks++; it == 1L })
        assertTrue(holder.isOwnedBy(a))
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(scene, a) { acks++; false })
        assertEquals(1, acks) // exact recovery replay needs no duplicate ack
        assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(scene, b) { acks++; false })
        assertEquals(2, acks) // even identical bytes from B must be acknowledged by B
        assertTrue(holder.isOwnedBy(a))
        assertFalse(holder.isOwnedBy(b))
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(scene, b) { it == 1L })
        assertFalse(holder.isOwnedBy(a))
        assertTrue(holder.isOwnedBy(b))
    }

    @Test
    fun touchSceneSurvivesRejectionAndExactReplayButNotReplacement() {
        val holder = SceneHolder()
        val engine = Any()
        val a = """{"tenun":"display-list","sceneGen":1,"ops":[]}"""
        val b = """{"tenun":"display-list","sceneGen":2,"ops":[]}"""
        val c = """{"tenun":"display-list","sceneGen":3,"ops":[]}"""
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(a, engine))
        val down = holder.current!!
        assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(b, engine) { false })
        assertTrue(holder.ownsScene(engine, down))
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(a, engine) { error("replay must not ack") })
        assertTrue(holder.ownsScene(engine, down))
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(c, engine))
        assertFalse(holder.ownsScene(engine, down))
        assertFalse(holder.ownsScene(Any(), holder.current!!))
    }

    @Test
    fun painterRetirementRunsAfterAckButBeforePublishingOnlyAReplacement() {
        val retiredOwners = mutableListOf<Long?>()
        lateinit var holder: SceneHolder
        holder = SceneHolder { retiredOwners.add(holder.current?.sceneGen) }
        val engine = Any()
        fun scene(gen: Long) = """{"tenun":"display-list","sceneGen":$gen,"ops":[]}"""
        holder.apply(scene(1), engine)
        holder.apply(scene(1), engine) { error("replay must not ack") }
        holder.apply(scene(2), engine) { false }
        assertEquals(listOf<Long?>(null), retiredOwners)
        holder.apply(scene(3), engine) {
            assertEquals(listOf<Long?>(null), retiredOwners) // not retired during ack
            true
        }
        assertEquals(listOf(null, 1L), retiredOwners) // previous scene still current at retirement
        assertEquals(3L, holder.current!!.sceneGen)
    }

    @Test
    fun legacyTouchSceneUsesCommitIdentityEvenWhenUnstampedBytesMatch() {
        val holder = SceneHolder()
        val engine = Any()
        val scene = """{"tenun":"display-list","ops":[]}"""
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(scene, engine))
        val down = holder.current!!
        assertTrue(holder.ownsScene(engine, down))
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(scene, engine))
        assertEquals(down, holder.current) // structurally equal is not the same commitment
        assertFalse(holder.ownsScene(engine, down))
    }

    @Test
    fun testMalformedSceneGenerationRejectsWholeScene() {
        val holder = SceneHolder()
        for (bad in listOf("\"41\"", "null", "0", "-1", "1.5", "9007199254740992", "1e30")) {
            val scene = """
            {
              "tenun": "display-list", "version": 1, "sceneGen": $bad,
              "designWidth": 720, "contentHeight": 900, "background": "#101014",
              "ops": [], "taps": []
            }
            """.trimIndent()
            assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(scene))
            assertNull(holder.current)
        }
        // Absent generation stays a valid legacy scene.
        val legacy = """
        {
          "tenun": "display-list", "version": 1,
          "designWidth": 720, "contentHeight": 900, "background": "#101014",
          "ops": [], "taps": []
        }
        """.trimIndent()
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(legacy))
        assertNull(holder.current!!.sceneGen)
    }

    @Test
    fun generationStampedRootCannotSupersedeDisplayListAsLegacy() {
        val holder = SceneHolder()
        val a = """{"tenun":"display-list","sceneGen":1,"ops":[]}"""
        assertEquals(SceneHolder.Outcome.APPLIED, holder.apply(a))
        val retained = holder.current
        for (stamp in listOf("2", "null", "\"2\"")) {
            val b = """{"sceneGen":$stamp,"root":{"children":[]}}"""
            assertEquals(SceneHolder.Outcome.REJECTED, holder.apply(b))
            assertTrue(retained === holder.current)
        }
    }

    @Test
    fun testLegacyCandidatePreparesWholeSceneBeforeCommit() {
        // F-LEGACY-SCENE-ATOMICITY: preparation extracts every commit
        // effect up front — entries in order, last button label, and the
        // ADD_ENTRY field resets — without touching incumbent state.
        val candidate = LegacySceneCandidate.prepare(
            """
            { "root": { "children": [
              { "type": "input", "field": "title", "value": "" },
              { "type": "input", "field": "details", "value": "still typing" },
              { "type": "listItem", "title": "Buy Milk", "details": "2 Gallons" },
              { "type": "listItem", "title": "Solo", "details": "" },
              { "type": "button", "text": "Add" },
              { "type": "button", "text": "Add Entry" }
            ] } }
            """.trimIndent(),
            titleDisplayText = "Buy Milk",
            detailsDisplayText = "2 Gallons"
        )!!
        assertEquals(listOf("Buy Milk - 2 Gallons", "Solo"), candidate.entries)
        assertEquals("Add Entry", candidate.buttonLabel)
        assertTrue(candidate.resetTitle)
        assertFalse(candidate.resetDetails)

        // No button child retains the incumbent label; an empty scene
        // value against empty local text resets nothing.
        val bare = LegacySceneCandidate.prepare(
            """{ "root": { "children": [
              { "type": "input", "field": "title", "value": "" }
            ] } }""",
            titleDisplayText = "",
            detailsDisplayText = ""
        )!!
        assertEquals(emptyList<String>(), bare.entries)
        assertNull(bare.buttonLabel)
        assertFalse(bare.resetTitle)
        assertFalse(bare.resetDetails)
    }

    @Test
    fun testMalformedLegacyCandidatePreparesToNull() {
        // Every malformed shape must fail preparation (the view then
        // returns false with the incumbent intact), including a bad
        // child AFTER valid children that the old path had already
        // applied before throwing.
        val malformed = listOf(
            "not json",
            """{ "entryCount": 0 }""",
            """{ "root": { "children": {} } }""",
            """{ "root": { "children": [ "oops" ] } }""",
            """{ "root": { "children": [ 42 ] } }""",
            """{ "root": { "children": [ null ] } }""",
            """{ "root": { "children": [
              { "type": "listItem", "title": "Kept?", "details": "" },
              { "type": "button", "text": "Partial" },
              [ "nested", "array" ]
            ] } }"""
        )
        for (scene in malformed) {
            assertNull(
                "malformed legacy candidate must not prepare: $scene",
                LegacySceneCandidate.prepare(scene, "local title", "local details")
            )
        }
    }

    @Test
    fun testLegacyTreeStillRoutesToTheNotesPath() {
        // NOT_A_DISPLAY_LIST must stay distinguishable from REJECTED so the
        // legacy notes application keeps its authoritative path.
        val holder = SceneHolder()
        val legacy = """{ "root": { "id": 0, "type": "column", "children": [] }, "entryCount": 0 }"""
        assertEquals(SceneHolder.Outcome.NOT_A_DISPLAY_LIST, holder.apply(legacy))
        assertNull(holder.current)
        assertFalse(holder.hasRejection)
    }
}
