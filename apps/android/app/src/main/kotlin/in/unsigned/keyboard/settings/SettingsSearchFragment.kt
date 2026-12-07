package `in`.unsigned.keyboard.settings

import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import `in`.unsigned.keyboard.PREF_SECONDARY_LANGUAGE
import `in`.unsigned.keyboard.PREF_TOOLBAR_ACTIONS
import `in`.unsigned.keyboard.R
import `in`.unsigned.keyboard.SettingsActivity
import `in`.unsigned.keyboard.ToolbarActions
import `in`.unsigned.keyboard.packs.PackRepository

/** Monochrome settings search rebuilding live from XML preferences, installed packs, and toolbar actions. */
class SettingsSearchFragment : Fragment() {
    private var query = ""
    private var resultsHost: LinearLayout? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        query = savedInstanceState?.getString("query").orEmpty()
        val context = requireContext()
        val palette = SettingsPalette.of(context)
        val (scroll, content) = createSettingsScrollPage(context, palette)

        content.addView(
            createBackHeader(context, palette, getString(R.string.settings_search)) {
                requireActivity().onBackPressedDispatcher.onBackPressed()
            },
        )

        // Search pill matching Home screen
        val input = EditText(context).apply {
            setText(query)
            setSelection(query.length)
            hint = getString(R.string.ui_home_search_hint)
            contentDescription = getString(R.string.settings_search)
            setTextColor(palette.ink)
            setHintTextColor(palette.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = null
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (Build.VERSION.SDK_INT >= 26) imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    query = s?.toString().orEmpty()
                    render(palette)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        content.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            setPadding(context.dp(14), 0, context.dp(14), 0)
            background = roundedDrawable(palette.surfaceSubtle, context.dpF(24f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(48),
            ).apply { setMargins(context.dp(16), context.dp(16), context.dp(16), 0) }
            addView(createIconView(context, R.drawable.ic_ui_search, 20, palette.inkMuted))
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = context.dp(10)
            })
        })

        val host = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        resultsHost = host
        content.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        render(palette)
        input.requestFocus()
        return scroll
    }

    override fun onResume() {
        super.onResume()
        context?.let { render(SettingsPalette.of(it)) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("query", query)
        super.onSaveInstanceState(outState)
    }

    private fun pageForKey(key: String): String = when (key) {
        "input_method", "enabled_input_methods", "enable_keyboard" -> "languages"
        "keyboard_mode", "height_portrait", "height_landscape", "floating_width", "keyboard_themes", "theme",
        "number_row", "arrow_row", "emoji_key", "toolbar_actions_page" -> "look"
        "suggestions", "next_word_prediction", "emoji_suggestions", PREF_SECONDARY_LANGUAGE,
        "autocorrect", "auto_capitalization", "double_space_period", "autospace_punctuation",
        "smart_key_hit_bias", "swipe_typing", "swipe_trail", "swipe_sensitivity",
        "voice_page", "sign_page", "translate_page", "personal_dictionary", "blocked_words", "block_offensive_words" -> "typing"
        "vibration", "vibration_strength", "sound", "sound_volume", "key_preview", "digit_hints",
        "long_press_delay_steps", "gesture_delete", "space_cursor", "backspace_undoes_paste",
        "show_soft_keyboard_hardware", "hardware_shortcuts" -> "keys"
        "incognito_mode", "on_device_learning", "clipboard_history", "clipboard_recent_chip",
        "clipboard_erase", "registry_access" -> "privacy"
        "language_resources" -> "resources"
        "backup_restore", "third_party_notices", "version" -> "backup"
        else -> "home"
    }

    private fun entries(): List<SettingsSearchEntry> {
        val context = requireContext()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        PackRepository.ensureLoaded(context)
        val methods = PackRepository.typingMethods()
        val rows = mutableListOf<SettingsSearchEntry>()
        val xml = resources.getXml(R.xml.configure_preferences)
        xml.use {
            var event = xml.eventType
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (event == org.xmlpull.v1.XmlPullParser.START_TAG && xml.name !in setOf("PreferenceCategory", "PreferenceScreen")) {
                    val attrs = context.obtainStyledAttributes(android.util.Xml.asAttributeSet(xml), R.styleable.SearchPreference)
                    try {
                        val key = attrs.getString(R.styleable.SearchPreference_android_key)
                        if (key != null && key != "settings_search") {
                            val choices = when (key) {
                                "input_method", "enabled_input_methods", PREF_SECONDARY_LANGUAGE ->
                                    methods.joinToString(" ") { it.name + " " + it.language.orEmpty() }
                                else -> attrs.getTextArray(R.styleable.SearchPreference_android_entries)?.joinToString(" ").orEmpty()
                            }
                            rows += SettingsSearchEntry(
                                pageForKey(key),
                                key,
                                attrs.getString(R.styleable.SearchPreference_android_title).orEmpty(),
                                "${attrs.getString(R.styleable.SearchPreference_android_summary).orEmpty()} $choices ${prefs.all[key]?.toString().orEmpty()}",
                            )
                        }
                    } finally {
                        attrs.recycle()
                    }
                }
                event = xml.next()
            }
        }
        rows += SettingsSearchEntry("privacy", "registry_access", "Pack registry access", "Online downloads and update checks")
        for (pack in PackRepository.packs()) {
            val name = resourceDisplayName(context, pack)
            rows += SettingsSearchEntry("resources", "pack:${pack.id}", name, "${getString(R.string.settings_resources)} ${pack.id} ${pack.kind} ${pack.version}")
            if (pack.removable && !pack.removed) {
                rows += SettingsSearchEntry("resources", "pack_enabled:${pack.id}", getString(R.string.settings_resource_enabled, name), getString(R.string.settings_resources))
            }
        }
        for (entry in ToolbarActions.parse(prefs.getString(PREF_TOOLBAR_ACTIONS, null))) {
            rows += SettingsSearchEntry("toolbar", entry.action.id, getString(entry.action.label), getString(R.string.settings_toolbar_actions))
        }
        return rows
    }

    private fun render(palette: SettingsPalette) {
        if (!isAdded) return
        val host = resultsHost ?: return
        val activity = activity as? SettingsActivity
        val matches = SettingsSearch.match(entries(), query)
        host.removeAllViews()
        if (matches.isEmpty()) {
            host.addSettingsSection(palette, topMarginDp = 20) {
                noteRow(getString(if (query.isBlank()) R.string.settings_search_hint else R.string.settings_search_empty))
            }
            return
        }
        host.addSettingsSection(palette, title = "${matches.size} results", topMarginDp = 20) {
            for (entry in matches) {
                navRow(
                    label = entry.title,
                    desc = entry.summary.trim().take(120),
                ) { activity?.showSearchTarget(entry.page, entry.key) }
            }
        }
    }
}
