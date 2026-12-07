package `in`.unsigned.keyboard

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.view.View.MeasureSpec
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.preference.PreferenceManager
import `in`.unsigned.keyboard.layout.EditorLayouts
import `in`.unsigned.keyboard.layout.KeyboardLayout
import `in`.unsigned.keyboard.layout.LayoutInput
import `in`.unsigned.keyboard.layout.withDigits
import `in`.unsigned.keyboard.layout.withEmojiKey
import `in`.unsigned.keyboard.layout.withArrowRow
import `in`.unsigned.keyboard.panels.CLIP_CHIP_MS
import `in`.unsigned.keyboard.panels.ClipboardPanel
import `in`.unsigned.keyboard.panels.EditCommand
import `in`.unsigned.keyboard.panels.EditPanel
import `in`.unsigned.keyboard.panels.EmojiCatalog
import `in`.unsigned.keyboard.panels.EmojiHistory
import `in`.unsigned.keyboard.panels.KaomojiCatalog
import `in`.unsigned.keyboard.panels.KaomojiCategoryData
import `in`.unsigned.keyboard.panels.KaomojiSearch
import `in`.unsigned.keyboard.panels.MediaResultKind
import `in`.unsigned.keyboard.panels.MediaSearchFilter
import `in`.unsigned.keyboard.panels.MediaSearchResult
import `in`.unsigned.keyboard.panels.PREF_CLIPBOARD_CHIP
import `in`.unsigned.keyboard.panels.PREF_CLIPBOARD_HISTORY
import `in`.unsigned.keyboard.panels.SearchBar
import `in`.unsigned.keyboard.panels.SelectionActionBar
import `in`.unsigned.keyboard.panels.SelectionActionPolicy
import `in`.unsigned.keyboard.panels.SelectionSnapshot
import `in`.unsigned.keyboard.panels.UnifiedMediaSearch
import `in`.unsigned.keyboard.panels.WORDSTYLE_MAX_CHARS
import `in`.unsigned.keyboard.panels.WORDSTYLE_MIME_PNG
import `in`.unsigned.keyboard.panels.WordStyleBar
import `in`.unsigned.keyboard.panels.WordStylePolicy
import `in`.unsigned.keyboard.panels.WordStylePreset
import `in`.unsigned.keyboard.panels.WordStyleRenderer
import `in`.unsigned.keyboard.panels.clipAllowed
import `in`.unsigned.keyboard.panels.clipboardStore
import `in`.unsigned.keyboard.panels.isSensitive
import `in`.unsigned.keyboard.panels.plainText
import `in`.unsigned.keyboard.panels.MediaPanel
import `in`.unsigned.keyboard.panels.PanelUi
import `in`.unsigned.keyboard.packs.InputMethodInfo
import `in`.unsigned.keyboard.packs.PackRepository
import `in`.unsigned.keyboard.theme.AppTheme
import `in`.unsigned.keyboard.theme.KeyboardTheme
import `in`.unsigned.keyboard.panels.SignPanel
import `in`.unsigned.keyboard.panels.TranslateBar
import `in`.unsigned.keyboard.panels.VoicePanel
import `in`.unsigned.keyboard.sign.CAMERA_FACING_FRONT
import `in`.unsigned.keyboard.sign.PREF_SIGN_CAMERA_FACING
import `in`.unsigned.keyboard.sign.PREF_SIGN_CONFIDENCE
import `in`.unsigned.keyboard.sign.PREF_SIGN_COOLDOWN_MS
import `in`.unsigned.keyboard.sign.PREF_SIGN_HOLD_MS
import `in`.unsigned.keyboard.sign.PREF_SIGN_UPPERCASE
import `in`.unsigned.keyboard.sign.SIGN_PREF_PACK_DEFAULT
import `in`.unsigned.keyboard.sign.SignCommit
import `in`.unsigned.keyboard.sign.SignInput
import `in`.unsigned.keyboard.sign.SignModels
import `in`.unsigned.keyboard.sign.SignPermissionActivity
import `in`.unsigned.keyboard.sign.SignStep
import `in`.unsigned.keyboard.sign.SignTarget
import `in`.unsigned.keyboard.sign.signBlockedReason
import `in`.unsigned.keyboard.sign.signInsertion
import `in`.unsigned.keyboard.translate.LanguagePair
import `in`.unsigned.keyboard.translate.PREF_TRANSLATE_PAIR
import `in`.unsigned.keyboard.translate.TRANSLATE_MAX_CHARS
import `in`.unsigned.keyboard.translate.TranslateSession
import `in`.unsigned.keyboard.translate.TranslateTarget
import `in`.unsigned.keyboard.translate.previousTranslationLength
import `in`.unsigned.keyboard.translate.translateBlockedReason
import `in`.unsigned.keyboard.translate.translateDirectionLabel
import `in`.unsigned.keyboard.voice.DEFAULT_SILENCE_MS
import `in`.unsigned.keyboard.voice.PREF_VOICE_LANGUAGE
import `in`.unsigned.keyboard.voice.PREF_VOICE_SILENCE_MS
import `in`.unsigned.keyboard.voice.VoiceInput
import `in`.unsigned.keyboard.voice.VoiceModels
import `in`.unsigned.keyboard.voice.VoicePermissionActivity
import `in`.unsigned.keyboard.voice.VoiceTarget
import `in`.unsigned.keyboard.voice.voiceBlockedReason
import `in`.unsigned.keyboard.voice.voiceInsertion
import `in`.unsigned.keyboard.voice.voiceLanguage
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class UnsignedKeyboardService : InputMethodService() {

    private lateinit var keyboardView: UnsignedKeyboardView
    private lateinit var modeFrame: `in`.unsigned.keyboard.layout.KeyboardModeFrame
    private lateinit var panelFrame: FrameLayout
    private var mediaPanel: MediaPanel? = null
    private var clipboardPanel: ClipboardPanel? = null
    private var editPanel: EditPanel? = null
    private var voicePanel: VoicePanel? = null
    private var voice: VoiceInput? = null
    private var signPanel: SignPanel? = null
    private var signInput: SignInput? = null
    private var signTargetField: SignTarget? = null
    private var signState: SignInput.State = SignInput.State.Idle
    /** Changes whenever an input session starts or ends, so a late transcript can't land elsewhere. */
    private var inputGeneration = 0L
    private var overlayState: OverlayState = OverlayState.Keyboard
    private val imeIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ime-io").apply { isDaemon = true }
    }
    private val inlineAutofill by lazy { InlineAutofillUi(this) }

    private var inputMethod: InputMethodInfo? = null
    private var layout: KeyboardLayout? = null
    /** Characters the active transliteration takes; other keys are typed as they are. */
    private var alphabet: String = ""
    private val composing = StringBuilder()
    /** Candidates for the active composing word. */
    private var candidates: List<String> = emptyList()
    private var candidateSources: Map<String, InputMethodInfo> = emptyMap()
    private var secondaryMethod: InputMethodInfo? = null
    private var incognitoRequired = false
    private var fieldAllowsSuggestions = false
    private var editorLayout: KeyboardLayout? = null
    private var action: EditorKeyAction? = null
    private var capsMode = 0
    private var lastSpaceAt = 0L
    private var punctuationTyped = false
    private var selectionStart = -1
    private var selectionEnd = -1
    private var swipeAnchor = -1
    private var swipeLengths = IntArray(0)
    private var swipeSelected = 0
    private var slideCursor = -1
    private var displayedComposition = ""
    private var predictionSuffix: String? = null
    private var gestureSuffix: String? = null

    private val swipeEnabled get() = suggestionsEnabled && searchTarget == null &&
        prefs.getBoolean("swipe_typing", true) && layout?.input == LayoutInput.LATIN &&
        inputMethod?.dictionaryId != null

    private fun swipe(request: String) {
        if (!swipeEnabled) return
        val im = inputMethod ?: return
        val ic = currentInputConnection ?: return
        if (!ic.getSelectedText(0).isNullOrEmpty()) return
        val result = runCatching {
            val payload = JSONObject(request).put("block_offensive", prefs.getBoolean(PREF_BLOCK_OFFENSIVE, true))
            if (autoCaps && capsMode == 1 && payload.optString("case") == "title") payload.put("case", "upper")
            JSONObject(Engine.gesture(im.id, payload.toString()))
        }.getOrNull() ?: return
        val array = result.getJSONArray("candidates")
        val choices = (0 until array.length()).map { array.getJSONObject(it).getString("text") }.filterNot { blocked(im, it) }
        if (choices.isEmpty()) {
            keyboardView.announceForAccessibility(getString(R.string.swipe_no_match))
            return
        }
        val prior = gestureSuffix != null
        finishComposing()
        resetDirectContext()
        resetWordContext()
        pendingUndo = null
        lastSpaceAt = 0
        val before = ic.getTextBeforeCursor(64, 0)?.toString() ?: return
        val text = choices.first()
        val inserted = gestureSeparator(before, prior) + text
        if (ic.commitText(inserted, 1)) {
            // Do not learn a guessed word. An alternative is an editor-local suffix replacement.
            gestureSuffix = text
            setCandidates(choices)
            updateWordCursor(ic)
        }
    }

    private fun clearSwipe() { gestureSuffix = null }
    private var previousWord: String? = null
    private var expectedCursor = -1
    private var directWord = ""
    private var directContext = ""
    private var directCursor = -1
    private var searchDirectContext = ""

    private fun resetDirectContext() {
        directContext = ""
        directCursor = -1
        searchDirectContext = ""
    }
    private val learningEnabled get() = suggestionsEnabled && prefs.getBoolean(PREF_LEARNING, true)

    private fun resetWordContext() {
        previousWord = null
        expectedCursor = -1
        directWord = ""
    }

    private fun withinWordContext(ic: InputConnection): Boolean {
        if (expectedCursor < 0) return false
        val cursor = ic.snapshot() ?: return false
        return cursor.start == expectedCursor && cursor.end == expectedCursor
    }

    private fun updateWordCursor(ic: InputConnection) {
        expectedCursor = ic.snapshot()?.takeIf { it.start == it.end }?.start ?: -1
    }
    private var pendingUndo: VerifiedEdit? = null
    private val rejectedCorrections = mutableSetOf<Pair<String, String>>()

    private fun resetEditorEdits() {
        clearSwipe()
        resetDirectContext()
        resetWordContext()
        pendingUndo = null
        rejectedCorrections.clear()
    }

    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onEvaluateFullscreenMode(): Boolean = false

    private var inputRoot: View? = null
    private var inputSession = false
    private val hardware = HardwareKeyboard()
    private var hardwareSession = false
    private var hardwareChoice = -1
    private var hardwareStrip: LinearLayout? = null
    private var hardwareCandidatesShown = false

    override fun onEvaluateInputViewShown(): Boolean {
        val standard = super.onEvaluateInputViewShown()
        return standard || (resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
            prefs.getBoolean("show_soft_keyboard_hardware", false))
    }

    override fun onCreateCandidatesView(): View = android.widget.HorizontalScrollView(this).also { scroll ->
        scroll.isHorizontalScrollBarEnabled = false
        hardwareStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        scroll.addView(hardwareStrip)
        updateHardwareStrip()
    }

    private fun updateHardwareStrip() {
        if (::keyboardView.isInitialized) keyboardView.setHardwareCandidate(hardwareChoice)
        hardwareStrip?.let { strip ->
            strip.removeAllViews()
            fun button(label: String, description: String = label, selected: Boolean = false, action: () -> Unit) {
                strip.addView(android.widget.Button(this).apply {
                    text = if (selected) "› $label" else label
                    contentDescription = description
                    isSelected = selected
                    setOnClickListener { action() }
                })
            }
            button(inputMethod?.shortLabel ?: "🌐", getString(R.string.hardware_language)) { switchToNext() }
            button("🌐", getString(R.string.hardware_system_ime)) { systemImePicker() }
            button("☺", getString(R.string.hardware_emoji)) { showHardwareEmoji() }
            candidates.forEachIndexed { index, text ->
                button(text, "${getString(R.string.hardware_candidate)}: $text", index == hardwareChoice) { pickCandidate(index) }
            }
        }
        // isInputViewShown() includes a candidates-only window on Android; it cannot
        // distinguish soft keys from this strip. Use the actual full-input request/policy.
        val softKeys = isShowInputRequested && onEvaluateInputViewShown()
        val shown = inputSession && hardwareSession && !softKeys && suggestionsEnabled
        if (shown != hardwareCandidatesShown) {
            // This call may synchronously finish/hide views and reenter us. Record first.
            hardwareCandidatesShown = shown
            setCandidatesViewShown(shown)
        }
    }

    private fun showHardwareEmoji() {
        if (Build.VERSION.SDK_INT >= 28) requestShowSelf(0) else showWindow(true)
        showEmojiPanel()
    }

    private fun systemImePicker() {
        finishComposing()
        resetEditorEdits()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).showInputMethodPicker()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = hardwareKey(event) || super.onKeyDown(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = hardwareKey(event) || super.onKeyUp(keyCode, event)

    private fun hardwareKey(event: KeyEvent): Boolean {
        val device = event.device
        val keyboard = event.isFromSource(android.view.InputDevice.SOURCE_KEYBOARD) &&
            device?.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0
        val enabled = inputSession && currentInputConnection != null && editorLayout == null &&
            currentInputEditorInfo?.inputType?.and(InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT && searchTarget == null
        val result = hardware.route(HardwareStroke(event.keyCode, event.unicodeChar, event.metaState,
            event.action == KeyEvent.ACTION_DOWN, event.deviceId, event.downTime, keyboard),
            enabled, candidates.size, composing.isNotEmpty())
        if (result == HardwareAction.Pass) {
            if (event.action == KeyEvent.ACTION_DOWN && keyboard && inputSession && !KeyEvent.isModifierKey(event.keyCode)) {
                // Resolve text before the editor handles shortcuts, navigation, dead keys or Tab/Enter.
                finishComposing()
                resetEditorEdits()
            }
            return false
        }
        if (result == HardwareAction.Consumed) return true
        hardwareSession = true
        if (resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY && !isShowInputRequested) {
            // Modern Android controls the IME surface independently from our candidate frame.
            // Request its window, but let onEvaluateInputViewShown keep the soft keys hidden.
            if (Build.VERSION.SDK_INT >= 28) requestShowSelf(0) else showWindow(true)
        }
        when (result) {
            is HardwareAction.Text -> typeText(result.text, null)
            HardwareAction.Space -> space(physical = true)
            HardwareAction.Delete -> delete()
            is HardwareAction.NextCandidate -> {
                hardwareChoice = if (hardwareChoice < 0) {
                    if (result.delta > 0) 0 else candidates.lastIndex
                } else Math.floorMod(hardwareChoice + result.delta, candidates.size)
            }
            HardwareAction.ChooseCandidate -> pickCandidate(hardwareChoice.coerceAtLeast(0))
            HardwareAction.Language -> if (event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH && event.isShiftPressed) systemImePicker() else switchToNext()
            }
            HardwareAction.Emoji -> if (event.repeatCount == 0) { showHardwareEmoji() }
            else -> Unit
        }
        updateHardwareStrip()
        return true
    }

    private var pendingSubtype: String? = null

    override fun onCurrentInputMethodSubtypeChanged(subtype: android.view.inputmethod.InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(subtype)
        PackRepository.ensureLoaded(this)
        val selected = subtypeMethod(subtype?.getExtraValueOf("pack"), enabledInputMethods())
        pendingSubtype = selected
        if (inputSession && ::keyboardView.isInitialized) {
            activate(selected ?: prefs.getString(PREF_INPUT_METHOD, null), remember = selected != null)
            pendingSubtype = null
            updateHardwareStrip()
        }
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        cancelVoice()
        stopSign()
        endTranslate()
        inputGeneration++
        inputSession = true
        hardwareSession = false
        hardware.resetSession()
        // Hardware-only sessions never receive onStartInputView. Build the same shared renderer/model once.
        if (inputRoot == null) onCreateInputView()
        initializeEditor(info)
    }

    override fun onCreateInputView(): View {
        inputRoot?.let { return it }
        PackRepository.ensureLoaded(this)
        keyboardView = UnsignedKeyboardView(this)
        keyboardView.setOnKeyboardActionListener(object : UnsignedKeyboardView.Listener {
            override fun onText(text: String, afterConsonant: String?) = typeText(text, afterConsonant)
            override fun onDelete() = delete()
            override fun onDeleteWord() = deleteWord()
            override fun onDeleteSwipe(words: Int) = selectWordsBack(words)
            override fun onDeleteSwipeEnd(delete: Boolean) = endWordSelection(delete)
            override fun onCursorMove(graphemes: Int) = moveCursor(graphemes)
            override fun onCursorMoveEnd() { slideCursor = -1 }
            override fun onSpace() = space()
            override fun onEnter() = enter()
            override fun onNextInputMethod() = switchToNext()
            override fun onSystemInputMethod() = systemImePicker()
            override fun onInputMethodSelected(id: String) = activate(id)
            override fun onCandidateSelected(index: Int) = pickCandidate(index)
            override fun onToggleIncognito() = toggleIncognito()
            override fun onToolbarAction(id: String) = toolbarAction(id)
            override fun onEmojiKey() = showEmojiPanel()
            override fun onArrowKey(direction: String) = arrowKey(direction)
            override fun onClipChip() = pasteClipChip()
            override fun onGesture(request: String) = swipe(request)
            override fun preferAdjacentLetter(primary: Char, alternate: Char): Boolean {
                val im = inputMethod ?: return false
                return suggestionsEnabled && english && prefs.getBoolean(PREF_SMART_HIT, false) &&
                    Engine.preferAdjacentLetter(im.id, composing.toString(), primary.code, alternate.code)
            }
        })
        mediaPanel = null
        clipboardPanel = null
        editPanel = null
        searchTarget = null
        overlayState = OverlayState.Keyboard
        panelFrame = FrameLayout(this).apply { visibility = View.GONE }
        applyPreferences()
        (inlineAutofill.view.parent as? ViewGroup)?.removeView(inlineAutofill.view)
        val keys = keyboardView
        // Panels take exactly the keyboard's height, whatever their content would like.
        val keysFrame = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                keys.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) keys.measuredHeight
                    else MeasureSpec.getSize(heightMeasureSpec)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(minOf(keys.measuredHeight, available), MeasureSpec.EXACTLY))
            }
        }.apply {
            addView(keyboardView)
            addView(panelFrame, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(inlineAutofill.view, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, (40 * resources.displayMetrics.density).toInt(), Gravity.TOP))
        }
        searchFrame = FrameLayout(this).apply { visibility = View.GONE }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(keysFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        return `in`.unsigned.keyboard.layout.KeyboardModeFrame(this, content).also { modeFrame = it; inputRoot = it }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (::modeFrame.isInitialized && modeFrame.mode == `in`.unsigned.keyboard.layout.KeyboardMode.FLOATING) {
            outInsets.contentTopInsets = modeFrame.bottom
            outInsets.visibleTopInsets = modeFrame.bottom
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.set(modeFrame.touchBounds())
        }
    }

    private val panelUi get() = PanelUi(this, keyboardView.colors)

    private val mediaListener = object : MediaPanel.Listener {
        override fun onEmoji(emoji: String) = commitPanelText(emoji, recordEmoji = true)
        override fun onKaomoji(text: String) = commitPanelText(text)
        override fun onToneChosen(base: String, variant: String) {
            if (incognito) return
            prefs.edit().putString(EmojiHistory.PREF_TONES, EmojiHistory.withTone(prefs.getString(EmojiHistory.PREF_TONES, null), base, variant)).apply()
        }
        override fun onPanelDelete() = delete()
        override fun onPanelClose() = hidePanel()
        override fun onSearchEmoji(initialFilter: MediaSearchFilter) {
            mediaSearchFilter = initialFilter
            startSearch(SEARCH_EMOJI)
        }
        override fun onWordStyles() = startWordStyles()
        override fun emojiRecents() = EmojiHistory.recents(prefs.getString(EmojiHistory.PREF_RECENT, null))
        override fun preferredTone(base: String) = EmojiHistory.tones(prefs.getString(EmojiHistory.PREF_TONES, null))[base]
        override fun emojiLanguage() = inputMethod?.language ?: "en"
    }

    private val clipboardListener = object : ClipboardPanel.Listener {
        override fun onPasteClip(text: String) = commitPanelText(text)
        override fun onPanelDelete() = delete()
        override fun onPanelClose() = hidePanel()
        override fun onSearchClipboard() = startSearch(SEARCH_CLIPBOARD)
        override fun clipboardHistoryOn() = clipboardHistoryOn
        override fun onTurnOnClipboardHistory() { prefs.edit().putBoolean(PREF_CLIPBOARD_HISTORY, true).apply() }
        override fun clipStore() = clipboardStore()
    }

    private val editListener = object : EditPanel.Listener {
        override fun onEdit(command: EditCommand, selecting: Boolean) = editCommand(command, selecting)
        override fun onPanelClose() = hidePanel()
    }

    private val clipboardHistoryOn get() = prefs.getBoolean(PREF_CLIPBOARD_HISTORY, true)

    private fun showPanel(panel: View, kind: OverlayState.PanelKind) {
        clearSwipe()
        keyboardView.cancelGesture()
        resetDirectContext()
        endSearch()
        finishComposing()
        resetWordContext()
        pendingUndo = null
        clearInlineAutofill()
        if (panel.parent !== panelFrame) {
            panelFrame.removeAllViews()
            (panel.parent as? ViewGroup)?.removeView(panel)
            panelFrame.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        overlayState = OverlayState.Panel(kind)
        panelFrame.visibility = View.VISIBLE
        // Invisible keys keep their size but leave touch and accessibility to the panel.
        keyboardView.visibility = View.INVISIBLE
    }

    private fun hidePanel() {
        if (overlayState == OverlayState.Panel(OverlayState.PanelKind.VOICE)) voice?.cancel()
        if (overlayState == OverlayState.Panel(OverlayState.PanelKind.SIGN)) stopSign()
        endSearch()
        if (!::panelFrame.isInitialized || panelFrame.visibility == View.GONE) {
            if (overlayState.isPanel) overlayState = OverlayState.Keyboard
            return
        }
        mediaPanel?.dismissPopups()
        clipboardPanel?.dismissPopups()
        editPanel?.setSelecting(false)
        overlayState = OverlayState.Keyboard
        panelFrame.visibility = View.GONE
        keyboardView.visibility = View.VISIBLE
        updateShiftState()
    }

    private fun showEmojiPanel() {
        val panel = mediaPanel ?: MediaPanel(this, panelUi, mediaListener).also { mediaPanel = it }
        showPanel(panel, OverlayState.PanelKind.EMOJI)
        panel.showEmoji()
    }

    private fun showClipboardPanel() {
        val panel = clipboardPanel ?: ClipboardPanel(this, panelUi, clipboardListener).also { clipboardPanel = it }
        showPanel(panel, OverlayState.PanelKind.CLIPBOARD)
        panel.refresh()
    }

    private fun showEditPanel() {
        val panel = editPanel ?: EditPanel(this, panelUi, editListener).also { editPanel = it }
        showPanel(panel, OverlayState.PanelKind.EDIT)
        panel.setSelecting(false)
    }

    /** Text from a panel goes in as typed: no composing, learning or autocorrect around it. */
    private fun commitPanelText(text: String, recordEmoji: Boolean = false) {
        resetDirectContext()
        val ic = currentInputConnection ?: return
        finishComposing()
        resetWordContext()
        pendingUndo = null
        lastSpaceAt = 0
        punctuationTyped = false
        ic.commitText(text, 1)
        if (recordEmoji && !incognito) {
            prefs.edit().putString(EmojiHistory.PREF_RECENT, EmojiHistory.used(prefs.getString(EmojiHistory.PREF_RECENT, null), text)).apply()
        }
    }

    // Search box above the keys: the keys type the query instead of editing the field.
    private lateinit var searchFrame: FrameLayout
    private var searchBar: SearchBar? = null
    private var wordStyleBar: WordStyleBar? = null
    private var selectionActionBar: SelectionActionBar? = null
    private var selectionSnapshot: SelectionSnapshot? = null
    private var searchTarget: String? = null
    private var mediaSearchFilter = MediaSearchFilter.ALL
    private var kaomojiSearchCategories: List<KaomojiCategoryData>? = null
    private val searchTyped = StringBuilder()

    private fun startSearch(target: String) {
        clearSwipe()
        keyboardView.setSwipeTyping(false, false, 100)
        resetDirectContext()
        val bar: View = when (target) {
            SEARCH_TRANSLATE -> translateBar ?: TranslateBar(this, panelUi, translateBarListener).also { translateBar = it }
            SEARCH_WORDSTYLE -> wordStyleBar ?: WordStyleBar(this, panelUi, wordStyleBarListener).also { wordStyleBar = it }
            SEARCH_SELECTION -> selectionActionBar ?: SelectionActionBar(this, panelUi, selectionActionListener).also { selectionActionBar = it }
            else -> searchBar ?: SearchBar(this, panelUi) { closeSearch() }.also { searchBar = it }
        }
        if (bar.parent !== searchFrame) {
            searchFrame.removeAllViews()
            (bar.parent as? ViewGroup)?.removeView(bar)
            searchFrame.addView(bar)
        }
        mediaPanel?.dismissPopups()
        clipboardPanel?.dismissPopups()
        searchTarget = target
        overlayState = OverlayState.Bar(
            when (target) {
                SEARCH_TRANSLATE -> OverlayState.BarKind.TRANSLATE
                SEARCH_WORDSTYLE -> OverlayState.BarKind.WORD_STYLE
                SEARCH_SELECTION -> OverlayState.BarKind.SELECTION_ACTION
                SEARCH_CLIPBOARD -> OverlayState.BarKind.CLIPBOARD_SEARCH
                else -> OverlayState.BarKind.EMOJI_SEARCH
            }
        )
        searchTyped.clear()
        panelFrame.visibility = View.GONE
        keyboardView.visibility = View.VISIBLE
        searchFrame.visibility = View.VISIBLE
        keyboardView.setStripSuppressed(true)
        updateSearch()
    }

    /** Back from the search box returns to the panel it came from. */
    private fun closeSearch() {
        val target = searchTarget ?: return
        if (target == SEARCH_TRANSLATE) return endTranslate()
        if (target == SEARCH_SELECTION) return endSelectionActions()
        if (target == SEARCH_WORDSTYLE) {
            endWordStyles()
            showEmojiPanel()
            return
        }
        val backToKaomoji = target == SEARCH_EMOJI && mediaSearchFilter == MediaSearchFilter.KAOMOJI
        endSearch()
        if (target == SEARCH_EMOJI) {
            showEmojiPanel()
            if (backToKaomoji) mediaPanel?.showKaomoji()
        } else {
            showClipboardPanel()
        }
    }

    private fun endSearch() {
        searchDirectContext = ""
        if (searchTarget == SEARCH_TRANSLATE) return endTranslate()
        if (searchTarget == SEARCH_SELECTION) return endSelectionActions()
        if (searchTarget == SEARCH_WORDSTYLE) return endWordStyles()
        if (searchTarget == null) return
        searchTarget = null
        if (overlayState.isBar) overlayState = OverlayState.Keyboard
        searchTyped.clear()
        searchFrame.visibility = View.GONE
        keyboardView.setStripSuppressed(false)
    }

    /**
     * The query as the active style writes it: phonetic styles transliterate the typed Latin. The
     * translate and styled-text bars write each word as the field would show it (the top
     * dictionary-ranked candidate, else the scheme's output), so `ja` gives जा there too.
     */
    private val searchQuery: String
        get() {
            val typed = searchTyped.toString()
            val scheme = inputMethod?.transliterationId?.takeIf { layout?.input == LayoutInput.LATIN && editorLayout == null }
            val ranked = inputMethod?.takeIf { searchTarget == SEARCH_TRANSLATE || searchTarget == SEARCH_WORDSTYLE }
            return if (scheme == null) typed else typed.split(' ').joinToString(" ") { word ->
                when {
                    word.isEmpty() -> word
                    ranked != null -> translateWords.getOrPut("${ranked.id}\u0000$word") { rankedWord(ranked, scheme, word) }
                    else -> Engine.transliterate(scheme, word)
                }
            }
        }

    /** Words already written for the translate bar in this session (typing re-reads every word). */
    private val translateWords = HashMap<String, String>()

    /** The field's composing choice for [word]: the first allowed ranked candidate, else the scheme's output. */
    private fun rankedWord(im: InputMethodInfo, scheme: String, word: String): String {
        val first = runCatching {
            JSONArray(Engine.candidates(im.id, word, 1)).optJSONObject(0)?.optString("text")
        }.getOrNull()
        return first?.takeIf { it.isNotEmpty() && !blocked(im, it) } ?: Engine.transliterate(scheme, word)
    }

    private fun searchType(text: String, afterConsonant: String?) {
        val current = layout
        if (current?.hasTransforms == true && current.input == LayoutInput.DIRECT) {
            val edit = runCatching { JSONObject(Engine.directEdit(current.id, searchTyped.toString(), searchDirectContext, text, false)) }.getOrElse { resetDirectContext(); return }
            searchTyped.setLength(searchTyped.length - edit.getInt("delete_utf16"))
            searchTyped.append(edit.getString("text"))
            searchDirectContext = edit.getString("context")
            if (searchTyped.length > searchLimit) { searchTyped.setLength(searchLimit); searchDirectContext = "" }
            updateSearch()
            return
        }
        val consonantBefore = searchTyped.isNotEmpty() && current?.input == LayoutInput.DIRECT &&
            searchTyped.last().toString() in current.consonants
        searchTyped.append(if (afterConsonant != null && consonantBefore) afterConsonant else text)
        if (searchTyped.length > searchLimit) searchTyped.setLength(searchLimit)
        updateSearch()
    }

    private fun searchDelete(word: Boolean) {
        if (searchTyped.isEmpty()) return
        val current = layout
        if (!word && current?.hasTransforms == true && current.input == LayoutInput.DIRECT) {
            val edit = runCatching { JSONObject(Engine.directEdit(current.id, searchTyped.toString(), searchDirectContext, "", true)) }.getOrElse { resetDirectContext(); return }
            searchTyped.setLength(searchTyped.length - edit.getInt("delete_utf16"))
            searchTyped.append(edit.getString("text"))
            searchDirectContext = edit.getString("context")
            updateSearch()
            return
        }
        searchDirectContext = ""
        if (word) {
            val trimmed = searchTyped.trimEnd()
            searchTyped.setLength(trimmed.lastIndexOf(' ').let { if (it < 0) 0 else it + 1 })
        } else {
            searchTyped.setLength(searchTyped.length - Engine.backspaceLength(searchTyped.toString(), true).coerceIn(1, searchTyped.length))
        }
        updateSearch()
    }

    private val searchLimit get() = when (searchTarget) {
        SEARCH_TRANSLATE -> TRANSLATE_MAX_CHARS
        SEARCH_WORDSTYLE -> WORDSTYLE_MAX_CHARS
        else -> 64
    }

    private fun kaomojiCategoriesForSearch(): List<KaomojiCategoryData> {
        kaomojiSearchCategories?.let { return it }
        return KaomojiCatalog.loadDetailed().map { cat ->
            val localized = getString(MediaPanel.kaomojiLabel(cat.id))
            cat.copy(names = (listOf(localized) + cat.names).distinct())
        }.also { kaomojiSearchCategories = it }
    }

    private fun updateSearch() {
        if (searchTarget == SEARCH_TRANSLATE) return updateTranslate()
        if (searchTarget == SEARCH_WORDSTYLE) return updateWordStyles()
        if (searchTarget == SEARCH_SELECTION) return
        val bar = searchBar ?: return
        val query = searchQuery
        if (searchTarget == SEARCH_EMOJI) {
            val language = inputMethod?.language ?: "en"
            val tones = EmojiHistory.tones(prefs.getString(EmojiHistory.PREF_TONES, null))
            val emojiResults = if (query.isBlank() || mediaSearchFilter == MediaSearchFilter.KAOMOJI) emptyList() else {
                val json = JSONArray(Engine.emojiSearch(query, 64))
                (0 until json.length()).map(json::getString).filter(EmojiCatalog::canRender).map { emoji ->
                    val tone = tones[emoji] ?: emoji
                    MediaSearchResult(MediaResultKind.EMOJI, tone, EmojiCatalog.item(emoji, language)?.name ?: emoji)
                }
            }
            val kaomojiResults = if (query.isBlank() || mediaSearchFilter == MediaSearchFilter.EMOJI) emptyList() else {
                KaomojiSearch.search(kaomojiCategoriesForSearch(), query, 32)
            }
            val merged = UnifiedMediaSearch.merge(emojiResults, kaomojiResults, mediaSearchFilter, 80)
            val filters = listOf(
                SearchBar.Filter(getString(R.string.media_filter_all), mediaSearchFilter == MediaSearchFilter.ALL) {
                    mediaSearchFilter = MediaSearchFilter.ALL
                    updateSearch()
                },
                SearchBar.Filter(getString(R.string.media_filter_emoji), mediaSearchFilter == MediaSearchFilter.EMOJI) {
                    mediaSearchFilter = MediaSearchFilter.EMOJI
                    updateSearch()
                },
                SearchBar.Filter(getString(R.string.media_filter_kaomoji), mediaSearchFilter == MediaSearchFilter.KAOMOJI) {
                    mediaSearchFilter = MediaSearchFilter.KAOMOJI
                    updateSearch()
                },
            )
            bar.show(
                text = query,
                hint = getString(R.string.emoji_search),
                found = merged.map { item ->
                    SearchBar.Result(
                        label = item.text,
                        description = item.label,
                        large = item.kind == MediaResultKind.EMOJI,
                    ) {
                        commitPanelText(item.text, recordEmoji = item.kind == MediaResultKind.EMOJI)
                    }
                },
                emptyText = getString(R.string.emoji_search_none),
                large = false,
                filters = filters,
            )
        } else {
            val clips = if (clipboardHistoryOn) runCatching { clipboardStore().clips(query) }.getOrDefault(emptyList()) else emptyList()
            bar.show(query, getString(R.string.clipboard_search), clips.map { clip ->
                SearchBar.Result(clip.text.replace('\n', ' '), getString(R.string.clipboard_item, clip.text)) { commitPanelText(clip.text) }
            }, getString(R.string.clipboard_search_none), large = false)
        }
    }

    private val wordStyleBarListener = object : WordStyleBar.Listener {
        override fun onWordStyleClose() = closeSearch()
        override fun onWordStylePick(preset: WordStylePreset, text: String) = commitWordStyle(preset, text)
    }

    private fun wordStyleBlocked(): String? {
        val info = currentInputEditorInfo
        val mimes = info?.let { EditorInfoCompat.getContentMimeTypes(it) }
        return WordStylePolicy.blockedReason(info?.inputType ?: InputType.TYPE_NULL, mimes, inputSession)
    }

    private fun startWordStyles() {
        hidePanel()
        finishComposing()
        resetWordContext()
        pendingUndo = null
        translateWords.clear()
        startSearch(SEARCH_WORDSTYLE)
        // Pre-fill with any selected text in non-sensitive editors for instant 1-tap styling.
        if (wordStyleBlocked() == null) {
            val selected = currentInputConnection?.getSelectedText(0)?.toString().orEmpty()
            val normalized = WordStylePolicy.normalizeText(selected)
            if (normalized.isNotEmpty() && searchTyped.isEmpty()) {
                searchTyped.append(normalized)
                updateWordStyles()
            }
        }
    }

    private fun updateWordStyles() {
        val bar = wordStyleBar ?: return
        bar.show(searchQuery, wordStyleBlocked())
    }

    private fun commitWordStyle(preset: WordStylePreset, text: String) {
        val blocked = wordStyleBlocked()
        if (blocked != null) {
            wordStyleBar?.show(text, blocked)
            return
        }
        if (currentInputConnection == null || currentInputEditorInfo == null) return
        val gen = inputGeneration
        val colors = keyboardView.colors
        val appContext = applicationContext
        runCatching {
            imeIoExecutor.execute {
                val file = runCatching { WordStyleRenderer.renderToPngFile(appContext, text, preset, colors) }.getOrNull()
                translateHandler.post {
                    if (gen != inputGeneration || !inputSession) return@post
                    val ic = currentInputConnection ?: return@post
                    val info = currentInputEditorInfo ?: return@post
                    if (file == null) {
                        wordStyleBar?.show(text, getString(R.string.wordstyle_send_failed))
                        return@post
                    }
                    val committed = runCatching {
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                        val contentInfo = InputContentInfoCompat(
                            uri,
                            ClipDescription(text, arrayOf(WORDSTYLE_MIME_PNG)),
                            null,
                        )
                        var flags = 0
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                            flags = flags or InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
                        } else if (!info.packageName.isNullOrEmpty()) {
                            grantUriPermission(info.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        InputConnectionCompat.commitContent(ic, info, contentInfo, flags, null)
                    }.getOrDefault(false)
                    if (committed) {
                        endWordStyles()
                    } else {
                        wordStyleBar?.show(text, getString(R.string.wordstyle_send_failed))
                    }
                }
            }
        }.onFailure {
            wordStyleBar?.show(text, getString(R.string.wordstyle_send_failed))
        }
    }

    private fun endWordStyles() {
        wordStyleBar?.release()
        if (incognito) WordStyleRenderer.clearCache(this)
        if (searchTarget != SEARCH_WORDSTYLE) return
        searchTarget = null
        if (overlayState.isBar) overlayState = OverlayState.Keyboard
        searchTyped.clear()
        searchDirectContext = ""
        searchFrame.visibility = View.GONE
        keyboardView.setStripSuppressed(false)
    }

    /** Editing-panel and arrow-key commands, sent the way a hardware keyboard would. */
    private fun editCommand(command: EditCommand, selecting: Boolean) {
        resetDirectContext()
        val ic = currentInputConnection ?: return
        finishComposing()
        resetWordContext()
        pendingUndo = null
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (!selecting) selectAnchor = -1
        when (command) {
            EditCommand.LEFT -> if (!selecting || !extendSelection(command)) moveKey(KeyEvent.KEYCODE_DPAD_LEFT, selecting)
            EditCommand.RIGHT -> if (!selecting || !extendSelection(command)) moveKey(KeyEvent.KEYCODE_DPAD_RIGHT, selecting)
            EditCommand.UP -> moveKey(KeyEvent.KEYCODE_DPAD_UP, selecting)
            EditCommand.DOWN -> moveKey(KeyEvent.KEYCODE_DPAD_DOWN, selecting)
            EditCommand.HOME -> if (!selecting || !extendSelection(command)) moveKey(KeyEvent.KEYCODE_MOVE_HOME, selecting)
            EditCommand.END -> if (!selecting || !extendSelection(command)) moveKey(KeyEvent.KEYCODE_MOVE_END, selecting)
            EditCommand.SELECT_ALL -> ic.performContextMenuAction(android.R.id.selectAll)
            EditCommand.CUT -> ic.performContextMenuAction(android.R.id.cut)
            EditCommand.COPY -> ic.performContextMenuAction(android.R.id.copy)
            EditCommand.PASTE -> ic.performContextMenuAction(android.R.id.paste)
            EditCommand.DELETE -> delete()
            EditCommand.UNDO -> sendKey(KeyEvent.KEYCODE_Z, ctrl)
            EditCommand.REDO -> sendKey(KeyEvent.KEYCODE_Z, ctrl or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
            EditCommand.SELECTION_ACTIONS -> startSelectionActions()
        }
    }

    private var selectAnchor = -1
    private var selectFocus = -1

    /**
     * Moves the selection's free end by one grapheme or to the line start/end, keeping the end where
     * Select was turned on. Returns false when the editor doesn't share its text.
     */
    private fun extendSelection(command: EditCommand): Boolean {
        val ic = currentInputConnection ?: return false
        val extracted = ic.getExtractedText(ExtractedTextRequest().apply { hintMaxChars = MAX_EXTRACT }, 0) ?: return false
        val text = extracted.text?.toString() ?: return false
        if (extracted.startOffset != 0 || text.length >= MAX_EXTRACT) return false
        val start = minOf(extracted.selectionStart, extracted.selectionEnd)
        val end = maxOf(extracted.selectionStart, extracted.selectionEnd)
        if (selectAnchor < 0 || minOf(selectAnchor, selectFocus) != start || maxOf(selectAnchor, selectFocus) != end) {
            selectAnchor = start
            selectFocus = end
        }
        val focus = selectFocus.coerceIn(0, text.length)
        selectFocus = when (command) {
            EditCommand.LEFT -> focus - Engine.graphemeLength(text.substring(0, focus), false, 1)
            EditCommand.RIGHT -> focus + Engine.graphemeLength(text.substring(focus), true, 1)
            EditCommand.HOME -> text.lastIndexOf('\n', focus - 1) + 1
            EditCommand.END -> text.indexOf('\n', focus).let { if (it < 0) text.length else it }
            else -> return false
        }
        ic.setSelection(selectAnchor, selectFocus)
        return true
    }

    /**
     * Selecting holds Shift around the move like a hardware keyboard: text views keep Shift in the
     * text's meta state, other editors read it from the event.
     */
    private fun moveKey(code: Int, selecting: Boolean) {
        if (!selecting) return sendKey(code, 0)
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        sendKeyAction(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, shift)
        sendKey(code, shift)
        sendKeyAction(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0)
    }

    private fun sendKey(code: Int, meta: Int) {
        sendKeyAction(KeyEvent.ACTION_DOWN, code, meta)
        sendKeyAction(KeyEvent.ACTION_UP, code, meta)
    }

    private fun sendKeyAction(action: Int, code: Int, meta: Int) {
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        currentInputConnection?.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta, -1, 0, flags))
    }

    private fun arrowKey(direction: String) {
        val command = when (direction) {
            "left" -> EditCommand.LEFT
            "right" -> EditCommand.RIGHT
            "up" -> EditCommand.UP
            "down" -> EditCommand.DOWN
            else -> return
        }
        if (searchTarget != null) return
        editCommand(command, false)
    }

    // Clipboard watching: history and the recent-copy chip, never for sensitive or private copies.
    private val clipboardManager by lazy { getSystemService(ClipboardManager::class.java) }
    private var recentClip: String? = null
    private var recentClipAt = 0L
    private val chipExpiry = Runnable { updateClipChip() }
    private val clipChanged = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }

    override fun onCreate() {
        super.onCreate()
        PackRepository.preloadAsync(this)
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipChanged) }
    }

    override fun onDestroy() {
        translateHandler.removeCallbacksAndMessages(null)
        voice?.release()
        voice = null
        stopSign()
        signInput = null
        endTranslate()
        endSelectionActions()
        endWordStyles()
        WordStyleRenderer.clearCache(this)
        translateSession?.shutdown()
        translateSession = null
        imeIoExecutor.shutdownNow()
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipChanged) }
        super.onDestroy()
    }

    private fun onClipChanged() {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return
        val text = clip.plainText()
        val allowed = clipAllowed(clip.description.isSensitive(), incognito, text)
        recentClip = text?.takeIf { allowed }
        recentClipAt = SystemClock.uptimeMillis()
        if (allowed && clipboardHistoryOn) {
            clipboardStore().editAsync("add", text!!) {
                translateHandler.post { if (clipboardPanel?.isShown == true) clipboardPanel?.refresh() }
            }
        } else if (clipboardPanel?.isShown == true) {
            clipboardPanel?.refresh()
        }
        updateClipChip()
    }

    private fun updateClipChip() {
        if (!::keyboardView.isInitialized) return
        val handler = keyboardView.handler
        handler?.removeCallbacks(chipExpiry)
        val age = SystemClock.uptimeMillis() - recentClipAt
        val show = recentClip?.takeIf {
            prefs.getBoolean(PREF_CLIPBOARD_CHIP, true) && !incognito && age < CLIP_CHIP_MS
        }
        keyboardView.setClipChip(show)
        if (show != null) handler?.postDelayed(chipExpiry, CLIP_CHIP_MS - age)
    }

    private fun pasteClipChip() {
        val text = recentClip ?: return
        recentClip = null
        updateClipChip()
        commitPanelText(text)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest =
        inlineAutofill.request()

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!::keyboardView.isInitialized) return false
        inlineAutofill.show(response) { shown -> keyboardView.setInlineSuggestionsShown(shown) }
        return true
    }

    /** A collapsed cursor that jumped over exactly the clipboard text, with nothing else changed. */
    private fun detectPaste(from: Int, length: Int) {
        if (!prefs.getBoolean(PREF_PASTE_UNDO, false) || incognitoRequired || length > 4096) return
        val ic = currentInputConnection ?: return
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount == 1 } ?: return
        val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
        if (text.length != length) return
        VerifiedEdit.insertion(from, ic.snapshot(), text)?.let { pendingUndo = it }
    }

    private fun clearInlineAutofill() {
        if (!::keyboardView.isInitialized) return
        inlineAutofill.clear()
        keyboardView.setInlineSuggestionsShown(false)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        applyPreferences()
        updateShiftState()
        updateHardwareStrip()
    }

    private fun initializeEditor(info: EditorInfo?) {
        hidePanel()
        clearInlineAutofill()
        resetEditorEdits()
        PackRepository.ensureLoaded(this)
        applyPreferences()
        composing.clear()
        val inputType = info?.inputType ?: InputType.TYPE_NULL
        val imeOptions = info?.imeOptions ?: 0
        incognitoRequired = editorRequiresIncognito(inputType, imeOptions)
        fieldAllowsSuggestions = editorAllowsSuggestions(inputType)
        capsMode = editorCapsMode(inputType)
        selectionStart = info?.initialSelStart ?: -1
        selectionEnd = info?.initialSelEnd ?: -1
        swipeAnchor = -1
        action = editorKeyAction(imeOptions, info?.actionId ?: 0, info?.actionLabel)
        keyboardView.setEnterLabel(action?.let { it.customLabel ?: getString(it.label) })
        val temporaryLayout = EditorLayouts.roleForInputType(inputType)?.let(PackRepository::roleLayout)
        editorLayout = temporaryLayout
        if (!suggestionsEnabled) {
            personalWords = emptyList()
            Engine.setPersonalWords("", emptyArray())
        }
        if (temporaryLayout == null) {
            activate(pendingSubtype ?: prefs.getString(PREF_INPUT_METHOD, null) ?: PackRepository.defaultInputMethod(), remember = pendingSubtype != null)
            pendingSubtype = null
        } else {
            setCandidates(emptyList())
            keyboardView.setInputMethods(emptyList(), null)
            keyboardView.setLayout(withDigitKeys(temporaryLayout), "🌐")
            updateSuggestionUi()
        }
        updateShiftState()
        updateHardwareStrip()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        cancelVoice()
        stopSign()
        endTranslate()
        if (::keyboardView.isInitialized) keyboardView.cancelGesture()
        clearSwipe()
        resetDirectContext()
        hidePanel()
        resetWordContext()
        pendingUndo = null
        hardwareSession = false
        finishComposing()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishCandidatesView(finishingInput: Boolean) {
        hardwareSession = false
        hardwareCandidatesShown = false
        finishComposing()
        resetEditorEdits()
        super.onFinishCandidatesView(finishingInput)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        cancelVoice()
        stopSign()
        endTranslate()
        endSelectionActions()
        endWordStyles()
        inputGeneration++
        inputSession = false
        hardwareSession = false
        hardware.resetSession()
        // A copy made after leaving a private field is not attributed to it.
        incognitoRequired = false
        clearInlineAutofill()
        resetEditorEdits()
        composing.clear()
        setCandidates(emptyList())
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (directContext.isNotEmpty() && (newSelStart != directCursor || newSelEnd != directCursor)) {
            val now = currentInputConnection?.snapshot()
            if (now?.start != directCursor || now.end != directCursor) resetDirectContext()
        }
        if (pendingUndo?.atCursor(newSelStart, newSelEnd) == false) pendingUndo = null
        if (oldSelStart == oldSelEnd && newSelStart == newSelEnd && newSelStart > oldSelStart &&
            candidatesEnd < 0 && composing.isEmpty()) detectPaste(oldSelStart, newSelStart - oldSelStart)
        if (predictionSuffix != null && (newSelStart != newSelEnd ||
            currentInputConnection?.getTextBeforeCursor(predictionSuffix!!.length, 0)?.toString() != predictionSuffix)) {
            setCandidates(emptyList())
        }
        gestureSuffix?.let { suffix ->
            val connection = currentInputConnection
            if (connection == null || !withinWordContext(connection) || connection.getTextBeforeCursor(suffix.length, 0)?.toString() != suffix) {
                clearSwipe()
                setCandidates(emptyList())
                keyboardView.cancelGesture()
            }
        }
        selectionStart = newSelStart
        selectionEnd = newSelEnd
        if (expectedCursor >= 0 && (newSelStart != expectedCursor || newSelEnd != expectedCursor) &&
            !currentInputConnection.let { it != null && withinWordContext(it) }) {
            resetWordContext()
        }
        if (composing.isNotEmpty() && (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
            resetWordContext()
            finishComposing()
        }
        updateShiftState()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // A recording never survives the view being rebuilt (rotation, theme, size).
        cancelVoice()
        voicePanel = null
        stopSign()
        signPanel = null
        endTranslate()
        translateBar = null
        endSelectionActions()
        selectionActionBar = null
        endWordStyles()
        wordStyleBar = null
        kaomojiSearchCategories = null
        // InputMethodService recreates its window frames; do not reparent a cached old tree.
        inputRoot = null
        hardwareStrip = null
        hardwareCandidatesShown = false
        super.onConfigurationChanged(newConfig)
        if (::keyboardView.isInitialized) {
            hidePanel()
            mediaPanel = null
            applyPreferences()
        }
    }

    private fun applyPreferences() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        keyboardView.setGeometry(prefs.getInt(if (landscape) "height_landscape" else "height_portrait", 100),
            prefs.getString("keyboard_mode", "FULL") == "SPLIT")
        if (::modeFrame.isInitialized) modeFrame.requestLayout()
        keyboardView.setThemeData(PackRepository.themeData(this, prefs.getString("keyboard_theme", null), AppTheme.isDark(this)))
        keyboardView.setFeedbackPreferences(
            prefs.getBoolean("vibration", true), prefs.getBoolean("sound", true),
            prefs.getInt(PREF_VIBRATION_MS, 0), prefs.getInt(PREF_SOUND_VOLUME, 0)
        )
        keyboardView.setKeyPreview(prefs.getBoolean(PREF_KEY_PREVIEW, true))
        keyboardView.setGestureDelete(prefs.getBoolean(PREF_GESTURE_DELETE, true))
        keyboardView.setSpaceCursor(prefs.getBoolean(PREF_SPACE_CURSOR, true))
        keyboardView.setSwipeTyping(swipeEnabled, prefs.getBoolean("swipe_trail", true), prefs.getInt("swipe_sensitivity", 100))
        updateToolbar()
        val delaySteps = prefs.getInt(PREF_LONG_PRESS_DELAY, UnsignedKeyboardView.DEFAULT_LONG_PRESS_DELAY / LONG_PRESS_DELAY_STEP_MS)
        keyboardView.setLongPressDelay(delaySteps * LONG_PRESS_DELAY_STEP_MS)
    }

    private val manualIncognito get() = prefs.getBoolean(PREF_INCOGNITO, false)
    private val incognito get() = isIncognito(manualIncognito, incognitoRequired)
    private val suggestionsEnabled
        get() = editorLayout == null && !incognito && fieldAllowsSuggestions && prefs.getBoolean(PREF_SUGGESTIONS, true)
    private val english get() = inputMethod?.latinSuggestions == true
    private var personalWords = emptyList<String>()
    private val hasEnglishSuggestions get() = english && (inputMethod?.dictionaryId != null || personalWords.isNotEmpty())

    private fun toggleIncognito() {
        resetDirectContext()
        resetWordContext()
        pendingUndo = null
        if (incognitoRequired) return
        finishComposing()
        // Persist the user's switch, never their input or private-session language selection.
        prefs.edit().putBoolean(PREF_INCOGNITO, !manualIncognito).apply()
        if (incognito) {
            personalWords = emptyList()
            Engine.setPersonalWords("", emptyArray())
        } else activate(inputMethod?.id, remember = false)
        updateSuggestionUi()
    }

    private fun updateSuggestionUi() {
        keyboardView.setSwipeTyping(swipeEnabled, prefs.getBoolean("swipe_trail", true), prefs.getInt("swipe_sensitivity", 100))
        clearSwipe()
        keyboardView.setPrivacyState(incognito, incognitoRequired)
        keyboardView.setSuggestionStripVisible(suggestionsEnabled)
        updateToolbar()
        updateClipChip()
    }

    private fun updateToolbar() {
        if (!::keyboardView.isInitialized) return
        keyboardView.setToolbar(ToolbarActions.pinned(prefs.getString(PREF_TOOLBAR_ACTIONS, null)).map { action ->
            UnsignedKeyboardView.ToolbarItem(
                action.id, getString(action.label), action.icon,
                active = action == ToolbarAction.INCOGNITO && incognito,
                enabled = when (action) {
                    ToolbarAction.INCOGNITO -> !incognitoRequired
                    ToolbarAction.VOICE -> voiceBlocked() == null
                    ToolbarAction.SIGN -> signBlocked() == null
                    ToolbarAction.TRANSLATE -> translateBlocked() == null
                    else -> true
                }
            )
        })
    }

    private fun toolbarAction(id: String) {
        when (ToolbarAction.byId(id)) {
            ToolbarAction.SETTINGS -> startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            ToolbarAction.INCOGNITO -> toggleIncognito()
            ToolbarAction.EMOJI -> showEmojiPanel()
            ToolbarAction.CLIPBOARD -> showClipboardPanel()
            ToolbarAction.EDIT -> showEditPanel()
            ToolbarAction.UNDO -> editCommand(EditCommand.UNDO, false)
            ToolbarAction.REDO -> editCommand(EditCommand.REDO, false)
            ToolbarAction.VOICE -> startVoice()
            ToolbarAction.SIGN -> startSign()
            ToolbarAction.TRANSLATE -> when (searchTarget) {
                SEARCH_TRANSLATE, SEARCH_SELECTION -> closeSearch()
                else -> {
                    val selected = SelectionActionPolicy.extractSelection(currentInputConnection?.getSelectedText(0))
                    if (selected != null) startSelectionActions() else startTranslate()
                }
            }
            else -> {}
        }
    }

    private fun voiceBlocked(): String? =
        voiceBlockedReason(currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL, incognito)
            ?: if (!inputSession) "No text field is active" else null

    private fun voiceTarget() = currentInputEditorInfo.let { VoiceTarget(inputGeneration, it?.packageName, it?.fieldId ?: 0, it?.inputType ?: 0) }

    private val voiceListener = object : VoiceInput.Listener {
        override fun onVoiceState(state: VoiceInput.State) {
            val panel = voicePanel ?: return
            if (state == VoiceInput.State.Idle) return
            if (panel.parent === panelFrame && panelFrame.visibility == View.VISIBLE) panel.show(state)
        }

        override fun onVoiceResult(target: VoiceTarget, text: String) {
            // Only the field the recording started in, in the same input session, gets the text.
            if (!inputSession || target != voiceTarget() || voiceBlocked() != null) return
            hidePanel()
            val ic = currentInputConnection ?: return
            val insertion = voiceInsertion(text, ic.getTextBeforeCursor(1, 0)) ?: return
            commitPanelText(insertion)
        }
    }

    private val voicePanelListener = object : VoicePanel.Listener {
        override fun onVoiceStop() { voice?.stop() }
        override fun onVoiceCancel() { voice?.cancel(); hidePanel() }
        override fun onPanelClose() = hidePanel()
        override fun onVoiceAction(action: VoiceInput.Action) {
            hidePanel()
            when (action) {
                VoiceInput.Action.PERMISSION -> startActivity(Intent(this@UnsignedKeyboardService, VoicePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                VoiceInput.Action.SETTINGS -> startActivity(Intent(this@UnsignedKeyboardService, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.PAGE_VOICE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                VoiceInput.Action.NONE -> {}
            }
        }
    }

    private fun startVoice() {
        val panel = voicePanel ?: VoicePanel(this, panelUi, voicePanelListener).also { voicePanel = it }
        showPanel(panel, OverlayState.PanelKind.VOICE)
        val blocked = voiceBlocked()
        if (blocked != null) { panel.show(VoiceInput.State.Failed(blocked), ""); return }
        val model = VoiceModels.selected(this, prefs.getString(VoiceModels.PREF_MODEL, null))
        if (model == null) {
            panel.show(VoiceInput.State.Failed("No voice model installed. Download one in Voice typing settings.", VoiceInput.Action.SETTINGS), "")
            return
        }
        val language = voiceLanguage(model.languages, prefs.getString(PREF_VOICE_LANGUAGE, null), inputMethod?.language)!!
        val silence = prefs.getString(PREF_VOICE_SILENCE_MS, null)?.toIntOrNull() ?: DEFAULT_SILENCE_MS
        val input = voice ?: VoiceInput(applicationContext, voiceListener).also { voice = it }
        panel.show(VoiceInput.State.Listening(0f, false), "${java.util.Locale.forLanguageTag(language).displayLanguage} · ${model.name}")
        input.start(voiceTarget(), model, language, silence)
    }

    private fun cancelVoice() { voice?.cancel() }

    private fun signBlocked(): String? =
        signBlockedReason(currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL, incognito)
            ?: if (!inputSession) "No text field is active" else null

    private fun signTarget() = currentInputEditorInfo.let { SignTarget(inputGeneration, it?.packageName, it?.fieldId ?: 0, it?.inputType ?: 0) }

    private val signListener = object : SignInput.Listener {
        override fun onStateChanged(state: SignInput.State) {
            signState = state
            val panel = signPanel ?: return
            if (panel.parent === panelFrame && panelFrame.visibility == View.VISIBLE) panel.renderState(state)
        }

        override fun onRecognitionStep(step: SignStep) {
            val panel = signPanel ?: return
            if (panel.parent === panelFrame && panelFrame.visibility == View.VISIBLE) panel.renderStep(step)
            val commit = step.commit ?: return
            val target = signTargetField ?: return
            if (!inputSession || target != signTarget() || signBlocked() != null) return
            when (commit) {
                is SignCommit.Text -> {
                    val ic = currentInputConnection ?: return
                    val insertion = signInsertion(commit.value, ic.getTextBeforeCursor(1, 0)) ?: return
                    commitPanelText(insertion)
                }
                SignCommit.Backspace -> delete()
            }
        }
    }

    private fun handleSignAction() {
        val state = signState
        hidePanel()
        when (state) {
            SignInput.State.NoPermission -> startActivity(
                Intent(this, SignPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            SignInput.State.NoModel -> startActivity(
                Intent(this, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.PAGE_SIGN)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            else -> {}
        }
    }

    private fun startSign() {
        val panel = signPanel ?: SignPanel(
            context = this,
            palette = keyboardView.colors,
            onFlipCamera = { signInput?.flipCamera() },
            onSpace = { commitPanelText(" ") },
            onBackspace = { delete() },
            onAction = { handleSignAction() },
            onClose = { hidePanel() },
            onSurfaceChanged = { surface -> signInput?.attachPreview(surface) },
        ).also { signPanel = it }
        showPanel(panel, OverlayState.PanelKind.SIGN)
        val blocked = signBlocked()
        if (blocked != null) {
            signState = SignInput.State.Error(blocked)
            panel.renderState(signState)
            return
        }
        val model = SignModels.selected(this, prefs.getString(SignModels.PREF_MODEL, null))
        if (model == null) {
            signState = SignInput.State.NoModel
            panel.renderState(signState)
            return
        }
        val holdOverride = prefs.getString(PREF_SIGN_HOLD_MS, SIGN_PREF_PACK_DEFAULT)?.takeIf { it != SIGN_PREF_PACK_DEFAULT }?.toIntOrNull()
        val cooldownOverride = prefs.getString(PREF_SIGN_COOLDOWN_MS, SIGN_PREF_PACK_DEFAULT)?.takeIf { it != SIGN_PREF_PACK_DEFAULT }?.toIntOrNull()
        val confOverride = prefs.getString(PREF_SIGN_CONFIDENCE, SIGN_PREF_PACK_DEFAULT)?.takeIf { it != SIGN_PREF_PACK_DEFAULT }?.toFloatOrNull()
        val upperOverride = when (prefs.getString(PREF_SIGN_UPPERCASE, SIGN_PREF_PACK_DEFAULT)) {
            "true" -> true
            "false" -> false
            else -> null
        }
        val options = model.options.withOverrides(confOverride, holdOverride, cooldownOverride, upperOverride)
        val front = prefs.getString(PREF_SIGN_CAMERA_FACING, CAMERA_FACING_FRONT) != "back"
        signTargetField = signTarget()
        val input = signInput ?: SignInput(applicationContext, signListener).also { signInput = it }
        input.start(model, options, front)
        panel.currentSurfaceTexture()?.let { input.attachPreview(it) }
    }

    private fun stopSign() {
        signInput?.stop()
        signTargetField = null
        signState = SignInput.State.Idle
    }

    // Translate panel: the keys type into the bar (searchTyped); translations replace the
    // panel's previous translation in the field while it is still right before the cursor.
    private var translateBar: TranslateBar? = null
    private var translateSession: TranslateSession? = null
    private var translatePair = LanguagePair("en", "hi")
    private var translateInserted = ""
    private var translateTargetField: TranslateTarget? = null
    private val translateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val translateNow = Runnable { requestTranslation() }

    private fun translateBlocked(): String? =
        translateBlockedReason(currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL)
            ?: if (!inputSession) "No text field is active" else null

    private fun translateTarget() = currentInputEditorInfo.let { TranslateTarget(inputGeneration, it?.packageName, it?.fieldId ?: 0, it?.inputType ?: 0) }

    private val translateBarListener = object : TranslateBar.Listener {
        override fun onTranslateClose() = endTranslate()
        override fun onTranslatePair(pair: LanguagePair) {
            translatePair = pair
            prefs.edit().putString(PREF_TRANSLATE_PAIR, pair.serialize()).apply()
            updateTranslate()
        }
        override fun onTranslateModels() {
            endTranslate()
            startActivity(Intent(this@UnsignedKeyboardService, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.PAGE_TRANSLATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
    }

    private val translateListener = object : TranslateSession.Listener {
        override fun onTranslateState(request: Long, state: TranslateSession.State) {
            if (searchTarget == SEARCH_SELECTION) {
                val bar = selectionActionBar ?: return
                when (state) {
                    TranslateSession.State.Loading -> bar.showTranslationStatus(getString(R.string.translate_loading))
                    TranslateSession.State.Translating -> bar.showTranslationStatus(getString(R.string.translate_working))
                    is TranslateSession.State.Failed -> bar.showTranslationStatus(state.message, state.needsModels)
                    is TranslateSession.State.Done -> {
                        if (!inputSession || state.target != translateTarget() || state.target != translateTargetField) return
                        bar.showTranslationResult(state.text)
                    }
                }
                return
            }
            val bar = translateBar ?: return
            if (searchTarget != SEARCH_TRANSLATE) return
            when (state) {
                TranslateSession.State.Loading -> bar.showStatus(getString(R.string.translate_loading))
                TranslateSession.State.Translating -> bar.showStatus(getString(R.string.translate_working))
                is TranslateSession.State.Failed -> bar.showStatus(state.message, state.needsModels)
                is TranslateSession.State.Done -> {
                    // Only the field the panel was opened in, in the same input session.
                    if (!inputSession || state.target != translateTarget() || state.target != translateTargetField || translateBlocked() != null) return
                    replaceTranslation(state.text)
                    val pair = translateDirectionLabel(translatePair.source, translatePair.target)
                    bar.showStatus(if (state.text.isEmpty()) "" else getString(R.string.translate_ready, pair))
                }
            }
        }
    }

    private val selectionActionListener = object : SelectionActionBar.Listener {
        override fun onSelectionActionClose() = endSelectionActions()
        override fun onSelectionTranslatePair(pair: LanguagePair) {
            translatePair = pair
            prefs.edit().putString(PREF_TRANSLATE_PAIR, pair.serialize()).apply()
            val snap = selectionSnapshot ?: return
            val target = translateTargetField ?: return
            if (translateBlocked() != null) {
                selectionActionBar?.showTranslationStatus(translateBlocked()!!)
                return
            }
            if (translateSession == null) translateSession = TranslateSession(applicationContext, translateListener)
            translateSession?.request(target, snap.original, pair)
        }
        override fun onSelectionTranslateModels() {
            endSelectionActions()
            startActivity(Intent(this@UnsignedKeyboardService, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.PAGE_TRANSLATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        override fun onSelectionReplace(proposed: String) {
            val snap = selectionSnapshot ?: return
            val ic = currentInputConnection ?: return
            if (!SelectionActionPolicy.selectionMatches(ic.getSelectedText(0), snap)) {
                endSelectionActions()
                return
            }
            ic.commitText(proposed, 1)
            endSelectionActions()
        }
        override fun onSelectionInsertAfter(proposed: String) {
            val snap = selectionSnapshot ?: return
            val ic = currentInputConnection ?: return
            if (!SelectionActionPolicy.selectionMatches(ic.getSelectedText(0), snap)) {
                endSelectionActions()
                return
            }
            ic.commitText(SelectionActionPolicy.insertAfterText(snap.original, proposed), 1)
            endSelectionActions()
        }
        override fun onSelectionSaveMemory(text: String) {
            if (!incognito) {
                val scopeKey = LanguageMemory.scopeKey(inputMethod?.personalWordScope)
                runCatching {
                    val updated = LanguageMemory.upsert(prefs.getString(PREF_LANGUAGE_MEMORY, null), scopeKey, "", text)
                    prefs.edit().putString(PREF_LANGUAGE_MEMORY, updated).apply()
                }
            }
            endSelectionActions()
        }
    }

    private fun startSelectionActions() {
        val blocked = SelectionActionPolicy.blockedReason(currentInputEditorInfo?.inputType ?: InputType.TYPE_NULL, inputSession)
        if (blocked != null) return
        val ic = currentInputConnection ?: return
        val selected = SelectionActionPolicy.extractSelection(ic.getSelectedText(0)) ?: return
        hidePanel()
        finishComposing()
        resetWordContext()
        pendingUndo = null
        selectionSnapshot = SelectionSnapshot(selected, selectionStart, selectionEnd)
        translatePair = LanguagePair.initial(prefs.getString(PREF_TRANSLATE_PAIR, null), inputMethod?.language)
        translateTargetField = translateTarget()
        startSearch(SEARCH_SELECTION)
        selectionActionBar?.open(selected, translatePair, incognito)
    }

    private fun endSelectionActions() {
        if (searchTarget != SEARCH_SELECTION) return
        translateSession?.release()
        selectionSnapshot = null
        translateTargetField = null
        searchTarget = null
        if (overlayState.isBar) overlayState = OverlayState.Keyboard
        searchTyped.clear()
        searchDirectContext = ""
        searchFrame.visibility = View.GONE
        keyboardView.setStripSuppressed(false)
    }

    private fun startTranslate() {
        hidePanel()
        // A word being composed in the field stays as typed; the bar starts a fresh context.
        finishComposing()
        resetWordContext()
        pendingUndo = null
        val blocked = translateBlocked()
        translateWords.clear()
        translatePair = LanguagePair.initial(prefs.getString(PREF_TRANSLATE_PAIR, null), inputMethod?.language)
        startSearch(SEARCH_TRANSLATE)
        val bar = translateBar ?: return
        bar.setPair(translatePair)
        translateInserted = ""
        translateTargetField = translateTarget()
        if (blocked != null) { bar.showStatus(blocked); return }
        if (translateSession == null) translateSession = TranslateSession(applicationContext, translateListener)
        // Load the model while the user starts typing.
        requestTranslation()
    }

    private fun updateTranslate() {
        val bar = translateBar ?: return
        bar.showInput(searchQuery)
        translateHandler.removeCallbacks(translateNow)
        translateHandler.postDelayed(translateNow, TRANSLATE_DEBOUNCE_MS)
    }

    private fun requestTranslation() {
        if (searchTarget != SEARCH_TRANSLATE || translateBlocked() != null) return
        val target = translateTargetField ?: return
        translateSession?.request(target, searchQuery, translatePair)
    }

    /** Swap the panel's previous translation for [text]; never touches text the user moved away from. */
    private fun replaceTranslation(text: String) {
        val ic = currentInputConnection ?: return
        if (text == translateInserted) return
        val previous = previousTranslationLength(ic.getTextBeforeCursor(translateInserted.length, 0), translateInserted)
        ic.beginBatchEdit()
        if (previous != null && previous > 0) ic.deleteSurroundingText(previous, 0)
        if (text.isNotEmpty()) ic.commitText(text, 1)
        ic.endBatchEdit()
        translateInserted = text
    }

    /** Close the panel: the inserted translation stays, the model is freed, pending work is dropped. */
    private fun endTranslate() {
        translateHandler.removeCallbacks(translateNow)
        if (searchTarget != SEARCH_TRANSLATE) return
        translateSession?.release()
        translateInserted = ""
        translateTargetField = null
        searchTarget = null
        if (overlayState.isBar) overlayState = OverlayState.Keyboard
        searchTyped.clear()
        searchDirectContext = ""
        searchFrame.visibility = View.GONE
        keyboardView.setStripSuppressed(false)
    }

    private fun enabledInputMethods(): List<InputMethodInfo> {
        val all = PackRepository.typingMethods()
        val enabled = prefs.getStringSet(PREF_ENABLED, null) ?: return all
        return all.filter { it.id in enabled }.ifEmpty { all }
    }

    /** Switch to an input method, falling back to the first enabled one. */
    private fun activate(id: String?, remember: Boolean = true) {
        clearSwipe()
        resetDirectContext()
        pendingUndo = null
        if (editorLayout != null) return
        resetWordContext()
        finishComposing()
        val enabled = enabledInputMethods()
        val im = enabled.firstOrNull { it.id == id } ?: enabled.firstOrNull() ?: return
        val imLayout = PackRepository.layout(im.layoutId) ?: return

        inputMethod = im
        secondaryMethod = prefs.getString(PREF_SECONDARY_LANGUAGE, null)?.let { id ->
            PackRepository.typingMethods().firstOrNull { it.id == id && it.language != im.language }
        }
        layout = imLayout
        personalWords = im.personalWordScope?.takeIf { suggestionsEnabled }?.let { scope ->
            runCatching { personalDictionary().words(scope) }.getOrDefault(emptyList())
        }.orEmpty()
        val learned = im.personalWordScope?.takeIf { learningEnabled && im.transliterationId != null }?.let { scope ->
            runCatching { learnedWords().words(scope) }.getOrDefault(emptyList())
        }.orEmpty()
        Engine.setPersonalWords(im.transliterationId.orEmpty(), if (im.transliterationId == null) emptyArray() else (personalWords + learned).distinct().toTypedArray())
        alphabet = im.transliterationId
            ?.takeIf { imLayout.input == LayoutInput.LATIN }
            ?.let { Engine.inputAlphabet(it) }
            .orEmpty()
        if (remember && !incognito && !im.fallback) prefs.edit().putString(PREF_INPUT_METHOD, im.id).apply()

        keyboardView.setInputMethods(enabled, im.id)
        keyboardView.setLayout(withDigitKeys(imLayout).withEmojiKey(prefs.getBoolean(PREF_EMOJI_KEY, true))
            .withArrowRow(prefs.getBoolean(PREF_ARROW_ROW, false)), im.shortLabel)
        updateSuggestionUi()
        updateShiftState()
    }

    private fun withDigitKeys(layout: KeyboardLayout): KeyboardLayout =
        if (layout.role.isPad) layout else {
            layout.withDigits(prefs.getBoolean(PREF_NUMBER_ROW, false), prefs.getBoolean(PREF_DIGIT_HINTS, true))
        }

    private val autoCaps
        get() = editorLayout == null && prefs.getBoolean(PREF_AUTO_CAPS, true) &&
            styleUsesAutoCaps(layout?.input == LayoutInput.LATIN, inputMethod?.transliterationId != null)

    private fun updateShiftState() {
        if (!::keyboardView.isInitialized || composing.isNotEmpty()) return
        val before = if (autoCaps && capsMode != 0) {
            currentInputConnection?.getTextBeforeCursor(CAPS_CONTEXT, 0)?.toString()
        } else null
        keyboardView.setAutoShift(before != null && Engine.autoCapitalize(before, capsMode))
    }

    /** Fixes a listed word (English `i` → `I`) as it ends. */
    private fun capitalizeEndedWord(ic: InputConnection) {
        val words = inputMethod?.capitalizedWords.orEmpty()
        if (words.isEmpty() || !autoCaps) return
        val before = ic.getTextBeforeCursor(CAPS_CONTEXT, 0)?.toString() ?: return
        val fix = Engine.capitalizedWord(before, before.length < CAPS_CONTEXT, words.toTypedArray())
            ?.let(::JSONObject) ?: return
        val length = fix.getInt("length")
        val text = fix.getString("text")
        if (composing.isNotEmpty()) {
            if (length > composing.length) return
            composing.setLength(composing.length - length)
            composing.append(text)
            ic.setComposingText(composing, 1)
        } else if (ic.deleteSurroundingText(length, 0)) {
            ic.commitText(text, 1)
        }
    }

    private fun switchToNext() {
        val enabled = enabledInputMethods()
        if (enabled.isEmpty()) return
        val index = enabled.indexOfFirst { it.id == inputMethod?.id }
        activate(enabled[(index + 1) % enabled.size].id)
    }

    private fun typeText(text: String, afterConsonant: String?) {
        if (searchTarget != null) return searchType(text, afterConsonant)
        pendingUndo = null
        val ic = currentInputConnection ?: return
        gestureSuffix?.let { suffix ->
            if (text.firstOrNull()?.isLetterOrDigit() == true && ic.getTextBeforeCursor(suffix.length, 0)?.toString() == suffix) ic.commitText(" ", 1)
            clearSwipe()
            setCandidates(emptyList())
        }
        lastSpaceAt = 0
        if (editorLayout == null && layout?.hasTransforms == true && layout?.input == LayoutInput.DIRECT) {
            finishComposing()
            punctuationTyped = false
            transformDirect(ic, text, false)
            return
        }
        if (punctuationTyped && editorLayout == null && prefs.getBoolean(PREF_AUTOSPACE, false)) {
            val before = ic.getTextBeforeCursor(2, 0)?.toString()
            if (before != null && Engine.autospaceAfterPunctuation(inputMethod?.id.orEmpty(), before, text)) ic.commitText(" ", 1)
        }
        punctuationTyped = false
        if (editorLayout != null) {
            ic.commitText(text, 1)
            return
        }
        if (expectedCursor >= 0 && !withinWordContext(ic)) resetWordContext()
        val transliteration = inputMethod?.transliterationId

        val hasComposition = composing.isNotEmpty()
        val canTransliterate = transliteration != null && acceptsTransliteration(text, alphabet, hasComposition)
        val startsOrContinuesEnglish = (hasEnglishSuggestions || (english && secondaryMethod != null)) && suggestionsEnabled && Engine.acceptsLatinComposition(text, hasComposition)
        if (canTransliterate || startsOrContinuesEnglish) {
            composing.append(text)
            showComposing(ic)
            if (previousWord != null) updateWordCursor(ic)
            return
        }

        punctuationTyped = endsWord(text)
        if (punctuationTyped) resetWordContext()
        if (punctuationTyped) capitalizeEndedWord(ic)
        finishComposing()
        val current = layout
        if (afterConsonant != null && current != null && current.input == LayoutInput.DIRECT) {
            val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
            if (before.isNotEmpty() && before in current.consonants) {
                commitDirect(ic, afterConsonant)
                return
            }
        }
        commitDirect(ic, text)
    }

    private fun commitDirect(ic: InputConnection, text: String) {
        if (!ic.commitText(text, 1)) { resetWordContext(); return }
        if (!suggestionsEnabled || inputMethod?.transliterationId != null) return
        val scope = inputMethod?.personalWordScope ?: return
        val joined = directWord + text
        if (learnedKey(scope, joined) == null) resetWordContext() else {
            directWord = joined
            updateWordCursor(ic)
        }
    }

    private fun transformDirect(ic: InputConnection, text: String, backspace: Boolean) {
        val current = layout ?: return
        val cursor = ic.snapshot()
        val selected = cursor != null && cursor.start != cursor.end
        if (selected || cursor == null || cursor.start != directCursor) resetDirectContext()
        val before = if (selected) "" else ic.getTextBeforeCursor(512, 0)?.toString()
        if (before == null) { resetDirectContext(); return }
        val edit = runCatching { JSONObject(Engine.directEdit(current.id, before, directContext, text, backspace)) }.getOrElse { resetDirectContext(); return }
        val deleted = edit.getInt("delete_utf16")
        val inserted = edit.getString("text")
        ic.beginBatchEdit()
        val success = try {
            (deleted == 0 || ic.deleteSurroundingText(deleted, 0)) && ic.commitText(inserted, 1)
        } finally { ic.endBatchEdit() }
        if (!success) { resetDirectContext(); resetWordContext(); return }
        directContext = edit.getString("context")
        directCursor = ic.snapshot()?.takeIf { it.start == it.end }?.start ?: -1
        if (directCursor < 0) resetDirectContext()
        if (suggestionsEnabled && !backspace) {
            val joined = directWord.dropLast(deleted.coerceAtMost(directWord.length)) + inserted
            val scope = inputMethod?.personalWordScope
            if (scope != null && learnedKey(scope, joined) != null) {
                directWord = joined
                updateWordCursor(ic)
            } else resetWordContext()
        }
    }

    private fun delete() {
        gestureSuffix?.let { suffix ->
            val ic = currentInputConnection
            clearSwipe()
            setCandidates(emptyList())
            if (ic != null && withinWordContext(ic) && ic.getSelectedText(0).isNullOrEmpty() && ic.getTextBeforeCursor(suffix.length, 0)?.toString() == suffix) {
                ic.deleteSurroundingText(suffix.length, 0)
                resetWordContext()
                return
            }
        }
        if (searchTarget != null) return searchDelete(word = false)
        resetWordContext()
        val ic = currentInputConnection ?: return
        lastSpaceAt = 0
        punctuationTyped = false
        if (editorLayout == null && layout?.hasTransforms == true && layout?.input == LayoutInput.DIRECT) {
            if (!ic.getSelectedText(0).isNullOrEmpty()) { resetDirectContext(); ic.commitText("", 1) }
            else transformDirect(ic, "", true)
            return
        }
        val undo = pendingUndo
        pendingUndo = null
        if (composing.isEmpty()) setCandidates(emptyList())
        if (undo != null && undo.matches(ic.snapshot()) && ic.deleteSurroundingText(undo.insertedLength, 0)) {
            if (undo.replacement.isEmpty()) return
            ic.commitText(undo.replacement, 1)
            inputMethod?.let {
                if (rejectedCorrections.size < 128) rejectedCorrections.add(it.id to undo.replacement)
            }
            return
        }
        if (composing.isNotEmpty()) {
            composing.deleteCharAt(composing.length - 1)
            if (composing.isEmpty()) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                setCandidates(emptyList())
            } else {
                showComposing(ic)
            }
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) {
            ic.commitText("", 1)
            return
        }
        var window = 128
        while (true) {
            val before = ic.getTextBeforeCursor(window, 0)?.toString() ?: break
            if (before.isEmpty()) return
            val clipped = before.length >= window
            // A bounded editor response can start inside a surrogate pair.
            val suffix = if (clipped && Character.isLowSurrogate(before[0])) before.drop(1) else before
            val count = Engine.backspaceLength(suffix, !clipped)
            if (count > 0) {
                if (ic.deleteSurroundingText(count, 0)) return
                break
            }
            if (!clipped || window >= MAX_DELETE_CONTEXT) break
            window *= 2
        }
        // Remote/custom editors can refuse text queries or surrounding-text operations.
        if (!ic.deleteSurroundingTextInCodePoints(1, 0)) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    /** Holding Backspace long enough deletes whole words. */
    private fun deleteWord() {
        clearSwipe()
        resetDirectContext()
        if (searchTarget != null) return searchDelete(word = true)
        resetWordContext()
        pendingUndo = null
        val ic = currentInputConnection ?: return
        lastSpaceAt = 0
        punctuationTyped = false
        if (composing.isNotEmpty() || !ic.getSelectedText(0).isNullOrEmpty()) {
            composing.clear()
            ic.commitText("", 1)
            setCandidates(emptyList())
            return
        }
        val before = ic.getTextBeforeCursor(WORD_CONTEXT, 0)?.toString().orEmpty()
        val length = Engine.wordDeleteLengths(before, 1).firstOrNull()
        if (length == null || !ic.deleteSurroundingText(length, 0)) delete()
    }

    private fun selectWordsBack(words: Int) {
        resetDirectContext()
        if (searchTarget != null) return
        resetWordContext()
        pendingUndo = null
        val ic = currentInputConnection ?: return
        if (swipeAnchor < 0) {
            finishComposing()
            if (selectionStart < 0) return
            swipeAnchor = selectionStart
            val before = ic.getTextBeforeCursor(WORD_CONTEXT, 0)?.toString().orEmpty()
            swipeLengths = Engine.wordDeleteLengths(before, MAX_SWIPE_WORDS)
        }
        swipeSelected = if (words == 0 || swipeLengths.isEmpty()) 0 else swipeLengths[minOf(words, swipeLengths.size) - 1]
        ic.setSelection(swipeAnchor - swipeSelected, swipeAnchor)
    }

    private fun moveCursor(graphemes: Int) {
        resetDirectContext()
        if (searchTarget != null) return
        resetWordContext()
        pendingUndo = null
        val ic = currentInputConnection ?: return
        finishComposing()
        if (slideCursor < 0) slideCursor = if (graphemes < 0) selectionStart else selectionEnd
        if (slideCursor < 0 || graphemes == 0) return
        val count = abs(graphemes)
        val window = count * 16 + 32
        val units = if (graphemes < 0) {
            -Engine.graphemeLength(ic.getTextBeforeCursor(window, 0)?.toString().orEmpty(), false, count)
        } else {
            Engine.graphemeLength(ic.getTextAfterCursor(window, 0)?.toString().orEmpty(), true, count)
        }
        if (units == 0) return
        slideCursor += units
        ic.setSelection(slideCursor, slideCursor)
    }

    private fun endWordSelection(delete: Boolean) {
        val ic = currentInputConnection
        if (ic != null && swipeAnchor >= 0) {
            if (delete && swipeSelected > 0) ic.commitText("", 1) else ic.setSelection(swipeAnchor, swipeAnchor)
        }
        swipeAnchor = -1
        swipeSelected = 0
    }

    /** Phonetic input shows its best transliteration. English stays verbatim until a tap. */
    private fun showComposing(ic: InputConnection) {
        val im = inputMethod ?: return
        val typed = composing.toString()
        val scopedWords = im.personalWordScope
        val learned = if (learningEnabled && scopedWords != null && english) {
            runCatching { learnedWords().words(scopedWords) }.getOrDefault(emptyList())
        } else emptyList()
        val list = when {
            !suggestionsEnabled -> emptyList()
            english -> mergePersonalCandidates(
                JSONArray(Engine.latinCompose(im.id, typed, CANDIDATE_LIMIT)).let { json -> (0 until json.length()).map(json::getString) },
                englishPersonalCandidates(typed, personalWords + learned), CANDIDATE_LIMIT, ignoreCase = true
            )
            else -> {
                val json = JSONArray(Engine.candidates(im.id, typed, CANDIDATE_LIMIT))
                val base = (0 until json.length()).map { json.getJSONObject(it).getString("text") }
                val scheme = im.transliterationId
                if (scheme == null || personalWords.isEmpty()) base else {
                    val personal = JSONArray(Engine.personalCandidates(scheme, typed, CANDIDATE_LIMIT))
                    mergePersonalCandidates(base, (0 until personal.length()).map(personal::getString), CANDIDATE_LIMIT)
                }
            }
        }
        val memoryEntries = if (suggestionsEnabled) LanguageMemory.decode(prefs.getString(PREF_LANGUAGE_MEMORY, null)) else emptyList()
        val memoryMatches = if (suggestionsEnabled) LanguageMemory.matches(memoryEntries, scopedWords, typed, 2) else emptyList()
        val allowed = (memoryMatches + list).distinct().filterNot { blocked(im, it) }
        val shown = if (english) typed else (allowed.firstOrNull()
            ?: im.transliterationId?.let { Engine.transliterate(it, typed) }
            ?: typed)
        val secondary = secondaryMethod?.takeIf { suggestionsEnabled && typed.length in 2..24 }
        val otherWords = secondary?.let { other ->
            val phonetic = other.transliterationId != null
            val json = JSONArray(if (phonetic) Engine.candidates(other.id, typed, 6) else Engine.latinPredictions(other.id, typed, 6))
            (0 until json.length()).mapNotNull { index ->
                if (!phonetic) json.getString(index) else json.getJSONObject(index).let {
                    it.getString("text").takeUnless { _ -> it.getString("kind") == "latin" }
                }
            }.filter { it !in allowed && !blocked(other, it) }.distinct().take(2)
        }.orEmpty()
        val words = (allowed.take(2) + otherWords + allowed.drop(2)).take(CANDIDATE_LIMIT)
        val emoji = emojiFor(im, shown).filter { it !in words }
        setCandidates((words.take(1) + emoji + words.drop(1)).take(CANDIDATE_LIMIT),
            if (secondary == null) emptyMap() else otherWords.associateWith { secondary })
        emojiCandidates = emoji.toSet()
        displayedComposition = shown
        ic.setComposingText(shown, 1)
    }

    /** Emoji for a whole word in the style's language, never in private fields (suggestions are off there). */
    private fun emojiFor(im: InputMethodInfo, word: String): List<String> {
        if (!suggestionsEnabled || !prefs.getBoolean(PREF_EMOJI_SUGGESTIONS, true)) return emptyList()
        val language = im.language ?: return emptyList()
        val json = JSONArray(Engine.emojiSuggestions(language, word, 2))
        return (0 until json.length()).map(json::getString).filter(EmojiCatalog::canRender)
    }

    private var emojiCandidates: Set<String> = emptySet()

    private fun setCandidates(list: List<String>, sources: Map<String, InputMethodInfo> = emptyMap()) {
        emojiCandidates = emptySet()
        predictionSuffix = null
        candidateSources = sources
        candidates = list
        hardwareChoice = -1
        if (::keyboardView.isInitialized) keyboardView.setCandidates(list)
        updateHardwareStrip()
    }

    /** Commits a candidate from the strip, followed by a space. */
    private fun pickCandidate(index: Int) {
        if (searchTarget != null) return
        pendingUndo = null
        if (!suggestionsEnabled) return
        val ic = currentInputConnection ?: return
        val text = candidates.getOrNull(index) ?: return
        gestureSuffix?.let { suffix ->
            if (!withinWordContext(ic) || !ic.getSelectedText(0).isNullOrEmpty() || ic.getTextBeforeCursor(suffix.length, 0)?.toString() != suffix) { clearSwipe(); return }
            if (ic.deleteSurroundingText(suffix.length, 0) && ic.commitText(text, 1)) {
                gestureSuffix = text
                updateWordCursor(ic)
            } else { clearSwipe(); setCandidates(emptyList()) }
            return
        }
        val method = candidateSources[text] ?: inputMethod ?: return
        if (blocked(method, text)) return
        if (composing.isEmpty()) {
            val suffix = predictionSuffix ?: return
            if (!ic.getSelectedText(0).isNullOrEmpty() || ic.getTextBeforeCursor(suffix.length, 0)?.toString() != suffix) return
        }
        if (text in emojiCandidates && composing.isNotEmpty()) {
            // The word stays as typed and the emoji follows it.
            commitWithSeparator(" ")
            setCandidates(emptyList())
            resetWordContext()
            ic.commitText("$text ", 1)
            return
        }
        if (method.id != inputMethod?.id) resetWordContext()
        composing.clear()
        setCandidates(emptyList())
        if (ic.commitText("$text ", 1)) wordCommitted(text, method = method)
        if (method.id != inputMethod?.id) resetWordContext()
    }

    private fun blocked(im: InputMethodInfo, word: String, forLearning: Boolean = false): Boolean =
        blockKey(word) in blockWords(prefs.getString(PREF_BLOCKED_WORDS, "").orEmpty()) ||
            Engine.isBlockedWord(im.id, word, forLearning || prefs.getBoolean(PREF_BLOCK_OFFENSIVE, true))

    private fun wordCommitted(word: String, learn: Boolean = true, method: InputMethodInfo? = inputMethod) {
        val im = method ?: return
        if (!suggestionsEnabled) return
        val scope = im.personalWordScope ?: return
        val key = learnedKey(scope, word)
        if (key == null || blocked(im, word)) { resetWordContext(); return }
        val store = learnedWords()
        val record = learningEnabled && learn && !blocked(im, word, forLearning = true)
        if (record) runCatching { store.record(scope, previousWord?.takeUnless { blocked(im, it, forLearning = true) }, key) }
        previousWord = key.takeIf { record }
        directWord = ""
        currentInputConnection?.let(::updateWordCursor)
        val emoji = emojiFor(im, word)
        val predictions = if (!prefs.getBoolean(PREF_NEXT_WORD, true)) emptyList() else {
            val pairs = if (learningEnabled) runCatching { store.followers(scope, key) }.getOrDefault(emptyList()) else emptyList()
            val local = JSONArray().apply { pairs.forEach { (next, count) -> put(JSONArray().put(next).put(count)) } }
            val json = JSONArray(Engine.nextWords(im.id, word, local.toString(), CANDIDATE_LIMIT * 4))
            (0 until json.length()).asSequence().map(json::getString)
                .filterNot { blocked(im, it) }.take(CANDIDATE_LIMIT).toList()
        }
        val shown = (emoji + predictions).take(CANDIDATE_LIMIT)
        setCandidates(shown, if (im.id == inputMethod?.id) emptyMap() else predictions.associateWith { im })
        if (candidates.isNotEmpty()) predictionSuffix = "$word "
    }

    private fun finishComposing() {
        if (composing.isNotEmpty()) {
            currentInputConnection?.finishComposingText()
            composing.clear()
        }
        setCandidates(emptyList())
    }

    /** A second space soon after the first, right after a word, types the style's full stop. */
    private fun space(physical: Boolean = false) {
        clearSwipe()
        resetDirectContext()
        if (searchTarget != null) return searchType(" ", null)
        pendingUndo = null
        val ic = currentInputConnection ?: return
        punctuationTyped = false
        val now = SystemClock.uptimeMillis()
        val doubled = !physical && composing.isEmpty() && now - lastSpaceAt < DOUBLE_SPACE_MS
        lastSpaceAt = now
        if (doubled && editorLayout == null && prefs.getBoolean(PREF_DOUBLE_SPACE, true)) {
            val before = ic.getTextBeforeCursor(CAPS_CONTEXT, 0)?.toString()
            if (before != null && Engine.doubleSpaceFullStop(before) && ic.deleteSurroundingText(1, 0)) {
                resetWordContext()
                setCandidates(emptyList())
                ic.commitText(inputMethod?.fullStop.orEmpty().ifEmpty { "." } + " ", 1)
                lastSpaceAt = 0
                return
            }
        }
        if (expectedCursor >= 0 && !withinWordContext(ic)) resetWordContext()
        val typed = composing.toString()
        val im = inputMethod
        if (suggestionsEnabled && typed.isNotEmpty() && im != null) {
            val memoryEntries = LanguageMemory.decode(prefs.getString(PREF_LANGUAGE_MEMORY, null))
            val memoryPreferred = LanguageMemory.exactPreferred(memoryEntries, im.personalWordScope, typed)
            if (memoryPreferred != null && memoryPreferred != displayedComposition && !blocked(im, memoryPreferred)) {
                val before = ic.snapshot()
                val old = displayedComposition
                val inserted = "$memoryPreferred "
                composing.clear()
                setCandidates(emptyList())
                if (ic.commitText(inserted, 1)) {
                    pendingUndo = VerifiedEdit.create(before, ic.snapshot(), old, inserted, old)
                    wordCommitted(memoryPreferred, learn = false)
                }
                return
            }
            val protectedByMemory = LanguageMemory.isProtected(memoryEntries, im.personalWordScope, typed) ||
                LanguageMemory.isProtected(memoryEntries, im.personalWordScope, displayedComposition)
            if (!protectedByMemory && prefs.getBoolean(PREF_AUTOCORRECT, true) && personalWords.none { it.equals(typed, true) }) {
                val correction = if (english) Engine.latinCorrection(im.id, typed)
                    else Engine.phoneticCorrection(im.id, typed)
                if (correction != null && !blocked(im, correction) && !blocked(im, typed) &&
                    (im.id to displayedComposition) !in rejectedCorrections) {
                    val before = ic.snapshot()
                    val old = displayedComposition
                    val inserted = "$correction "
                    composing.clear()
                    setCandidates(emptyList())
                    if (ic.commitText(inserted, 1)) {
                        pendingUndo = VerifiedEdit.create(before, ic.snapshot(), old, inserted, old)
                        wordCommitted(correction, learn = false)
                    }
                    return
                }
            }
        }
        commitWithSeparator(" ")
    }

    private fun commitWithSeparator(separator: String) {
        val ic = currentInputConnection ?: return
        val word = displayedComposition.takeIf { composing.isNotEmpty() }
            ?: directWord.takeIf { it.isNotEmpty() && withinWordContext(ic) &&
                ic.getTextBeforeCursor(it.length, 0)?.toString() == it }
        capitalizeEndedWord(ic)
        finishComposing()
        if (ic.commitText(separator, 1) && word != null) wordCommitted(word) else resetWordContext()
    }

    private fun enter() {
        clearSwipe()
        resetDirectContext()
        if (searchTarget != null) return closeSearch()
        resetWordContext()
        pendingUndo = null
        val ic: InputConnection = currentInputConnection ?: return
        lastSpaceAt = 0
        punctuationTyped = false
        capitalizeEndedWord(ic)
        finishComposing()
        val editorAction = action
        if (editorAction != null) ic.performEditorAction(editorAction.id) else ic.commitText("\n", 1)
    }

    companion object {
        const val PREF_INPUT_METHOD = "input_method"
        const val PREF_ENABLED = "enabled_input_methods"
        const val PREF_SUGGESTIONS = "suggestions"
        private const val CANDIDATE_LIMIT = 8
        private const val MAX_DELETE_CONTEXT = 4096
        private const val CAPS_CONTEXT = 64
        private const val WORD_CONTEXT = 1024
        private const val MAX_SWIPE_WORDS = 64
        private const val DOUBLE_SPACE_MS = 1100L
        private const val MAX_EXTRACT = 100_000
        private const val SEARCH_EMOJI = "emoji"
        private const val SEARCH_CLIPBOARD = "clipboard"
        private const val SEARCH_TRANSLATE = "translate"
        private const val SEARCH_WORDSTYLE = "wordstyle"
        private const val SEARCH_SELECTION = "selection"
        /** Pause in typing before the panel's text is translated again. */
        private const val TRANSLATE_DEBOUNCE_MS = 300L
    }
}
