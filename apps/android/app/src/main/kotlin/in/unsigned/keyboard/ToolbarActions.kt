package `in`.unsigned.keyboard

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

/** Actions the toolbar above the keys can show. Unavailable ones are slots for later features. */
enum class ToolbarAction(
    val id: String,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    val pinnedByDefault: Boolean,
    val available: Boolean = true
) {
    EMOJI("emoji", R.string.panel_emoji, R.drawable.ic_kb_emoji, true),
    CLIPBOARD("clipboard", R.string.panel_clipboard, R.drawable.ic_kb_clipboard, true),
    EDIT("edit", R.string.panel_edit, R.drawable.ic_kb_edit, true),
    SETTINGS("settings", R.string.toolbar_settings, R.drawable.ic_kb_settings, true),
    INCOGNITO("incognito", R.string.toolbar_incognito, R.drawable.ic_kb_incognito, true),
    UNDO("undo", R.string.edit_undo, R.drawable.ic_kb_undo, false),
    REDO("redo", R.string.edit_redo, R.drawable.ic_kb_redo, false),
    VOICE("voice", R.string.toolbar_voice, R.drawable.ic_kb_mic, true),
    SIGN("sign", R.string.toolbar_sign, R.drawable.ic_kb_sign, false),
    TRANSLATE("translate", R.string.toolbar_translate, R.drawable.ic_kb_translate, true);

    companion object {
        fun byId(id: String): ToolbarAction? = entries.firstOrNull { it.id == id }
    }
}

data class ToolbarEntry(val action: ToolbarAction, val pinned: Boolean)

internal const val PREF_TOOLBAR_ACTIONS = "toolbar_actions"

/** The saved order and pins ("id:1,id:0"), with new actions appended in their default state. */
internal object ToolbarActions {
    fun parse(saved: String?): List<ToolbarEntry> {
        val entries = mutableListOf<ToolbarEntry>()
        saved.orEmpty().split(',').forEach { item ->
            val action = ToolbarAction.byId(item.substringBefore(':')) ?: return@forEach
            if (!action.available || entries.any { it.action == action }) return@forEach
            entries += ToolbarEntry(action, item.substringAfter(':', "") == "1")
        }
        ToolbarAction.entries.filter { it.available && entries.none { e -> e.action == it } }
            .forEach { entries += ToolbarEntry(it, it.pinnedByDefault) }
        return entries
    }

    fun serialize(entries: List<ToolbarEntry>): String =
        entries.joinToString(",") { "${it.action.id}:${if (it.pinned) 1 else 0}" }

    fun pinned(saved: String?): List<ToolbarAction> = parse(saved).filter { it.pinned }.map { it.action }

    fun move(entries: List<ToolbarEntry>, from: Int, to: Int): List<ToolbarEntry> {
        if (from !in entries.indices || to !in entries.indices) return entries
        return entries.toMutableList().apply { add(to, removeAt(from)) }
    }
}
