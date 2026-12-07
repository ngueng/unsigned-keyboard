package `in`.unsigned.keyboard

import `in`.unsigned.keyboard.layout.ComputedKey

/**
 * Explicit finite state machines for keyboard input, touch gestures, strip priority, and
 * IME overlay panels/bars (Track B). Pure Kotlin types so transitions are deterministic and
 * directly unit-testable.
 */

/** Shift / Caps-Lock state machine for letter layers. */
internal enum class ShiftState {
    OFF,
    AUTO_SHIFTED,
    MANUAL_SHIFTED,
    CAPS_LOCKED;

    val isShifted: Boolean get() = this != OFF
    val isCapsLock: Boolean get() = this == CAPS_LOCKED
    val isSingleShift: Boolean get() = this == AUTO_SHIFTED || this == MANUAL_SHIFTED

    /** User tapped the Shift key. */
    fun onShiftTap(): ShiftState = when (this) {
        CAPS_LOCKED -> OFF
        AUTO_SHIFTED -> OFF
        MANUAL_SHIFTED -> CAPS_LOCKED
        OFF -> MANUAL_SHIFTED
    }

    /** A letter or alternate character was committed; single-shot shifts clear, Caps Lock stays. */
    fun onTextCommitted(): ShiftState = when (this) {
        AUTO_SHIFTED, MANUAL_SHIFTED -> OFF
        OFF, CAPS_LOCKED -> this
    }

    /** Editor auto-caps hint; manual shift and Caps Lock always take precedence. */
    fun onAutoShift(on: Boolean): ShiftState = when (this) {
        CAPS_LOCKED, MANUAL_SHIFTED -> this
        AUTO_SHIFTED -> if (on) AUTO_SHIFTED else OFF
        OFF -> if (on) AUTO_SHIFTED else OFF
    }
}

/** Active keyboard layer (letters vs symbols) and current page within that layer. */
internal sealed interface LayerState {
    val pageId: String?
    val isSymbols: Boolean

    data class Letters(override val pageId: String? = null) : LayerState {
        override val isSymbols: Boolean = false
    }

    data class Symbols(override val pageId: String? = null) : LayerState {
        override val isSymbols: Boolean = true
    }

    fun toggleSymbols(): LayerState = if (isSymbols) Letters(null) else Symbols(null)
    fun withPage(target: String?): LayerState = when (this) {
        is Letters -> Letters(target)
        is Symbols -> Symbols(target)
    }
}

/** Exclusive touch/gesture interaction state for [UnsignedKeyboardView]. */
internal sealed interface TouchState {
    val activePointerId: Int
    val pressedKey: ComputedKey?

    data object Idle : TouchState {
        override val activePointerId: Int = -1
        override val pressedKey: ComputedKey? = null
    }

    data class KeyPressed(
        override val pressedKey: ComputedKey,
        override val activePointerId: Int,
        val downX: Float,
        val stroke: GestureStroke? = null,
        val deleteRepeats: Int = 0,
        val longPressConsumed: Boolean = false,
    ) : TouchState

    data class LongPressPopup(
        override val pressedKey: ComputedKey,
        override val activePointerId: Int,
    ) : TouchState

    data class DeleteSwiping(
        override val pressedKey: ComputedKey,
        override val activePointerId: Int,
        val downX: Float,
        val words: Int,
    ) : TouchState

    data class CursorSliding(
        override val pressedKey: ComputedKey,
        override val activePointerId: Int,
        val downX: Float,
        val steps: Int,
    ) : TouchState
}

/** Priority-ordered display state for the top candidate/toolbar/clipboard strip. */
internal sealed interface StripState {
    data object Hidden : StripState
    data object Suppressed : StripState
    data object InlineAutofill : StripState
    data object ToolbarExpanded : StripState
    data class ClipboardChip(val text: String) : StripState
    data object Incognito : StripState
    data class Candidates(val items: List<String>, val hardwareIndex: Int) : StripState

    companion object {
        fun resolve(
            suppressed: Boolean,
            inlineShown: Boolean,
            showStrip: Boolean,
            incognito: Boolean,
            toolbarExpanded: Boolean,
            hasToolbar: Boolean,
            clipChip: String?,
            candidates: List<String>,
            hardwareIndex: Int,
        ): StripState {
            if (suppressed) return Suppressed
            val visible = showStrip || incognito || inlineShown || hasToolbar
            if (!visible) return Hidden
            if (inlineShown) return InlineAutofill
            val showCandidates = !incognito && showStrip && candidates.isNotEmpty()
            if (hasToolbar && (!showCandidates || toolbarExpanded)) return ToolbarExpanded
            if (!showCandidates && clipChip != null && !incognito) return ClipboardChip(clipChip)
            if (incognito) return Incognito
            if (showCandidates) return Candidates(candidates, hardwareIndex)
            return Hidden
        }
    }
}

/** Exclusive overlay state for [UnsignedKeyboardService]: either raw keys, a full panel, or an inline bar. */
internal sealed interface OverlayState {
    enum class PanelKind { EMOJI, CLIPBOARD, EDIT, VOICE, SIGN }
    enum class BarKind { EMOJI_SEARCH, CLIPBOARD_SEARCH, TRANSLATE, WORD_STYLE, SELECTION_ACTION }

    data object Keyboard : OverlayState
    data class Panel(val kind: PanelKind) : OverlayState
    data class Bar(val kind: BarKind) : OverlayState

    val isPanel: Boolean get() = this is Panel
    val isBar: Boolean get() = this is Bar
    val isKeyboard: Boolean get() = this is Keyboard
}
