package `in`.unsigned.keyboard.settings

import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `in`.unsigned.keyboard.PREF_AUTOCORRECT
import `in`.unsigned.keyboard.PREF_AUTOSPACE
import `in`.unsigned.keyboard.PREF_AUTO_CAPS
import `in`.unsigned.keyboard.PREF_BLOCKED_WORDS
import `in`.unsigned.keyboard.PREF_BLOCK_OFFENSIVE
import `in`.unsigned.keyboard.PREF_DOUBLE_SPACE
import `in`.unsigned.keyboard.PREF_EMOJI_SUGGESTIONS
import `in`.unsigned.keyboard.PREF_NEXT_WORD
import `in`.unsigned.keyboard.PREF_SECONDARY_LANGUAGE
import `in`.unsigned.keyboard.PREF_SMART_HIT
import `in`.unsigned.keyboard.R
import `in`.unsigned.keyboard.SettingsActivity
import `in`.unsigned.keyboard.blockWords
import `in`.unsigned.keyboard.learnedWords
import `in`.unsigned.keyboard.packs.PackRepository

/** Typing screen matching design-reference.html Screen 4 ("Typing"), plus Voice & Translate links. */
class TypingSettingsFragment : Fragment(), RefreshableSettings {
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(requireContext())
    private var scrollView: ScrollView? = null
    private var rootContent: LinearLayout? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        val palette = SettingsPalette.of(context)
        val (scroll, content) = createSettingsScrollPage(context, palette)
        scrollView = scroll
        rootContent = content
        render()
        return scroll
    }

    override fun onResume() {
        super.onResume()
        render()
        scrollView?.let { scroll ->
            rootContent?.let { content -> scrollToSearchTag(scroll, content, arguments?.getString("search_key")) }
        }
    }

    override fun refresh() {
        if (isAdded) render()
    }

    private fun render() {
        val context = context ?: return
        val content = rootContent ?: return
        val palette = SettingsPalette.of(context)
        val activity = activity as? SettingsActivity

        PackRepository.ensureLoaded(context)
        val available = PackRepository.typingMethods()
        val enabled = LanguageSettings.enabled(available, prefs.getStringSet(LanguageSettings.PREF_ENABLED, null))
        val current = LanguageSettings.current(
            enabled,
            prefs.getString(LanguageSettings.PREF_CURRENT, null) ?: PackRepository.defaultInputMethod(),
        )
        val labels = LanguageDisplay.groupMethods(available, resources.configuration.locales[0])
            .flatMap { it.styles }.associate { it.method.id to it.fullLabel }
        val secondaryChoices = available.filter {
            it.language != current?.language && !it.direct && (it.transliterationId != null || it.dictionaryId != null)
        }
        val secondaryId = prefs.getString(PREF_SECONDARY_LANGUAGE, "").orEmpty()
        val secondaryValue = if (secondaryId.isEmpty()) "Off" else labels[secondaryId] ?: "Off"

        val wordSug = prefs.getBoolean("suggestions", true)
        val nextWord = prefs.getBoolean(PREF_NEXT_WORD, true)
        val emojiSug = prefs.getBoolean(PREF_EMOJI_SUGGESTIONS, true)
        val autoCorrect = prefs.getBoolean(PREF_AUTOCORRECT, true)
        val autoCap = prefs.getBoolean(PREF_AUTO_CAPS, true)
        val dblSpace = prefs.getBoolean(PREF_DOUBLE_SPACE, true)
        val autoSpace = prefs.getBoolean(PREF_AUTOSPACE, false)
        val smartHit = prefs.getBoolean(PREF_SMART_HIT, false)
        val swipe = prefs.getBoolean("swipe_typing", true)
        val trail = prefs.getBoolean("swipe_trail", true)
        val sensitivity = prefs.getInt("swipe_sensitivity", 100).coerceIn(50, 150)
        val offensive = prefs.getBoolean(PREF_BLOCK_OFFENSIVE, true)

        content.removeAllViews()
        content.addView(
            createBackHeader(
                context,
                palette,
                getString(R.string.ui_nav_typing),
                "What the keyboard suggests and fixes as you type.",
            ) { requireActivity().onBackPressedDispatcher.onBackPressed() },
        )

        // SUGGESTIONS
        content.addSettingsSection(palette, title = "Suggestions") {
            toggleRow(
                label = "Word suggestions",
                desc = "Words and spellings above the keys",
                checked = wordSug,
                tagKey = "suggestions",
            ) { next ->
                prefs.edit().putBoolean("suggestions", next).apply()
                render()
            }
            toggleRow(
                label = "Next-word suggestions",
                desc = "Guess the next word after a space",
                checked = nextWord,
                dimmed = !wordSug,
                tagKey = PREF_NEXT_WORD,
            ) { next -> prefs.edit().putBoolean(PREF_NEXT_WORD, next).apply() }
            toggleRow(
                label = "Emoji suggestions",
                desc = "Emoji that match the word you type",
                checked = emojiSug,
                tagKey = PREF_EMOJI_SUGGESTIONS,
            ) { next -> prefs.edit().putBoolean(PREF_EMOJI_SUGGESTIONS, next).apply() }
            navRow(
                label = "Second language",
                desc = "Mix in suggestions from another language",
                value = secondaryValue,
                tagKey = PREF_SECONDARY_LANGUAGE,
            ) {
                val ids = listOf("") + secondaryChoices.map { it.id }
                val names = (listOf(getString(R.string.pref_secondary_off)) + secondaryChoices.map { labels.getValue(it.id) }).toTypedArray()
                val checkedIdx = ids.indexOf(secondaryId).coerceAtLeast(0)
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.pref_secondary_language)
                    .setSingleChoiceItems(names, checkedIdx) { dialog, which ->
                        prefs.edit().putString(PREF_SECONDARY_LANGUAGE, ids[which]).apply()
                        dialog.dismiss()
                        render()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        // CORRECTIONS
        content.addSettingsSection(palette, title = "Corrections") {
            toggleRow(
                label = "Auto-correct",
                desc = "Fix likely typos when you press space",
                checked = autoCorrect,
                tagKey = PREF_AUTOCORRECT,
            ) { next -> prefs.edit().putBoolean(PREF_AUTOCORRECT, next).apply() }
            toggleRow(
                label = "Auto-capitalize",
                desc = "Start sentences with a capital, and “I” in English",
                checked = autoCap,
                tagKey = PREF_AUTO_CAPS,
            ) { next -> prefs.edit().putBoolean(PREF_AUTO_CAPS, next).apply() }
            toggleRow(
                label = "Double-space full stop",
                desc = "Two spaces type “. ” — or “। ” in Indic scripts",
                checked = dblSpace,
                tagKey = PREF_DOUBLE_SPACE,
            ) { next -> prefs.edit().putBoolean(PREF_DOUBLE_SPACE, next).apply() }
            toggleRow(
                label = "Space after punctuation",
                desc = "Adds a space after , . ? ! : ; when you start the next word",
                checked = autoSpace,
                tagKey = PREF_AUTOSPACE,
            ) { next -> prefs.edit().putBoolean(PREF_AUTOSPACE, next).apply() }
            toggleRow(
                label = "Smart letter taps",
                desc = "When you tap between two letters, the English dictionary picks one",
                checked = smartHit,
                tagKey = PREF_SMART_HIT,
            ) { next -> prefs.edit().putBoolean(PREF_SMART_HIT, next).apply() }
        }

        // SWIPE TYPING
        content.addSettingsSection(palette, title = "Swipe typing") {
            toggleRow(
                label = "Swipe to type",
                desc = "Slide across letters and lift. Works in English letters and phonetic styles, not in private fields.",
                checked = swipe,
                tagKey = "swipe_typing",
            ) { next ->
                prefs.edit().putBoolean("swipe_typing", next).apply()
                render()
            }
            toggleRow(
                label = "Show the trail",
                checked = trail,
                dimmed = !swipe,
                tagKey = "swipe_trail",
            ) { next -> prefs.edit().putBoolean("swipe_trail", next).apply() }
            sliderRow(
                label = "Sensitivity",
                min = 50,
                max = 150,
                step = 10,
                value = sensitivity,
                dimmed = !swipe,
                tagKey = "swipe_sensitivity",
            ) { next -> prefs.edit().putInt("swipe_sensitivity", next).apply() }
        }

        // VOICE & TRANSLATE (preserves Chunk 8 & 9 settings screens seamlessly)
        content.addSettingsSection(palette, title = "Voice & translate") {
            navRow(
                label = getString(R.string.toolbar_voice),
                desc = getString(R.string.settings_voice_summary),
                tagKey = "voice_page",
            ) { activity?.showVoice() }
            navRow(
                label = getString(R.string.toolbar_sign),
                desc = getString(R.string.settings_sign_summary),
                tagKey = "sign_page",
            ) { activity?.showSign() }
            navRow(
                label = getString(R.string.toolbar_translate),
                desc = getString(R.string.settings_translate_summary),
                tagKey = "translate_page",
            ) { activity?.showTranslate() }
        }

        // YOUR WORDS
        content.addSettingsSection(palette, title = "Your words") {
            navRow(
                label = "Personal dictionary",
                desc = "Words to suggest in English and phonetic styles",
                tagKey = "personal_dictionary",
            ) { activity?.showPersonalDictionary() }
            navRow(
                label = "Blocked words",
                desc = "Never suggested. You can still type them.",
                tagKey = PREF_BLOCKED_WORDS,
            ) { showBlockedWordsDialog() }
            toggleRow(
                label = "Hide offensive words",
                desc = "Keep them out of suggestions",
                checked = offensive,
                tagKey = PREF_BLOCK_OFFENSIVE,
            ) { next -> prefs.edit().putBoolean(PREF_BLOCK_OFFENSIVE, next).apply() }
        }
    }

    private fun showBlockedWordsDialog() {
        val context = requireContext()
        val input = EditText(context).apply {
            setText(prefs.getString(PREF_BLOCKED_WORDS, "").orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            minLines = 3
            hint = getString(R.string.pref_block_words_summary)
            filters = arrayOf(InputFilter.LengthFilter(8000))
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(12))
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.pref_block_words)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val submitted = input.text.toString()
                val blocked = blockWords(submitted)
                val store = context.learnedWords()
                runCatching { store.scopes().forEach { scope -> blocked.forEach { store.remove(scope, it) } } }
                prefs.edit().putString(PREF_BLOCKED_WORDS, submitted).apply()
            }
            .show()
    }
}
