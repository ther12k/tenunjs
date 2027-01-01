package id.my.tenun.embedder

import org.json.JSONObject

/**
 * Parsed display-list scene: the prototype contract used by the gallery
 * device bundle (embedders/android/tools/gallery-bundle). A scene is a flat
 * list of paint operations in design units plus tap hit regions whose
 * payloads index back into the JS callback table:
 *
 *   { "tenun": "display-list", "version": 1, "designWidth": 720,
 *     "contentHeight": 1800, "background": "#101014",
 *     "ops":  [ {op:"rect"|"outline"|"text", ...} ],
 *     "taps": [ {x,y,w,h, action:"tap", payload:{id:N}} ] }
 *
 * Compatibility contract (fail-closed): a scene whose `version` exceeds
 * [SUPPORTED_SCENE_VERSION], or that contains an unknown op kind, is a
 * contract violation and throws [SceneContractException] — the host keeps
 * its last committed scene instead of rendering a partial interface.
 * Unknown FIELDS are additive within a version (e.g. the anchored-overlay
 * metadata) and default off; a bundle using them needs a host from the
 * same tree, which is why the OTA boundary is JS application bundles only
 * (no DEX/JAR/native library updates; an APK update ships host changes).
 *
 * This is embedder-prototype glue, not the TN-034/TN-035 widget host
 * contract. Parsing returns null for anything that is not a display-list
 * scene, so the legacy notes-application path stays authoritative for
 * scenes that carry a "root" tree (TN-132 acceptance depends on it).
 */

/** A display-list scene this host cannot render whole: reject, never partially render. */
class SceneContractException(message: String) : Exception(message)

/** TN-169: a host-evaluated route transition request carried by one commit. */
data class SceneTransition(
    val kind: String,
    val durationMs: Long,
    val direction: String
)

/**
 * TN-179/ADR-0025: the accessibility semantics projection riding an
 * atomic scene commit. One node per semantically meaningful widget;
 * actions reference the SAME tap-run table touch uses (tapId → the
 * ordinary "tap"/"long-press" dispatch).
 */
data class SceneSemantics(
    val nodes: List<Node>,
    val ownerId: String? = null
) {
    data class Node(
        val id: String,
        val role: String,
        val label: String?,
        val value: String?,
        val hint: String?,
        val focused: Boolean,
        val readOnly: Boolean,
        val disabled: Boolean,
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        /** Action "press"/"focus" tap id (buttons, fields), if any. */
        val pressTapId: Int?,
        /** Action "long-press" tap id, if any. */
        val longPressTapId: Int?,
        /** Non-null when the node lives in this scroll region's CONTENT space. */
        val scroll: String?,
        val liveRegion: Boolean,
        /** Whether the effective press binding was declared as a field focus action. */
        val pressIsFocus: Boolean = false
    ) {
        internal fun canStartOwnerlessTextEdit(): Boolean =
            role == "textfield" && !readOnly && !disabled && !focused &&
                pressTapId != null && pressIsFocus && !id.startsWith("sem@")
    }
}

data class DisplayListScene(
    val designWidth: Float,
    val contentHeight: Float,
    val background: String,
    val ops: List<Op>,
    val taps: List<Tap>,
    /** TN-169: optional host-evaluated route transition; null on ordinary commits. */
    val transition: SceneTransition? = null,
    /** TN-179: optional semantics projection; null on pre-TN-179 scenes. */
    val semantics: SceneSemantics? = null,
    /**
     * P1-01: candidate generation stamped by the JS handoff; null on
     * legacy scenes (unversioned dispatch, no acceptance ack).
     */
    val sceneGen: Long? = null
) {
    /** Absolute scene-space clipping, currently emitted for editor text only. */
    data class Clip(val x: Float, val y: Float, val w: Float, val h: Float)

    /** A filled or stroked rounded rectangle, with optional elevation. */
    data class Rect(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        val radius: Float,
        val color: String,
        val stroked: Boolean,
        val strokeWidth: Float,
        /** Gradient second stop; null means flat [color]. */
        val colorTo: String?,
        /** Elevation 0..24; 0 means no shadow. */
        val shadow: Float,
        /** Viewport-fixed operation metadata. */
        val fixed: Boolean = false,
        val anchor: String? = null,
        val anchorSize: Float? = null
    )

    /** A single line of text; [y] is the baseline. */
    data class Text(
        val x: Float,
        val y: Float,
        val text: String,
        val size: Float,
        val weight: Int,
        val color: String,
        val width: Float? = null,
        val align: String? = null,
        /** Viewport-fixed operation metadata. */
        val fixed: Boolean = false,
        val anchor: String? = null,
        val anchorSize: Float? = null,
        val clip: Clip? = null
    )

    sealed class Op {
        data class RectOp(val rect: Rect) : Op()
        data class TextOp(val text: Text) : Op()
        /** Required input-session metadata; visible content is separate paint ops. */
        data class TextInputOp(val input: TextInputDescriptor) : Op()
        data class CircleOp(
            val cx: Float,
            val cy: Float,
            val r: Float,
            val color: String,
            val fixed: Boolean = false,
            val anchor: String? = null,
            val anchorSize: Float? = null
        ) : Op()
        data class RingOp(
            val cx: Float,
            val cy: Float,
            val r: Float,
            val strokeWidth: Float,
            val color: String,
            /** 0..1 swept from 12 o'clock clockwise. */
            val progress: Float,
            val track: String?,
            val fixed: Boolean = false,
            val anchor: String? = null,
            val anchorSize: Float? = null
        ) : Op()
        data class LineOp(
            val x1: Float,
            val y1: Float,
            val x2: Float,
            val y2: Float,
            val color: String,
            val strokeWidth: Float,
            val fixed: Boolean = false,
            val anchor: String? = null,
            val anchorSize: Float? = null
        ) : Op()

        /**
         * TN-161 independent scroll region: a bounded viewport box whose
         * content laid out under an unbounded main axis. Children are in
         * the region's CONTENT space; the host scrolls by paint offset only.
         */
        data class ScrollRegionOp(
            val id: String,
            val x: Float,
            val y: Float,
            val w: Float,
            val h: Float,
            val contentHeight: Float,
            val ops: List<Op>
        ) : Op()
    }

    /**
     * TN-165: the focused, editable text-input descriptor — at the scene
     * root OR nested inside a scroll region's content ops (a TextField
     * inside a ScrollView). Root ops and nested content are walked in
     * paint order; the parser already rejects a second focused
     * descriptor anywhere in the scene, so this is discovery, not
     * arbitration. Read-only fields never adopt an editor session.
     */
    fun focusedEditableInput(): Op.TextInputOp? {
        for (op in ops) {
            when (op) {
                is Op.TextInputOp -> if (op.input.focused && !op.input.readOnly) return op
                is Op.ScrollRegionOp -> op.ops.mapNotNull { nested ->
                    if (nested is Op.TextInputOp && nested.input.focused && !nested.input.readOnly) nested else null
                }.firstOrNull()?.let { return it }
                else -> Unit
            }
        }
        return null
    }

    internal fun canStartOwnerlessTextEdit(target: SceneSemantics.Node): Boolean =
        semantics?.ownerId == null && target.canStartOwnerlessTextEdit() &&
            editableInput(target)?.let { !it.focused } == true

    private fun editableInput(target: SceneSemantics.Node): TextInputDescriptor? {
        val fieldOps = if (target.scroll == null) ops else ops.filterIsInstance<Op.ScrollRegionOp>()
            .singleOrNull { it.id == target.scroll }?.ops ?: return null
        return fieldOps.filterIsInstance<Op.TextInputOp>()
            .firstOrNull { it.input.id == target.id }?.input?.takeUnless { it.readOnly }
    }

    /**
     * Ownerless ACTION_SET_TEXT may finish the declared focus tap it just
     * dispatched, not look up a replacement target by ID alone. Require
     * a focus-only response in the same layout and action table.
     */
    internal fun isOwnerlessFocusResponseTo(previous: DisplayListScene, target: SceneSemantics.Node): Boolean {
        val before = previous.semantics ?: return false
        val after = semantics ?: return false
        if (transition != null || after.ownerId != null || !previous.canStartOwnerlessTextEdit(target) ||
            before.nodes.none { it === target } || (sceneGen == null) != (previous.sceneGen == null) ||
            designWidth != previous.designWidth || contentHeight != previous.contentHeight ||
            background != previous.background || taps != previous.taps
        ) return false

        val oldInput = previous.editableInput(target) ?: return false
        val newInput = focusedEditableInput()?.input ?: return false
        val oldFocus = previous.focusedEditableInput()?.input
        if (newInput.id != oldInput.id || newInput.revision != 0L ||
            newInput.sessionId == oldFocus?.sessionId ||
            newInput.copy(focused = false, sessionId = oldInput.sessionId, selection = oldInput.selection) != oldInput
        ) return false
        // The complete semantic tree (including neighboring labels) must
        // stay put. So must paint-only context, such as a record heading
        // and the viewport that translates and clips the field.
        if (after.nodes != before.nodes.map {
            when {
                it === target -> it.copy(focused = true)
                it.role == "textfield" && it.id == oldFocus?.id -> it.copy(focused = false)
                else -> it
            }
        }) return false
        val focusIds = setOfNotNull(target.id, oldFocus?.id)
        return focusPaintContext(ops, focusIds) == focusPaintContext(previous.ops, focusIds)
    }

    /** Keep the ordered paint tree, including the full geometry of each viewport. */
    private fun focusPaintContext(ops: List<Op>, focusIds: Set<String>): List<Op> {
        val result = mutableListOf<Op>()
        for (op in ops) {
            result.add(when (op) {
                is Op.ScrollRegionOp -> op.copy(ops = focusPaintContext(op.ops, focusIds))
                is Op.TextInputOp -> if (op.input.id !in focusIds) op else {
                    result.normalizeEditorChrome(op.input)
                    Op.TextInputOp(op.input.copy(focused = false, sessionId = 0, revision = 0,
                        selection = TextInputSelection(0, 0), composing = null))
                }
                else -> op
            })
        }
        return result
    }

    /**
     * Wire v1 has no per-op owner. Recognize only the contiguous
     * fill → outline → label? → value? → caret? → descriptor run emitted
     * by placeTextField, in the descriptor's own paint list. Matching the
     * field's bounds alone does not make a decoration editor chrome.
     * Selection/composition paint or unrecognized runs stay exact.
     */
    private fun MutableList<Op>.normalizeEditorChrome(field: TextInputDescriptor) {
        if (field.composing != null || (field.focused && field.selection.base != field.selection.extent)) return
        val inset = minOf(12.0, field.w / 2)
        val verticalInset = minOf(2.0, field.h / 2)
        val innerWidth = field.w - 2 * inset
        val valueSize = minOf(17.0, field.h / 3)
        val baseline = field.y + minOf(field.h, if (field.label.isNotEmpty()) field.h * 0.72 else field.h / 2 + valueSize * 0.36)
        val textX = field.x + inset
        val clip = Clip(textX.toFloat(), (field.y + verticalInset).toFloat(), innerWidth.toFloat(),
            (field.h - 2 * verticalInset).toFloat())
        val extent = field.selection.extent * valueSize * EDITOR_CHAR_WIDTH_FACTOR
        val offset = if (field.focused) maxOf(0.0, extent - innerWidth + 1) else 0.0
        var index = lastIndex
        fun textAt(weight: Int, size: Double, y: Double, window: EditorTextWindow): Text? {
            val text = (getOrNull(index) as? Op.TextOp)?.text ?: return null
            val bounds = text.clip ?: return null
            return text.takeIf {
                it.text == window.text && it.x.near((textX + window.x).toFloat()) && it.weight == weight &&
                    it.size.near(size.toFloat()) && it.y.near(y.toFloat()) && it.width == null && it.align == null &&
                    field.matchesAnchor(it.fixed, it.anchor, it.anchorSize) &&
                    bounds.x.near(clip.x) && bounds.y.near(clip.y) && bounds.w.near(clip.w) && bounds.h.near(clip.h)
            }
        }

        val caret = if (field.focused) {
            val line = getOrNull(index) as? Op.LineOp ?: return
            index--
            line
        } else null
        // Require the actual value/placeholder window before using its
        // foreground. Old descriptors cannot vouch for any placeholder:
        // leave unexpected paint exact rather than consuming its slot.
        val shown = field.text.ifEmpty { field.placeholder.orEmpty() }
        val valueWindow = editorTextWindow(shown, valueSize, innerWidth, if (field.text.isEmpty()) 0.0 else offset)
        val value = if (valueWindow.text.isNotEmpty() && field.h > 0) {
            (textAt(400, valueSize, baseline, valueWindow) ?: return).also { index-- }
        } else null
        val labelIndex = index
        val label = if (field.label.isNotEmpty() && innerWidth > 0 && field.h > 0) {
            val labelSize = minOf(12.0, valueSize)
            textAt(500, labelSize, field.y + minOf(field.h, 17.0),
                editorTextWindow(field.label, labelSize, innerWidth)) ?: return
        } else null
        if (label != null) index--
        val outline = (getOrNull(index) as? Op.RectOp)?.rect ?: return
        val fill = (getOrNull(index - 1) as? Op.RectOp)?.rect ?: return
        val radius = minOf(8.0, field.w / 2, field.h / 2).toFloat()
        if (!fill.isEditorBox(field, radius) || fill.stroked ||
            !outline.isEditorBox(field, radius) || !outline.stroked
        ) return
        // The resting outline has an independent palette role: neither the
        // fill nor the foreground can vouch for it. Without stable declared
        // roles, leave the whole run exact rather than dropping a border cue.
        val outlineColors = field.outlineColors ?: return
        val outlineColor = if (field.focused) outlineColors.focused else outlineColors.resting
        val focusWidth = if (field.focused) 2f else 1f
        if (outline.strokeWidth != focusWidth || outline.color != outlineColor) return
        if (label != null) {
            // A matching op can still draw no ink. In that case keep the
            // run exact instead of treating the resting label as chrome.
            val labelColor = if (field.focused) outlineColor else
                value?.takeIf { it.canWitnessEditorForeground(fill.color) }?.color
            if (label.color != labelColor) return
        }
        if (caret != null) {
            val x = (textX + (extent - offset).coerceIn(0.0, innerWidth)).toFloat()
            if (!field.matchesAnchor(caret.fixed, caret.anchor, caret.anchorSize) ||
                caret.strokeWidth != 1f || caret.color != outline.color ||
                !caret.x1.near(x) || caret.x1 != caret.x2 ||
                !caret.y1.near(maxOf(field.y, baseline - valueSize).toFloat()) ||
                !caret.y2.near(minOf(field.y + field.h, baseline + 2).toFloat())
            ) return
            removeAt(lastIndex)
        }
        // The fill and value paint are not focus-dependent; keep them exact.
        this[index] = Op.RectOp(outline.copy(color = "", strokeWidth = 0f))
        if (label != null) this[labelIndex] = Op.TextOp(label.copy(color = ""))
    }

    private fun Text.canWitnessEditorForeground(fillColor: String): Boolean {
        val bounds = clip ?: return false
        if (!size.isFinite() || size <= 0f || bounds.x + bounds.w <= bounds.x || bounds.y + bounds.h <= bounds.y) {
            return false
        }
        val foreground = color.editorArgb() ?: return false
        val fill = fillColor.editorArgb() ?: return false
        val backdrop = background.editorArgb() ?: return false
        if (foreground ushr 24 == 0) return false
        // Compare RGB, not spelling or alpha: blending the same RGB over
        // itself need not produce ink. This test errs on reacquisition.
        val rgb = foreground and RGB_MASK
        if (rgb == (fill and RGB_MASK) || rgb == (backdrop and RGB_MASK)) return false
        return text.codePoints().anyMatch { cp ->
            !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && !Character.isISOControl(cp) &&
                Character.getType(cp) != Character.FORMAT.toInt() &&
                // Default-ignorable marks/fillers not covered by FORMAT,
                // plus the blank braille cell. Test the window, not the descriptor.
                cp != 0x034f && cp !in 0x115f..0x1160 && cp !in 0x17b4..0x17b5 &&
                cp !in 0x180b..0x180f && cp != 0x2800 && cp != 0x3164 && cp != 0xffa0 &&
                cp !in 0xfe00..0xfe0f && cp !in 0xe0000..0xe0fff
        }
    }

    // Use the renderer's palette format (#RRGGBB or Android #AARRGGBB)
    // for witness proof. Other color spellings keep paint exact.
    private fun String.editorArgb(): Int? {
        if (!EDITOR_HEX_COLOR.matches(this)) return null
        val argb = substring(1).toLong(16).toInt()
        return if (length == 7) argb or (0xff shl 24) else argb
    }

    private data class EditorTextWindow(val text: String, val x: Double)

    /** Same arithmetic and iteration order as fieldTextWindow in display-list.ts. */
    private fun editorTextWindow(text: String, size: Double, width: Double, offset: Double = 0.0): EditorTextWindow {
        var cursor = 0.0
        var x = 0.0
        val visible = StringBuilder()
        var i = 0
        while (i < text.length) {
            // JS iterates code points, but measures UTF-16 units.
            val units = Character.charCount(text.codePointAt(i))
            val advance = units * size * EDITOR_CHAR_WIDTH_FACTOR
            if (cursor >= offset && cursor + advance <= offset + width) {
                if (visible.isEmpty()) x = cursor - offset
                visible.append(text, i, i + units)
            }
            cursor += advance
            if (cursor > offset + width) break
            i += units
        }
        return EditorTextWindow(visible.toString(), x)
    }

    private fun Rect.isEditorBox(field: TextInputDescriptor, radius: Float): Boolean =
        x == field.x.toFloat() && y == field.y.toFloat() && w == field.w.toFloat() && h == field.h.toFloat() &&
            this.radius.near(radius) &&
            shadow == 0f && colorTo == null && field.matchesAnchor(fixed, anchor, anchorSize)

    private fun TextInputDescriptor.matchesAnchor(fixed: Boolean, anchor: String?, anchorSize: Float?): Boolean =
        this.fixed == fixed && this.anchor == anchor && this.anchorSize == anchorSize

    // Paint and descriptor coordinates were rounded separately from JS doubles.
    private fun Float.near(other: Float): Boolean = kotlin.math.abs(this - other) < 0.001f

    /** Hit region; [payloadJson] is sent back verbatim on dispatch. */
    data class Tap(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        val action: String,
        val payloadJson: String?,
        val fixed: Boolean = false,
        val anchor: String? = null,
        val anchorSize: Float? = null,
        /** TN-161: non-null when this region lives in that scroll region's CONTENT space. */
        val scroll: String? = null
    ) {
        fun contains(px: Float, py: Float, visibleHeight: Float, scrollY: Float): Boolean {
            val offset = if (!fixed || anchorSize == null) 0f else when (anchor) {
                "bottom" -> visibleHeight - anchorSize
                "center" -> (visibleHeight - anchorSize) / 2f
                else -> 0f
            }
            val targetY = if (fixed) y + offset else y - scrollY
            return px >= x && px <= x + w && py >= targetY && py <= targetY + h
        }
    }

    companion object {
        /** Scene `version` this host understands; higher versions are contract violations. */
        const val SUPPORTED_SCENE_VERSION = 1
        private const val EDITOR_CHAR_WIDTH_FACTOR = 0.56 // packages/widgets/src/display-list.ts
        private const val RGB_MASK = 0x00ff_ffff
        private val EDITOR_HEX_COLOR = Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")

        private fun textClip(op: JSONObject): Clip? {
            if (!op.has("clip")) return null
            val clip = op.opt("clip") as? JSONObject
                ?: throw SceneContractException("text clip must be an object")
            fun number(key: String, nonnegative: Boolean = false): Float {
                val value = (clip.opt(key) as? Number)?.toDouble()
                    ?: throw SceneContractException("text clip $key must be a number")
                val result = value.toFloat()
                if (!value.isFinite() || !result.isFinite() || (nonnegative && value < 0)) {
                    throw SceneContractException("text clip $key must be finite${if (nonnegative) " and nonnegative" else ""}")
                }
                return result
            }
            return Clip(number("x"), number("y"), number("w", true), number("h", true))
        }

        /**
         * TN-179: strict semantics parsing — once a scene DECLARES a
         * semantics block, a malformed node is a contract violation
         * (fail-visible, the ops rule); absent blocks (pre-TN-179 scenes)
         * parse to null and change nothing.
         */
        private fun parseSemantics(json: JSONObject?): SceneSemantics? {
            if (json == null) return null
            val version = json.optInt("semanticsVersion", 0)
            if (version != 1) {
                throw SceneContractException(
                    "scene semantics version $version exceeds host support (1); update the host APK"
                )
            }
            val ownerId = if (json.has("ownerId")) {
                val value = json.opt("ownerId")
                if (value !is String || value.isEmpty()) throw SceneContractException("invalid semantics ownerId")
                value
            } else null
            val nodesJson = json.optJSONArray("nodes")
                ?: throw SceneContractException("scene semantics is missing nodes")
            val nodes = ArrayList<SceneSemantics.Node>(nodesJson.length())
            val seenIds = HashSet<String>()
            for (i in 0 until nodesJson.length()) {
                val node = nodesJson.getJSONObject(i)
                val id = node.optString("id", "")
                if (id.isEmpty()) throw SceneContractException("semantic node ${i} is missing id")
                if (!seenIds.add(id)) {
                    throw SceneContractException("semantic node id \"$id\" appears more than once")
                }
                val role = node.optString("role", "")
                if (role.isEmpty()) throw SceneContractException("semantic node \"$id\" is missing role")
                var pressTapId: Int? = null
                var pressIsFocus = false
                var longPressTapId: Int? = null
                val actionsJson = node.optJSONArray("actions")
                if (actionsJson != null) {
                    for (a in 0 until actionsJson.length()) {
                        val action = actionsJson.getJSONObject(a)
                        val tapId = action.optInt("tapId", -1)
                        if (tapId < 0) {
                            throw SceneContractException("semantic node \"$id\" action is missing tapId")
                        }
                        when (val name = action.optString("name")) {
                            "press", "focus" -> {
                                pressTapId = tapId
                                pressIsFocus = name == "focus"
                            }
                            "long-press" -> longPressTapId = tapId
                            else -> throw SceneContractException(
                                "semantic node \"$id\" has unknown action \"${action.optString("name")}\""
                            )
                        }
                    }
                }
                val state = node.optJSONObject("state")
                val boundsJson = node.optJSONObject("bounds")
                    ?: throw SceneContractException("semantic node \"$id\" is missing bounds")
                fun geom(key: String): Float {
                    val v = boundsJson.optDouble(key, Double.NaN)
                    if (v.isNaN() || !v.isFinite()) {
                        throw SceneContractException("semantic node \"$id\" bounds.$key must be finite")
                    }
                    return v.toFloat()
                }
                nodes.add(
                    SceneSemantics.Node(
                        id = id,
                        role = role,
                        label = node.optString("label", "").ifEmpty { null },
                        value = node.optString("value", "").ifEmpty { null },
                        hint = node.optString("hint", "").ifEmpty { null },
                        focused = state?.optBoolean("focused", false) == true,
                        readOnly = state?.optBoolean("readOnly", false) == true,
                        disabled = state?.optBoolean("disabled", false) == true,
                        x = geom("x"), y = geom("y"), w = geom("w"), h = geom("h"),
                        pressTapId = pressTapId,
                        longPressTapId = longPressTapId,
                        scroll = if (node.has("scroll")) node.getString("scroll") else null,
                        liveRegion = node.optBoolean("liveRegion", false),
                        pressIsFocus = pressIsFocus
                    )
                )
            }
            return SceneSemantics(nodes, ownerId)
        }

        fun parse(sceneJson: String): DisplayListScene? {
            // TN-140: once the scene DECLARES itself a display list, every
            // structural failure is a contract violation (thrown) — never a
            // quiet null, which made the host exit display-list mode and
            // fall back to the legacy notes screen, hiding the break. Null
            // stays reserved for scenes that are not display lists at all.
            var isDisplayList = false
            return try {
                val root = JSONObject(sceneJson)
                isDisplayList = root.optString("tenun") == "display-list"
                if (!isDisplayList) {
                    if (root.has("sceneGen")) throw SceneContractException("generation-stamped scene is not a display list")
                    return null
                }
                if (!root.has("ops")) {
                    throw SceneContractException("display-list scene is missing ops")
                }
                val version = root.optInt("version", 1)
                if (version > SUPPORTED_SCENE_VERSION) {
                    throw SceneContractException(
                        "scene version $version exceeds host support ($SUPPORTED_SCENE_VERSION); update the host APK"
                    )
                }
                val opsJson = root.getJSONArray("ops")
                val textInputIds = HashSet<String>()
                val hasFocused = booleanArrayOf(false)
                val ops = parseOpsArray(opsJson, textInputIds, hasFocused, "ops")
                val tapsJson = root.optJSONArray("taps")
                val taps = ArrayList<Tap>(tapsJson?.length() ?: 0)
                if (tapsJson != null) {
                    for (i in 0 until tapsJson.length()) {
                        val tap = tapsJson.getJSONObject(i)
                        val payload = tap.optJSONObject("payload")
                        taps.add(
                            Tap(
                                x = tap.optDouble("x", 0.0).toFloat(),
                                y = tap.optDouble("y", 0.0).toFloat(),
                                w = tap.optDouble("w", 0.0).toFloat(),
                                h = tap.optDouble("h", 0.0).toFloat(),
                                action = tap.optString("action", "tap"),
                                payloadJson = payload?.toString(),
                                fixed = tap.optBoolean("fixed", false),
                                anchor = if (tap.has("anchor")) tap.getString("anchor") else null,
                                anchorSize = if (tap.has("anchorSize")) tap.optDouble("anchorSize").toFloat() else null,
                                scroll = if (tap.has("scroll")) tap.getString("scroll") else null
                            )
                        )
                    }
                }
                DisplayListScene(
                    designWidth = root.optDouble("designWidth", 720.0).toFloat(),
                    contentHeight = root.optDouble("contentHeight", 0.0).toFloat(),
                    background = root.optString("background", "#101014"),
                    ops = ops,
                    taps = taps,
                    transition = if (root.isNull("transition")) null else parseTransition(
                        root.optJSONObject("transition") ?: throw SceneContractException("scene.transition must be an object")
                    ),
                    semantics = parseSemantics(root.optJSONObject("semantics")),
                    sceneGen = parseSceneGen(root)
                )
            } catch (e: SceneContractException) {
                // Contract violations must surface to the host, not fall
                // into the not-a-display-list null path.
                throw e
            } catch (e: Exception) {
                if (isDisplayList) {
                    // TN-140: a scene that declared itself a display list
                    // but failed mid-parse is incompatibility, not legacy.
                    throw SceneContractException(
                        "malformed display-list scene: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
                null
            }
        }

        /**
         * P1-01: the optional candidate generation. Absent → null (legacy
         * scene); present-but-malformed → contract violation, so a scene
         * can never claim an identity the host cannot acknowledge.
         */
        private fun parseSceneGen(root: JSONObject): Long? {
            if (!root.has("sceneGen")) return null
            val value = root.opt("sceneGen") as? Number
                ?: throw SceneContractException("scene.sceneGen must be a positive safe integer")
            val gen = value.toLong()
            if (gen !in 1L..9_007_199_254_740_991L || value.toDouble() != gen.toDouble()) {
                throw SceneContractException("scene.sceneGen must be a positive safe integer")
            }
            return gen
        }

        /** Candidate generation declared by raw scene JSON, if parseable. */
        fun declaredSceneGen(sceneJson: String): Long? = try {
            parseSceneGen(JSONObject(sceneJson))
        } catch (e: Exception) {
            null
        }

        /**
         * TN-169: the optional host-evaluated route transition block.
         * Absent or null → no transition; a malformed declaration is a
         * contract violation, not an ungated scene replacement.
         */
        private fun parseTransition(block: JSONObject): SceneTransition {
            val kind = block.optString("kind")
            val direction = block.optString("direction")
            val durationMs = block.optDouble("durationMs", Double.NaN)
            if (kind != "slide" && kind != "fade") {
                throw SceneContractException("scene.transition has unknown kind \"$kind\"")
            }
            if (direction != "forward" && direction != "backward") {
                throw SceneContractException("scene.transition has unknown direction \"$direction\"")
            }
            if (durationMs.isNaN() || durationMs <= 0.0 || durationMs > 10_000.0) {
                throw SceneContractException("scene.transition durationMs must be a finite value in (0, 10000]")
            }
            return SceneTransition(kind, durationMs.toLong(), direction)
        }

        /**
         * Parses an ops array (scene root or a scroll region's children).
         * [textInputIds]/[hasFocused] accumulate across the WHOLE scene so
         * uniqueness and single-focus hold globally. Nested scroll regions
         * are a contract violation, not silently flattened.
         */
        private fun parseOpsArray(
            opsJson: org.json.JSONArray,
            textInputIds: MutableSet<String>,
            hasFocused: BooleanArray,
            at: String
        ): MutableList<Op> {
            val ops = ArrayList<Op>(opsJson.length())
            for (i in 0 until opsJson.length()) {
                val op = opsJson.getJSONObject(i)
                val where = "$at[$i]"
                when (op.optString("op")) {
                    "text-input" -> {
                        val input = TextInputDescriptor.parse(op)
                        if (!textInputIds.add(input.id)) {
                            throw SceneContractException("duplicate text-input id \"${input.id}\"")
                        }
                        if (input.focused && hasFocused[0]) {
                            throw SceneContractException("scene has more than one focused text-input")
                        }
                        hasFocused[0] = hasFocused[0] || input.focused
                        ops.add(Op.TextInputOp(input))
                    }
                    "rect", "outline", "gradient" -> ops.add(
                        Op.RectOp(
                            Rect(
                                x = op.optDouble("x", 0.0).toFloat(),
                                y = op.optDouble("y", 0.0).toFloat(),
                                w = op.optDouble("w", 0.0).toFloat(),
                                h = op.optDouble("h", 0.0).toFloat(),
                                radius = op.optDouble("r", 0.0).toFloat(),
                                color = op.optString("color", "#000000"),
                                stroked = op.optString("op") == "outline",
                                strokeWidth = op.optDouble("width", 3.0).toFloat(),
                                colorTo = if (op.has("colorTo")) op.getString("colorTo") else null,
                                shadow = op.optDouble("shadow", 0.0).toFloat(),
                                fixed = op.optBoolean("fixed", false),
                                anchor = if (op.has("anchor")) op.getString("anchor") else null,
                                anchorSize = if (op.has("anchorSize")) op.optDouble("anchorSize").toFloat() else null
                            )
                        )
                    )
                    "circle" -> ops.add(
                        Op.CircleOp(
                            cx = op.optDouble("cx", 0.0).toFloat(),
                            cy = op.optDouble("cy", 0.0).toFloat(),
                            r = op.optDouble("r", 0.0).toFloat(),
                            color = op.optString("color", "#000000"),
                            fixed = op.optBoolean("fixed", false),
                            anchor = if (op.has("anchor")) op.getString("anchor") else null,
                            anchorSize = if (op.has("anchorSize")) op.optDouble("anchorSize").toFloat() else null
                        )
                    )
                    "ring" -> ops.add(
                        Op.RingOp(
                            cx = op.optDouble("cx", 0.0).toFloat(),
                            cy = op.optDouble("cy", 0.0).toFloat(),
                            r = op.optDouble("r", 0.0).toFloat(),
                            strokeWidth = op.optDouble("width", 4.0).toFloat(),
                            color = op.optString("color", "#4C8DFF"),
                            progress = op.optDouble("progress", 0.0).toFloat(),
                            track = if (op.has("track")) op.getString("track") else null,
                            fixed = op.optBoolean("fixed", false),
                            anchor = if (op.has("anchor")) op.getString("anchor") else null,
                            anchorSize = if (op.has("anchorSize")) op.optDouble("anchorSize").toFloat() else null
                        )
                    )
                    "line" -> ops.add(
                        Op.LineOp(
                            x1 = op.optDouble("x1", 0.0).toFloat(),
                            y1 = op.optDouble("y1", 0.0).toFloat(),
                            x2 = op.optDouble("x2", 0.0).toFloat(),
                            y2 = op.optDouble("y2", 0.0).toFloat(),
                            color = op.optString("color", "#FFFFFF"),
                            strokeWidth = op.optDouble("width", 1.0).toFloat(),
                            fixed = op.optBoolean("fixed", false),
                            anchor = if (op.has("anchor")) op.getString("anchor") else null,
                            anchorSize = if (op.has("anchorSize")) op.optDouble("anchorSize").toFloat() else null
                        )
                    )
                    "text" -> ops.add(
                        Op.TextOp(
                            Text(
                                x = op.optDouble("x", 0.0).toFloat(),
                                y = op.optDouble("y", 0.0).toFloat(),
                                text = op.optString("text", ""),
                                size = op.optDouble("size", 16.0).toFloat(),
                                weight = op.optInt("weight", 400),
                                color = op.optString("color", "#FFFFFF"),
                                width = if (op.has("width")) op.optDouble("width").toFloat() else null,
                                align = if (op.has("align")) op.getString("align") else null,
                                fixed = op.optBoolean("fixed", false),
                                anchor = if (op.has("anchor")) op.getString("anchor") else null,
                                anchorSize = if (op.has("anchorSize")) op.optDouble("anchorSize").toFloat() else null,
                                clip = textClip(op)
                            )
                        )
                    )
                    "scroll-region" -> {
                        val id = op.optString("id", "")
                        if (id.isEmpty()) {
                            throw SceneContractException("scroll region at $where has no id")
                        }
                        if (at != "ops") {
                            throw SceneContractException("nested scroll regions are not supported (\"$id\" at $where)")
                        }
                        val children = op.optJSONArray("ops")
                            ?: throw SceneContractException("scroll region \"$id\" ops is not an array")
                        ops.add(
                            Op.ScrollRegionOp(
                                id = id,
                                x = op.optDouble("x", 0.0).toFloat(),
                                y = op.optDouble("y", 0.0).toFloat(),
                                w = op.optDouble("w", 0.0).toFloat(),
                                h = op.optDouble("h", 0.0).toFloat(),
                                contentHeight = op.optDouble("contentHeight", 0.0).toFloat(),
                                ops = parseOpsArray(children, textInputIds, hasFocused, "$where.scroll-region[$id]")
                            )
                        )
                    }
                    // Fail-closed: an op kind this host does not know
                    // means the bundle is newer than the host. Skipping
                    // it would render a partially functional interface,
                    // so the whole scene is rejected instead.
                    else -> throw SceneContractException(
                        "unknown op kind \"${op.optString("op")}\" at $where; update the host APK"
                    )
                }
            }
            return ops
        }
    }
}
