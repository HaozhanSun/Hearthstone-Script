package club.xiaojiawei.hsscript.status

import javafx.scene.Node
import javafx.scene.Parent
import javafx.scene.control.Button
import javafx.scene.control.CheckBox
import javafx.scene.control.ComboBox
import javafx.scene.control.Hyperlink
import javafx.scene.control.Label
import javafx.scene.control.Labeled
import javafx.scene.control.RadioButton
import javafx.scene.control.TextField
import javafx.scene.control.ToggleButton

/**
 * Inventory of plugin-supplied controls: the Pane returned by
 * Plugin.graphicDescription(). Controls are enumerated depth-first with
 * a stable index for one enumeration; invoke re-enumerates and bounds /
 * type-checks the index, so a stale index can never fire a different
 * control type than the one listed.
 *
 * Safe-invoke classification:
 * - toggle (CheckBox/RadioButton/ToggleButton): reversible selected
 *   state; invoke sets an explicit value and reports the previous one,
 *   so the caller can restore the original.
 * - button-confirm (Button/Hyperlink): arbitrary plugin action; invoke
 *   requires the request confirm flag plus the idle fence.
 * - list-only: everything else (text fields, combo boxes, labels...).
 *   Their values are never read into the payload (a plugin text field
 *   could hold anything), only type/text/id metadata is listed.
 */
object BetaControlPluginControls {
    const val MAX_CONTROLS = 256

    data class ControlInfo(
        val index: Int,
        val path: String,
        val type: String,
        val text: String,
        val id: String,
        val disabled: Boolean,
        val selected: Boolean?,
        val invokeKind: String,
    )

    fun invokeKind(node: Node): String = when (node) {
        is CheckBox, is RadioButton, is ToggleButton -> "toggle"
        is Button, is Hyperlink -> "button-confirm"
        else -> "list-only"
    }

    /** Pure classification by control class name (unit-testable). */
    fun invokeKindForType(type: String): String = when (type) {
        "CheckBox", "RadioButton", "ToggleButton" -> "toggle"
        "Button", "Hyperlink" -> "button-confirm"
        else -> "list-only"
    }

    private fun textOf(node: Node): String = when (node) {
        is Labeled -> node.text.orEmpty()
        is TextField -> "" // never surface field contents
        is ComboBox<*> -> ""
        else -> ""
    }.take(128)

    private fun selectedOf(node: Node): Boolean? = when (node) {
        is CheckBox -> node.isSelected
        is RadioButton -> node.isSelected
        is ToggleButton -> node.isSelected
        else -> null
    }

    /** Depth-first enumeration; the root pane itself is index 0. */
    fun enumerate(root: Node): List<Pair<Node, ControlInfo>> {
        val out = mutableListOf<Pair<Node, ControlInfo>>()
        fun walk(node: Node, path: String) {
            if (out.size >= MAX_CONTROLS) return
            val index = out.size
            out += node to ControlInfo(
                index = index,
                path = path,
                type = node.javaClass.simpleName,
                text = textOf(node),
                id = node.id.orEmpty(),
                disabled = node.isDisable,
                selected = selectedOf(node),
                invokeKind = invokeKind(node),
            )
            if (node is Parent) {
                node.childrenUnmodifiable.forEachIndexed { childIndex, child ->
                    walk(child, "$path/$childIndex")
                }
            }
        }
        walk(root, "0")
        return out
    }

    /**
     * Invoke one enumerated control. Returns the previous selected state
     * for toggles (null for buttons), or throws IllegalArgumentException
     * with a rejection reason. Caller owns confirm + fence checks.
     */
    fun invoke(node: Node, value: Boolean?): Boolean? {
        if (node.isDisable) throw IllegalArgumentException("plugin-control-disabled")
        return when (node) {
            is CheckBox -> node.isSelected.also { node.isSelected = value ?: !it }
            is RadioButton -> node.isSelected.also { node.isSelected = value ?: !it }
            is ToggleButton -> node.isSelected.also { node.isSelected = value ?: !it }
            is Button -> {
                node.fire()
                null
            }
            is Hyperlink -> {
                node.fire()
                null
            }
            else -> throw IllegalArgumentException("plugin-control-not-invocable")
        }
    }

    /** Label is imported for type documentation; keep the reference. */
    @Suppress("unused")
    private val labelType = Label::class
}
