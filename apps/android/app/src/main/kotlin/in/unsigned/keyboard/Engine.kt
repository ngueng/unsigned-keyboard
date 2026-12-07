package `in`.unsigned.keyboard

/** The Rust engine. Packs are validated there, so every platform accepts the same files. */
object Engine {
    init {
        System.loadLibrary("transliterator")
    }

    external fun validateRestore(packs: Array<ByteArray>, state: String): String
    external fun reset()
    external fun addBundled(bytes: ByteArray, removable: Boolean): String
    external fun addImported(bytes: ByteArray): String
    external fun setState(json: String)
    external fun state(): String
    external fun rebuild()
    external fun dependents(id: String): String
    external fun setDisabled(id: String, disabled: Boolean)
    external fun removePack(id: String): String
    external fun restorePack(id: String)
    external fun planImport(bytes: ByteArray): String
    external fun importPacks(bytes: ByteArray, confirmed: Boolean): String
    external fun importedBytes(id: String): ByteArray?
    /** Stream-verifies a speech model pack file; JSON with its manifest and stored model region. */
    external fun speechPack(path: String): String
    /** Stream-verifies a sign-language model pack file; JSON with manifest, options, labels and model region. */
    external fun signPack(path: String): String
    /** Stream-verifies a translation model pack file; JSON with manifest, directions and file regions. */
    external fun translationPack(path: String): String
    /** IndicTrans2 model input for [text] (JSON); throws IllegalArgumentException for unsupported pairs. */
    external fun translationPrepare(text: String, source: String, target: String): String
    /** Translated text from [outputs], one raw engine output per prepared segment. */
    external fun translationFinish(prepared: String, outputs: Array<String>): String
    external fun inputMethodJson(id: String): String?
    external fun layout(id: String): String?
    /** UTF-16 suffix replacement + opaque editor-local context; discard context on caret/editor changes. */
    external fun directEdit(id: String, before: String, context: String, input: String, backspace: Boolean): String
    external fun gesture(id: String, request: String): String
    external fun layoutForRole(role: String): String?
    external fun theme(appearance: String): String?
    external fun acceptsLatinComposition(text: String, composing: Boolean): Boolean
    external fun latinCompose(id: String, typed: String, limit: Int): String
    external fun spell(locale: String, text: String, limit: Int): String

    external fun listPacks(): String

    external fun packJson(id: String): String?


    external fun transliterate(transliterationId: String, input: String): String

    external fun inputAlphabet(transliterationId: String): String

    external fun backspaceLength(before: String, complete: Boolean): Int

    /** [mode]: 0 none, 1 characters, 2 words, 3 sentences. */
    external fun autoCapitalize(before: String, mode: Int): Boolean
    /** JSON {length, text} replacing the word that ends [before], or null. */
    external fun capitalizedWord(before: String, complete: Boolean, words: Array<String>): String?
    /** Whether a second space after [before] becomes a full stop. */
    external fun doubleSpaceFullStop(before: String): Boolean
    /** Whether [next] should be typed after a space because [before] ends with punctuation. */
    external fun autospaceAfterPunctuation(inputMethodId: String, before: String, next: String): Boolean
    /** UTF-16 lengths of up to [limit] successive word deletions back from the end of [before]. */
    external fun wordDeleteLengths(before: String, limit: Int): IntArray
    /** UTF-16 units of [count] grapheme clusters at the start of [text] ([forward]) or at its end. */
    external fun graphemeLength(text: String, forward: Boolean, count: Int): Int

    /** Ranked candidates as a JSON array of {text, kind}; the first is what space commits. */
    external fun candidates(inputMethodId: String, input: String, limit: Int): String

    external fun latinCorrection(inputMethodId: String, typed: String): String?
    external fun phoneticCorrection(inputMethodId: String, typed: String): String?

    external fun nextWords(inputMethodId: String, previous: String, learned: String, limit: Int): String

    external fun isBlockedWord(inputMethodId: String, word: String, blockOffensive: Boolean): Boolean

    external fun preferAdjacentLetter(inputMethodId: String, prefix: String, primary: Int, alternate: Int): Boolean

    external fun latinPredictions(inputMethodId: String, typed: String, limit: Int): String

    /** JSON {"groups":[{"id","emoji":[{"e","n","t"}]}]}: Unicode emoji with names in [language] or English. */
    external fun emojiCatalog(language: String): String
    /** JSON array of emoji matching a search query in any bundled language. */
    external fun emojiSearch(query: String, limit: Int): String
    /** JSON array of emoji for a whole typed word in [language]. */
    external fun emojiSuggestions(language: String, word: String, limit: Int): String
    /** JSON [{"id","items":[...]}]. */
    external fun kaomojiCatalog(): String

    /** Applies [op] (add, pin, unpin, remove, clear, expire) to a clipboard history JSON. */
    external fun clipboardEdit(state: String, op: String, text: String, now: Long, maxAgeMs: Long): String
    /** JSON array of {text, time, pinned} matching [query], pinned first. */
    external fun clipboardSearch(state: String, query: String): String

    external fun setPersonalWords(schemeId: String, words: Array<String>)
    external fun personalCandidates(schemeId: String, input: String, limit: Int): String
}
