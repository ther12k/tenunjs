package id.my.tenun.embedder

import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * TN-180 (TN-091 slice 1): the Android accessibility bridge over
 * scene.semantics (ADR-0025).
 *
 * `SemanticsBridgeState` is deliberately ANDROID-FREE (pure Kotlin +
 * org.json): virtual-id allocation, commit diffing, focus bookkeeping,
 * and announcement decisions are JVM-unit-testable. The provider below
 * is the thin framework glue that maps state onto AccessibilityNodeInfo.
 *
 * Android sends a virtual id, not the commit that exposed it. Action
 * handles survive commits only for explicit IDs in the same owner scope.
 */
class SemanticsBridgeState {

    data class CommitDiff(
        /** Virtual ids whose label/value/state changed (content-changed events). */
        val changedVirtualIds: List<Int>,
        /** Live-region texts to announce (explicit and rate-limited: at most
         *  [MAX_ANNOUNCEMENTS_PER_COMMIT] per commit, most recent first). */
        val announcements: List<String>,
        /** True when the accessibility-focused node disappeared from this commit. */
        val focusCleared: Boolean,
        /** The host's ordered list of children changed. */
        val structureChanged: Boolean
    )

    private val virtualIds = HashMap<String, Int>()
    private var nextVirtualId = FIRST_VIRTUAL_ID.toLong()
    private var committed: SceneSemantics? = null
    private var focusedVirtualId: Int? = null
    private var current: Map<String, SceneSemantics.Node> = emptyMap()
    private var currentOrdered: List<SceneSemantics.Node> = emptyList()

    fun nodeByVirtualId(virtualViewId: Int): SceneSemantics.Node? {
        if (virtualViewId <= 0) return null
        return currentOrdered.firstOrNull { virtualIds[it.id] == virtualViewId }
    }

    fun virtualIdFor(semanticId: String): Int? = virtualIds[semanticId]

    fun virtualIdsInOrder(): List<Int> = currentOrdered.map { virtualIds.getValue(it.id) }

    fun focusedVirtualId(): Int? = focusedVirtualId

    /**
     * Owner of the committed semantics, or null for a previous-wire
     * (ownerless) scene — and when no semantics are committed at all.
     * Callers that hold a current node can tell the two apart: a live
     * node with a null owner is ownerless, so its actionable handle is
     * retired by every accepted replacement (see [wasRebound]).
     */
    fun committedOwnerId(): String? = committed?.ownerId

    /**
     * Whether [node]'s action handle can survive an accepted replacement
     * commit (the [wasRebound] contract): only a known owner with an
     * explicit, non-bounds-derived ID proves the control after a commit
     * is the control before it. Ownerless and `sem@…` handles retire on
     * every replacement, so a flow that must commit first (focusing a
     * field) cannot complete against the original handle.
     */
    fun hasProvableContinuity(node: SceneSemantics.Node): Boolean =
        committedOwnerId() != null && !node.id.startsWith("sem@")

    /** TalkBack focus request: only a currently-committed node is focusable. */
    fun setAccessibilityFocus(virtualViewId: Int?): Boolean {
        if (virtualViewId == null) {
            focusedVirtualId = null
            return true
        }
        if (nodeByVirtualId(virtualViewId) == null) return false
        focusedVirtualId = virtualViewId
        return true
    }

    /**
     * Advances the bridge to a newly applied commit. Virtual ids are
     * allocated in emission order and retired ids are never reused. Android
     * actions carry only a virtual id, not the scene that exposed it. A
     * detectably rebound control must get a new id; a text field's ordinary
     * value/focus updates must not invalidate its action handle. A route
     * change resets the whole tree, including legacy animated navigation
     * when the producer cannot supply an owner ID.
     */
    fun onSceneCommitted(semantics: SceneSemantics?, legacyNavigation: Boolean = false): CommitDiff {
        // SceneHolder preserves the projection object on exact acknowledged
        // replay; equal contents of newly applied scenes are not a replay.
        if (semantics === committed) return CommitDiff(emptyList(), emptyList(), false, false)
        val ownerId = semantics?.ownerId
        val ownerChanged = ownerId != committed?.ownerId || (ownerId == null && legacyNavigation)
        val previous = if (ownerChanged) emptyMap() else current
        val previousOrder = currentOrdered
        val previousFocus = focusedVirtualId
        committed = semantics
        if (semantics == null) {
            current = emptyMap()
            currentOrdered = emptyList()
            virtualIds.clear()
            val cleared = previousFocus != null
            focusedVirtualId = null
            return CommitDiff(emptyList(), emptyList(), cleared, previousOrder.isNotEmpty())
        }
        val ordered = semantics.nodes
        val reboundIds = ordered.filter { node ->
            previous[node.id]?.let { wasRebound(it, node, ownerId != null) } == true
        }.mapTo(HashSet()) { it.id }
        val byId = ordered.associateBy { it.id }
        if (ownerChanged) virtualIds.clear()
        for (id in reboundIds) virtualIds.remove(id)
        for (node in ordered) {
            // Fail closed rather than wrapping into Android's reserved IDs
            // or recycling a stale handle if the view ever exhausts IDs.
            if (node.id !in virtualIds && nextVirtualId <= Int.MAX_VALUE) {
                virtualIds[node.id] = (nextVirtualId++).toInt()
            }
        }
        for (id in previous.keys - byId.keys) virtualIds.remove(id)
        current = byId
        currentOrdered = ordered.filter { it.id in virtualIds }
        val structureChanged = (ownerChanged && previousOrder.isNotEmpty()) || reboundIds.isNotEmpty() ||
            previousOrder.size != currentOrdered.size ||
            currentOrdered.indices.any { currentOrdered[it].id != previousOrder[it].id }

        val changed = ArrayList<Int>()
        val announcements = ArrayList<String>()
        for (node in currentOrdered) {
            val before = previous[node.id] ?: continue // new nodes: no announcement churn
            if (before.label != node.label || before.value != node.value || before.hint != node.hint ||
                before.focused != node.focused || before.disabled != node.disabled ||
                before.readOnly != node.readOnly
            ) {
                val virtualId = virtualIds[node.id]!!
                if (node.liveRegion) {
                    val text = node.value ?: node.label
                    if (!text.isNullOrEmpty()) announcements.add(text)
                } else {
                    changed.add(virtualId)
                }
            }
        }
        val focusCleared = previousFocus != null && focusedVirtualId?.let { nodeByVirtualId(it) == null } == true
        if (focusCleared) focusedVirtualId = null
        if (announcements.size > MAX_ANNOUNCEMENTS_PER_COMMIT) {
            announcements.subList(0, announcements.size - MAX_ANNOUNCEMENTS_PER_COMMIT).clear()
        }
        return CommitDiff(changed, announcements, focusCleared, structureChanged)
    }

    private fun wasRebound(before: SceneSemantics.Node, after: SceneSemantics.Node, hasOwner: Boolean): Boolean {
        val actionable = before.role == "textfield" || after.role == "textfield" ||
            before.pressTapId != null || before.longPressTapId != null ||
            after.pressTapId != null || after.longPressTapId != null
        // A bounds-derived ID names a slot, not its occupant. A matching
        // label, tap index, or list position proves nothing about identity.
        // For explicit IDs compare action availability, not tap indices,
        // which can move as unrelated controls enter or leave the scene.
        return actionable && (!hasOwner || after.id.startsWith("sem@") || before.role != after.role ||
            before.label != after.label || before.hint != after.hint ||
            (before.pressTapId == null) != (after.pressTapId == null) ||
            (before.longPressTapId == null) != (after.longPressTapId == null) ||
            before.disabled != after.disabled || before.readOnly != after.readOnly)
    }

    companion object {
        /** Virtual ids start above the host view's own root id space. */
        const val FIRST_VIRTUAL_ID = 1
        /** Rate limit (accessibility-requirements.md:13): explicit and bounded. */
        const val MAX_ANNOUNCEMENTS_PER_COMMIT = 2
    }
}

/** What the provider needs from its host view — the same dispatch touch uses. */
interface AccessibilityHost {
    val hostView: View

    /** Dispatches a semantic action through the ORDINARY tap path. */
    fun dispatchSemanticAction(node: SceneSemantics.Node, action: String): Boolean

    /**
     * TN-186: replaces an editable field's text through the revisioned
     * TEXT_EDIT contract. When the field has no live edit session the
     * host focuses it first via its ORDINARY tap (accessibility
     * activation ≡ touch, ADR-0025 rule 3), then commits the full
     * replacement (selection collapses to the end, no composition).
     * Returns false when the field is read-only, not editable, or the
     * runtime rejects the edit — never a silent partial change.
     *
     * Ownerless (previous-wire) scenes — and bounds-derived node IDs —
     * are the exception to the one-shot flow: without a known owner and
     * an explicit ID the focus tap's commit retires
     * the node's handle and nothing on the wire can prove the field
     * that adopted the session is the one the service targeted, so the
     * host focuses and returns false WITHOUT applying the text. The
     * service reacquires the fresh (now focused) node and repeats
     * ACTION_SET_TEXT, which then rides the live session. This is a
     * focus-then-reacquire contract, not one-shot compatibility
     * (ADR-0025 rule 4).
     */
    fun setSemanticText(node: SceneSemantics.Node, text: String): Boolean

    /** View-local pixel bounds of the node (scroll offsets applied). */
    fun semanticBounds(node: SceneSemantics.Node): Rect

    /** Screen-space offset of the host view (boundsInScreen). */
    fun screenOffset(): Pair<Int, Int>

    fun sendVirtualViewEvent(virtualViewId: Int, eventType: Int)

    fun announce(text: String)
}

/**
 * The AccessibilityNodeProvider a screen reader drives: node population,
 * focus queries, and actions — where ACTION_CLICK dispatches the very
 * same "tap"/"long-press" a finger does (accessibility activation ≡
 * touch activation, ADR-0025 rule 3).
 */
class TenunAccessibilityProvider(
    private val host: AccessibilityHost,
    private val state: SemanticsBridgeState
) : AccessibilityNodeProvider() {

    private fun className(role: String): String = when (role) {
        "button" -> "android.widget.Button"
        "text", "header" -> "android.widget.TextView"
        "textfield" -> "android.widget.EditText"
        "alert" -> "android.widget.TextView"
        else -> "android.view.View"
    }

    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        val view = host.hostView
        if (virtualViewId == HOST_VIEW_ID) {
            // Android starts traversal at the real view, not a virtual id.
            val info = AccessibilityNodeInfo.obtain(view)
            view.onInitializeAccessibilityNodeInfo(info)
            for (id in state.virtualIdsInOrder()) info.addChild(view, id)
            return info
        }
        val node = state.nodeByVirtualId(virtualViewId) ?: return null
        val info = AccessibilityNodeInfo.obtain()
        info.setSource(view, virtualViewId)
        info.setParent(view)
        info.packageName = view.context.packageName
        info.className = className(node.role)
        info.isVisibleToUser = true
        info.isEnabled = !node.disabled
        node.label?.let { info.text = it }
        node.value?.let { info.text = it }
        node.hint?.let { info.hintText = it }
        info.contentDescription = node.label ?: node.hint
        info.isFocused = node.focused
        info.isAccessibilityFocused = state.focusedVirtualId() == virtualViewId
        info.isClickable = node.pressTapId != null
        info.isLongClickable = node.longPressTapId != null
        info.isEditable = node.role == "textfield" && !node.readOnly
        if (info.isEditable && (state.hasProvableContinuity(node) || node.focused)) {
            // TN-186: services (TalkBack voice entry, Voice Access, braille
            // displays) replace editable text through this action; the host
            // routes it through the revisioned TEXT_EDIT contract. An
            // UNFOCUSED field without provable continuity (ownerless or
            // bounds-derived ID) does not advertise it: the focus tap
            // would retire this handle before the text could apply, and
            // the wire cannot prove continuity across that commit.
            // ACTION_FOCUS (below) is the truthful first step there; the
            // reacquired focused node advertises ACTION_SET_TEXT.
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
        }
        if (node.liveRegion) info.liveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val local = host.semanticBounds(node)
        info.setBoundsInParent(Rect(local))
        val (sx, sy) = host.screenOffset()
        info.setBoundsInScreen(Rect(local.left + sx, local.top + sy, local.right + sx, local.bottom + sy))
        if (node.pressTapId != null) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            if (node.role == "textfield") {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS)
            }
        }
        if (node.longPressTapId != null) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
        }
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
        return info
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == HOST_VIEW_ID) return host.hostView.performAccessibilityAction(action, arguments)
        val node = state.nodeByVirtualId(virtualViewId) ?: return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_CLICK, AccessibilityNodeInfo.ACTION_FOCUS ->
                host.dispatchSemanticAction(node, "tap")
            AccessibilityNodeInfo.ACTION_LONG_CLICK ->
                host.dispatchSemanticAction(node, "long-press")
            AccessibilityNodeInfo.ACTION_SET_TEXT -> {
                val text = arguments
                    ?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                    ?.toString() ?: ""
                host.setSemanticText(node, text)
            }
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (state.setAccessibilityFocus(virtualViewId)) {
                    host.sendVirtualViewEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                    true
                } else false
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                state.setAccessibilityFocus(null)
                host.sendVirtualViewEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                true
            }
            else -> false
        }
    }

    override fun findFocus(focusType: Int): AccessibilityNodeInfo? {
        if (focusType == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) {
            return state.focusedVirtualId()?.let { createAccessibilityNodeInfo(it) }
        }
        return null
    }
}
