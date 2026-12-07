//! Pack format for Unsigned Keyboard (format version 2).
//!
//! A pack is one ZIP file: a small `pack.json` manifest (our format) plus payload files in their
//! upstream formats. The manifest names the pack (reverse-DNS `id`, SemVer `version`), says what
//! it is for (BCP 47 `language`, ISO 15924 `script`), under which licence (SPDX expression), what
//! it needs (`requires`: id + SemVer range) and lists every payload file with its SHA-256.
//!
//! | kind | payload | format |
//! |---|---|---|
//! | `keyboard_layout` | `layout.xml` | CLDR Keyboard 3.0 (UTS #35 Part 7) + manifest frame keys |
//! | `transliteration` | `scheme.json` | ours |
//! | `input_method` | – | manifest `input_method` section |
//! | `dictionary` | `words.combined` | AOSP LatinIME combined word list |
//! | `emoji` | `emoji-test.txt` | Unicode emoji-test.txt |
//! | `emoji_annotations` | `annotations.json`, `annotationsDerived.json` | CLDR JSON |
//! | `kaomoji` | `kaomoji.json` | ours |
//! | `cldr_data` | `numberingSystems.json`, `numbers/<lang>.json` | CLDR JSON |
//! | `theme` | `tokens.json` | W3C Design Tokens 2025.10 + Material 3 roles |
//! | `speech_to_text` | `model.bin` | whisper.cpp GGML (see [`speech`]) |
//! | `translation` | `model.bin`, `config.json`, vocabularies, `source.spm`, `target.spm` | CTranslate2 + SentencePiece (see [`translation`]) |
//!
//! This crate reads and validates packs (and writes them, for tools), so every platform accepts
//! and rejects exactly the same files.

pub mod combined;
pub mod container;
pub mod content;
pub mod emoji;
pub mod index;
pub mod layout;
pub mod literal;
pub mod model_pack;
pub mod registry_sig;
pub mod sign;
pub mod sources;
pub mod speech;
pub mod theme;
pub mod translation;

use std::collections::{HashMap, HashSet};
use std::error::Error;
use std::fmt::{Display, Formatter};

use serde::{Deserialize, Serialize};

pub use combined::{Dictionary, DictionaryFlag, DictionaryOptions, SpellingKey, WordApostrophe};
pub use content::{KaomojiCategory, KaomojiList, NumberingData};
pub use emoji::{EmojiAnnotations, EmojiCatalog, EmojiEntry, EmojiGroup};
pub use layout::{
    Composition, FrameAction, FrameKey, KeyAction, KeyboardLayout, LayoutInput, LayoutKey, LayoutOptions, LayoutPage,
    LayoutRole, LayoutRow, ShiftedKey,
};
pub use sign::{SignMode, SignOptions, SignPreprocessing, TfliteHeader};
pub use speech::{SpeechOptions, WhisperHeader};
pub use theme::{Appearance, Theme, ThemeOptions};
pub use translation::{Ct2Header, TranslationOptions};

pub const FORMAT_VERSION: u32 = 2;
pub const MANIFEST: &str = "pack.json";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidationError {
    pub path: String,
    pub message: String,
}

impl ValidationError {
    pub fn new(path: impl Into<String>, message: impl Into<String>) -> Self {
        Self { path: path.into(), message: message.into() }
    }
}

impl Display for ValidationError {
    fn fmt(&self, f: &mut Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.path, self.message)
    }
}

impl Error for ValidationError {}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Hash, PartialOrd, Ord)]
#[serde(rename_all = "snake_case")]
pub enum ResourceKind {
    KeyboardLayout,
    Transliteration,
    InputMethod,
    Dictionary,
    Emoji,
    EmojiAnnotations,
    Kaomoji,
    CldrData,
    Theme,
    SpeechToText,
    Translation,
    SignLanguage,
}

impl ResourceKind {
    /// Engine ABI this runtime supports for the kind, or `None` if it can't be loaded yet.
    pub fn supported_abi(self) -> Option<u32> {
        Some(1)
    }

    /// Payload files a pack of this kind must have.
    fn required_files(self) -> &'static [&'static str] {
        match self {
            Self::KeyboardLayout => &["layout.xml"],
            Self::Transliteration => &["scheme.json"],
            Self::Dictionary => &["words.combined"],
            Self::Emoji => &["emoji-test.txt"],
            Self::EmojiAnnotations => &["annotations.json"],
            Self::Kaomoji => &["kaomoji.json"],
            Self::CldrData => &["numberingSystems.json"],
            Self::Theme => &["tokens.json"],
            Self::SpeechToText => &[speech::MODEL_FILE],
            Self::Translation => &translation::ENGINE_FILES,
            Self::SignLanguage => &sign::ENGINE_FILES,
            Self::InputMethod => &[],
        }
    }
}

/* -------------------------------------------------------------------------------------------- */
/* Manifest                                                                                      */
/* -------------------------------------------------------------------------------------------- */

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Engine {
    /// Versioned behaviour contract for the kind. The app refuses an ABI it doesn't implement.
    pub abi: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Requirement {
    pub id: String,
    /// A SemVer range (`^1.0.0`, `>=1.2.0`).
    pub version: String,
    /// The pack works without it (an input method without its word list).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub optional: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct PackFile {
    pub path: String,
    pub sha256: String,
    pub size: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct InputMethod {
    pub name: String,
    /// One or two characters on the input-method key, such as `অ` or `EN`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub short_label: Option<String>,
    pub layout: String,
    /// For `latin` layouts: the scheme that turns Latin keys into the script.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transliteration: Option<String>,
    /// Word list for suggestions and ranking. Optional at run time.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dictionary: Option<String>,
    /// Word lists of other languages in the same script that people mix in (English words in
    /// romanized Hindi). Their words are accepted as typed, never autocorrected, and complete
    /// after the style's own words. Optional at run time.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub secondary_dictionaries: Vec<String>,
    /// Words always written with capitals (English `I`).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub capitalized_words: Vec<String>,
    /// What ends a sentence (`।`); `.` if absent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub full_stop: Option<String>,
    /// Punctuation after which a space is typed automatically. Without it: the Unicode
    /// Terminal_Punctuation characters (`. , ? ! : ; । ॥`…).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub autospace_after: Option<Vec<String>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Manifest {
    pub format_version: u32,
    pub id: String,
    pub kind: ResourceKind,
    pub version: String,
    pub name: String,
    /// BCP 47 language tag. Absent for language-neutral packs (QWERTY, themes, emoji).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    /// ISO 15924 script code of the text the pack produces or describes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub script: Option<String>,
    /// SPDX license expression.
    pub license: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub attribution: Option<String>,
    pub engine: Engine,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub requires: Vec<Requirement>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub files: Vec<PackFile>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub layout: Option<LayoutOptions>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input_method: Option<InputMethod>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dictionary: Option<DictionaryOptions>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<ThemeOptions>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub speech_to_text: Option<SpeechOptions>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub translation: Option<TranslationOptions>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sign_language: Option<SignOptions>,
}

const ISO_15924: &str = include_str!("../data/iso15924.txt");

pub fn is_iso15924(code: &str) -> bool {
    ISO_15924.lines().any(|line| line == code)
}

pub fn validate_id(id: &str, path: &str) -> Result<(), ValidationError> {
    let ok = (3..=128).contains(&id.len())
        && id.split('.').count() >= 2
        && id.split('.').all(|part| {
            !part.is_empty()
                && part.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'_')
        });
    if ok {
        Ok(())
    } else {
        Err(ValidationError::new(
            path,
            format!("{id:?} must be a reverse-DNS id (lower-case letters, digits, - and _, separated by dots)"),
        ))
    }
}

pub fn validate_language(tag: &str, path: &str) -> Result<(), ValidationError> {
    let parsed = language_tags::LanguageTag::parse(tag)
        .map_err(|e| ValidationError::new(path, format!("{tag:?} is not a well-formed BCP 47 tag: {e}")))?;
    parsed.validate().map_err(|e| ValidationError::new(path, format!("{tag:?} is not a valid BCP 47 tag: {e}")))
}

pub fn validate_license(expression: &str, path: &str) -> Result<(), ValidationError> {
    spdx::Expression::parse(expression)
        .map(|_| ())
        .map_err(|e| ValidationError::new(path, format!("{expression:?} is not an SPDX license expression: {e}")))
}

pub fn validate_version(version: &str, path: &str) -> Result<semver::Version, ValidationError> {
    semver::Version::parse(version)
        .map_err(|e| ValidationError::new(path, format!("{version:?} is not a SemVer version: {e}")))
}

fn safe_path(path: &str) -> bool {
    !path.is_empty()
        && path.len() <= 200
        && !path.starts_with('/')
        && !path.contains('\\')
        && path.split('/').all(|part| !part.is_empty() && part != "." && part != "..")
        && path != MANIFEST
}

fn non_empty(value: &str, path: &str) -> Result<(), ValidationError> {
    if value.trim().is_empty() {
        Err(ValidationError::new(path, "cannot be empty"))
    } else {
        Ok(())
    }
}

impl Manifest {
    pub fn parse(bytes: &[u8]) -> Result<Self, ValidationError> {
        let manifest: Self = serde_json::from_slice(bytes).map_err(|e| ValidationError::new(MANIFEST, format!("{e}")))?;
        manifest.validate()?;
        Ok(manifest)
    }

    pub fn validate(&self) -> Result<(), ValidationError> {
        if self.format_version != FORMAT_VERSION {
            return Err(ValidationError::new(
                "format_version",
                format!("unsupported format version {}; this app reads {FORMAT_VERSION}", self.format_version),
            ));
        }
        validate_id(&self.id, "id")?;
        validate_version(&self.version, "version")?;
        non_empty(&self.name, "name")?;
        validate_license(&self.license, "license")?;
        match self.kind.supported_abi() {
            None => {
                return Err(ValidationError::new(
                    "kind",
                    format!("{:?} packs are not supported by this version of the app yet", self.kind),
                ))
            }
            Some(abi) if abi != self.engine.abi => {
                return Err(ValidationError::new(
                    "engine.abi",
                    format!("unsupported {:?} ABI {}; this app supports {abi}", self.kind, self.engine.abi),
                ))
            }
            _ => {}
        }
        if let Some(language) = &self.language {
            validate_language(language, "language")?;
        }
        if let Some(script) = &self.script {
            if !is_iso15924(script) {
                return Err(ValidationError::new("script", format!("{script:?} is not an ISO 15924 script code")));
            }
        }
        let needs_language = matches!(
            self.kind,
            ResourceKind::Transliteration
                | ResourceKind::InputMethod
                | ResourceKind::Dictionary
                | ResourceKind::EmojiAnnotations
        );
        if needs_language && (self.language.is_none() || self.script.is_none()) {
            return Err(ValidationError::new("language", format!("{:?} packs need a language and a script", self.kind)));
        }
        if self.language.is_some() != self.script.is_some() {
            return Err(ValidationError::new("script", "language and script go together"));
        }
        let mut required_ids = HashSet::new();
        for (i, requirement) in self.requires.iter().enumerate() {
            validate_id(&requirement.id, &format!("requires[{i}].id"))?;
            semver::VersionReq::parse(&requirement.version).map_err(|e| {
                ValidationError::new(format!("requires[{i}].version"), format!("not a SemVer range: {e}"))
            })?;
            if requirement.id == self.id || !required_ids.insert(requirement.id.as_str()) {
                return Err(ValidationError::new(
                    format!("requires[{i}].id"),
                    "requirements must be unique and not the pack itself",
                ));
            }
        }
        let mut paths = HashSet::new();
        for (i, file) in self.files.iter().enumerate() {
            let fp = format!("files[{i}]");
            if !safe_path(&file.path) || !paths.insert(file.path.as_str()) {
                return Err(ValidationError::new(format!("{fp}.path"), "must be a unique relative path inside the pack"));
            }
            if file.sha256.len() != 64 || !file.sha256.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            {
                return Err(ValidationError::new(format!("{fp}.sha256"), "must be 64 lower-case hex digits"));
            }
        }
        for required in self.kind.required_files() {
            if !paths.contains(required) {
                return Err(ValidationError::new("files", format!("a {:?} pack needs {required}", self.kind)));
            }
        }
        let section = |present: bool, name: &str, kind: ResourceKind| -> Result<(), ValidationError> {
            if present != (self.kind == kind) {
                return Err(ValidationError::new(
                    name,
                    format!("the {name} section belongs to {kind:?} packs only, and they need it"),
                ));
            }
            Ok(())
        };
        section(self.layout.is_some(), "layout", ResourceKind::KeyboardLayout)?;
        section(self.input_method.is_some(), "input_method", ResourceKind::InputMethod)?;
        section(self.dictionary.is_some(), "dictionary", ResourceKind::Dictionary)?;
        section(self.theme.is_some(), "theme", ResourceKind::Theme)?;
        section(self.speech_to_text.is_some(), "speech_to_text", ResourceKind::SpeechToText)?;
        if let Some(speech) = &self.speech_to_text {
            speech.validate()?;
            // A multilingual model describes no single language/script of its own.
            if self.language.is_some() {
                return Err(ValidationError::new("language", "speech_to_text packs list languages in speech_to_text.languages"));
            }
        }
        section(self.translation.is_some(), "translation", ResourceKind::Translation)?;
        if let Some(translation) = &self.translation {
            translation.validate()?;
            if self.language.is_some() {
                return Err(ValidationError::new("language", "translation packs list languages in the translation section"));
            }
        }
        section(self.sign_language.is_some(), "sign_language", ResourceKind::SignLanguage)?;
        if let Some(sign) = &self.sign_language {
            sign.validate()?;
            if self.language.is_some() {
                return Err(ValidationError::new("language", "sign_language packs list languages in the sign_language section"));
            }
        }
        if let Some(method) = &self.input_method {
            self.validate_input_method(method)?;
        }
        if let Some(base) = self.dictionary.as_ref().and_then(|d| d.extends.as_deref()) {
            let path = "dictionary.extends";
            validate_id(base, path)?;
            if base == self.id {
                return Err(ValidationError::new(path, "a word list cannot extend itself"));
            }
            match self.requires.iter().find(|r| r.id == base) {
                Some(r) if !r.optional => {}
                Some(_) => {
                    return Err(ValidationError::new(path, format!("the requires entry for {base} must have optional: false")))
                }
                None => return Err(ValidationError::new(path, format!("{base} must also be listed in requires"))),
            }
        }
        if let Some(layout) = &self.layout {
            for (id, frame) in &layout.frame {
                non_empty(&frame.label, &format!("layout.frame.{id}.label"))?;
            }
        }
        Ok(())
    }

    fn validate_input_method(&self, method: &InputMethod) -> Result<(), ValidationError> {
        non_empty(&method.name, "input_method.name")?;
        let mut parts = vec![("layout", method.layout.as_str(), false)];
        if let Some(t) = &method.transliteration {
            parts.push(("transliteration", t, false));
        }
        if let Some(d) = &method.dictionary {
            parts.push(("dictionary", d, true));
        }
        if method.secondary_dictionaries.len() > 4 {
            return Err(ValidationError::new("input_method.secondary_dictionaries", "can list at most 4 word lists"));
        }
        let secondary: Vec<String> =
            (0..method.secondary_dictionaries.len()).map(|i| format!("secondary_dictionaries[{i}]")).collect();
        for (i, id) in method.secondary_dictionaries.iter().enumerate() {
            if method.dictionary.as_deref() == Some(id.as_str()) || method.secondary_dictionaries[..i].contains(id) {
                return Err(ValidationError::new(format!("input_method.{}", secondary[i]), "lists a word list twice"));
            }
            parts.push((secondary[i].as_str(), id, true));
        }
        for (field, id, optional) in parts {
            let path = format!("input_method.{field}");
            validate_id(id, &path)?;
            match self.requires.iter().find(|r| r.id == id) {
                Some(r) if r.optional == optional => {}
                Some(_) => {
                    return Err(ValidationError::new(
                        path,
                        format!("the requires entry for {id} must have optional: {optional}"),
                    ))
                }
                None => return Err(ValidationError::new(path, format!("{id} must also be listed in requires"))),
            }
        }
        if method.capitalized_words.len() > 64 {
            return Err(ValidationError::new("input_method.capitalized_words", "can list at most 64 words"));
        }
        for (i, word) in method.capitalized_words.iter().enumerate() {
            let path = format!("input_method.capitalized_words[{i}]");
            non_empty(word, &path)?;
            if word.chars().any(char::is_whitespace) || word.chars().count() > 32 {
                return Err(ValidationError::new(path, "must be one word of at most 32 characters"));
            }
        }
        if let Some(stop) = &method.full_stop {
            non_empty(stop, "input_method.full_stop")?;
            if stop.chars().any(char::is_whitespace) || stop.chars().count() > 4 {
                return Err(ValidationError::new(
                    "input_method.full_stop",
                    "must be at most 4 characters without spaces",
                ));
            }
        }
        for (i, mark) in method.autospace_after.iter().flatten().enumerate() {
            if mark.chars().count() != 1 || mark.chars().any(char::is_alphanumeric) {
                return Err(ValidationError::new(
                    format!("input_method.autospace_after[{i}]"),
                    "must be one punctuation character",
                ));
            }
        }
        Ok(())
    }
}

/* -------------------------------------------------------------------------------------------- */
/* Transliteration scheme (our format)                                                           */
/* -------------------------------------------------------------------------------------------- */

/// Rules that turn Latin keystrokes into a script, by category (consonants, vowels, vowel signs…)
/// so the engine can build loose readings and rank them by a dictionary.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct TransliterationSchema {
    pub consonants: HashMap<String, Vec<String>>,
    pub vowels: HashMap<String, Vec<String>>,
    pub vowel_marks: HashMap<String, Vec<String>>,
    pub special_char: HashMap<String, Vec<String>>,
    pub digits: HashMap<String, Vec<String>>,
    pub exceptions: Exceptions,
    /// Other spellings people use for an output of the categories above (`v` for व where the
    /// scheme types it `w`). Only dictionary-ranked candidates read them, at a cost; the exact
    /// transliteration never does.
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    pub loose: HashMap<String, Vec<String>>,
    /// `special_char` outputs people usually leave out when typing (the chandrabindu):
    /// dictionary-ranked candidates may add them where a listed word has them.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub optional_signs: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Exceptions {
    pub special_combinations: HashMap<String, String>,
    pub joined_consonants_before: HashMap<String, String>,
    pub joined_consonants_after: HashMap<String, String>,
    pub explicit_holonto: String,
}

impl TransliterationSchema {
    pub fn new() -> Self {
        Self {
            consonants: HashMap::new(),
            vowels: HashMap::new(),
            vowel_marks: HashMap::new(),
            special_char: HashMap::new(),
            digits: HashMap::new(),
            exceptions: Exceptions {
                special_combinations: HashMap::new(),
                joined_consonants_before: HashMap::new(),
                joined_consonants_after: HashMap::new(),
                explicit_holonto: String::new(),
            },
            loose: HashMap::new(),
            optional_signs: Vec::new(),
        }
    }

    pub fn validate(&self, path: &str) -> Result<(), ValidationError> {
        if self.consonants.is_empty() && self.vowels.is_empty() {
            return Err(ValidationError::new(path, "must define at least one consonant or vowel"));
        }
        for (name, mapping) in [
            ("consonants", &self.consonants),
            ("vowels", &self.vowels),
            ("vowel_marks", &self.vowel_marks),
            ("special_char", &self.special_char),
            ("digits", &self.digits),
        ] {
            for (output, inputs) in mapping {
                if inputs.is_empty() {
                    return Err(ValidationError::new(
                        format!("{path}.{name}.{output}"),
                        "must contain at least one input sequence",
                    ));
                }
                for (i, input) in inputs.iter().enumerate() {
                    // Empty input is permitted only for the inherent-vowel marker.
                    if input.is_empty() && !output.is_empty() {
                        return Err(ValidationError::new(
                            format!("{path}.{name}.{output}[{i}]"),
                            "input sequences cannot be empty",
                        ));
                    }
                }
            }
        }
        for (input, output) in &self.exceptions.special_combinations {
            non_empty(input, &format!("{path}.exceptions.special_combinations"))?;
            non_empty(output, &format!("{path}.exceptions.special_combinations.{input}"))?;
        }
        let categories = [&self.consonants, &self.vowels, &self.vowel_marks, &self.special_char, &self.digits];
        for (output, inputs) in &self.loose {
            let path = format!("{path}.loose.{output}");
            let known = categories.iter().any(|map| map.contains_key(output))
                || self.exceptions.special_combinations.values().any(|o| o == output);
            if !known {
                return Err(ValidationError::new(path, "is not an output of the scheme"));
            }
            if inputs.is_empty() {
                return Err(ValidationError::new(path, "must contain at least one input sequence"));
            }
            for (i, input) in inputs.iter().enumerate() {
                if input.is_empty() {
                    return Err(ValidationError::new(format!("{path}[{i}]"), "input sequences cannot be empty"));
                }
            }
        }
        for (i, sign) in self.optional_signs.iter().enumerate() {
            let path = format!("{path}.optional_signs[{i}]");
            if sign.is_empty() || !self.special_char.contains_key(sign) {
                return Err(ValidationError::new(path, "must be a special_char output"));
            }
            if self.optional_signs[..i].contains(sign) {
                return Err(ValidationError::new(path, "lists a sign twice"));
            }
        }
        Ok(())
    }

    /// Every character used in the scheme's inputs, sorted.
    pub fn input_alphabet(&self) -> Vec<char> {
        let mut chars: Vec<char> = [&self.consonants, &self.vowels, &self.vowel_marks, &self.special_char, &self.digits, &self.loose]
            .into_iter()
            .flat_map(|map| map.values().flatten())
            .chain(self.exceptions.special_combinations.keys())
            .flat_map(|input| input.chars())
            .collect();
        chars.sort_unstable();
        chars.dedup();
        chars
    }
}

impl Default for TransliterationSchema {
    fn default() -> Self {
        Self::new()
    }
}

/* -------------------------------------------------------------------------------------------- */
/* Packs                                                                                         */
/* -------------------------------------------------------------------------------------------- */

#[derive(Debug, Clone)]
pub enum Payload {
    KeyboardLayout(KeyboardLayout),
    Transliteration(Box<TransliterationSchema>),
    InputMethod(InputMethod),
    Dictionary(Dictionary),
    Emoji(EmojiCatalog),
    EmojiAnnotations(EmojiAnnotations),
    Kaomoji(KaomojiList),
    CldrData(NumberingData),
    Theme(Theme),
    /// Metadata only: the model bytes are never kept in memory by the pack store.
    SpeechToText(WhisperHeader),
    /// Metadata only, like speech models.
    Translation(Ct2Header),
    /// Metadata only, like speech models.
    SignLanguage(TfliteHeader),
}

#[derive(Debug, Clone)]
pub struct Pack {
    pub manifest: Manifest,
    pub payload: Payload,
}

/// Short description of a pack for listings and import results.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PackInfo {
    pub id: String,
    pub kind: ResourceKind,
    pub version: String,
    pub name: String,
    #[serde(default)]
    pub language: Option<String>,
    #[serde(default)]
    pub script: Option<String>,
    #[serde(default)]
    pub dependencies: Vec<String>,
}

#[derive(Debug)]
pub enum ResourceError {
    Validation(ValidationError),
    Archive(String),
}

impl Display for ResourceError {
    fn fmt(&self, f: &mut Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Validation(e) => Display::fmt(e, f),
            Self::Archive(e) => write!(f, "not a pack file: {e}"),
        }
    }
}

impl Error for ResourceError {}

impl From<ValidationError> for ResourceError {
    fn from(value: ValidationError) -> Self {
        Self::Validation(value)
    }
}

fn utf8<'a>(bytes: &'a [u8], path: &str) -> Result<&'a str, ValidationError> {
    std::str::from_utf8(bytes).map_err(|_| ValidationError::new(path, "must be UTF-8 text"))
}

impl Pack {
    /// Read a pack from a ZIP file: manifest, file hashes, payload.
    pub fn from_zip(bytes: &[u8]) -> Result<Self, ResourceError> {
        let mut files = container::read_zip(bytes)?;
        Self::from_files(|path| files.remove(path))
    }

    /// Read a pack from its files (`pack.json` and payloads), e.g. an unpacked source directory.
    /// Every file the manifest lists must exist and match its size and SHA-256.
    pub fn from_files(mut read: impl FnMut(&str) -> Option<Vec<u8>>) -> Result<Self, ResourceError> {
        let manifest_bytes = read(MANIFEST).ok_or_else(|| ValidationError::new(MANIFEST, "missing"))?;
        let manifest = Manifest::parse(&manifest_bytes)?;
        let mut files: HashMap<String, Vec<u8>> = HashMap::new();
        for file in &manifest.files {
            let bytes =
                read(&file.path).ok_or_else(|| ValidationError::new(&file.path, "listed in pack.json but missing"))?;
            let hash = container::sha256_hex(&bytes);
            if bytes.len() as u64 != file.size || hash != file.sha256 {
                return Err(ValidationError::new(
                    &file.path,
                    format!(
                        "content doesn't match pack.json (SHA-256 {hash}, {} bytes): the file is damaged or was changed",
                        bytes.len()
                    ),
                )
                .into());
            }
            files.insert(file.path.clone(), bytes);
        }
        let payload = Self::payload(&manifest, &files)?;
        Ok(Self { manifest, payload })
    }

    fn payload(manifest: &Manifest, files: &HashMap<String, Vec<u8>>) -> Result<Payload, ValidationError> {
        let file = |name: &str| files.get(name).map(Vec::as_slice);
        let required = |name: &str| file(name).expect("the manifest check makes sure required files exist");
        let text = |name: &str| utf8(required(name), name);
        Ok(match manifest.kind {
            ResourceKind::KeyboardLayout => Payload::KeyboardLayout(layout::parse_cldr(
                text("layout.xml")?,
                manifest.layout.as_ref().expect("validated"),
            )?),
            ResourceKind::Transliteration => {
                let schema: TransliterationSchema = serde_json::from_slice(required("scheme.json"))
                    .map_err(|e| ValidationError::new("scheme.json", format!("{e}")))?;
                schema.validate("scheme.json")?;
                Payload::Transliteration(Box::new(schema))
            }
            ResourceKind::InputMethod => Payload::InputMethod(manifest.input_method.clone().expect("validated")),
            ResourceKind::Dictionary => {
                let options = manifest.dictionary.as_ref().expect("validated");
                let mut dictionary = combined::parse(text("words.combined")?, options)?;
                if let Some(path) = &options.frequency_counts {
                    let counts = file(path).ok_or_else(|| ValidationError::new("dictionary.frequency_counts", "must name a hashed file in files"))?;
                    combined::apply_counts(&mut dictionary, counts, options.frequency_scale)?;
                }
                Payload::Dictionary(dictionary)
            }
            ResourceKind::Emoji => Payload::Emoji(emoji::parse_emoji_test(text("emoji-test.txt")?)?),
            ResourceKind::EmojiAnnotations => Payload::EmojiAnnotations(emoji::parse_annotations(
                required("annotations.json"),
                file("annotationsDerived.json"),
                manifest.language.as_deref().expect("validated"),
            )?),
            ResourceKind::Kaomoji => Payload::Kaomoji(content::parse_kaomoji(required("kaomoji.json"))?),
            ResourceKind::CldrData => {
                let numbers: Vec<(&str, &[u8])> = manifest
                    .files
                    .iter()
                    .filter(|f| f.path.starts_with("numbers/") && f.path.ends_with(".json"))
                    .map(|f| (f.path.as_str(), required(&f.path)))
                    .collect();
                Payload::CldrData(content::parse_numbering(required("numberingSystems.json"), &numbers)?)
            }
            ResourceKind::Theme => {
                let theme = theme::parse(required("tokens.json"))?;
                if let Some(background) = &theme.background {
                    let bytes = file(&background.image).ok_or_else(|| ValidationError::new("theme.background", "image must be a hashed manifest file"))?;
                    if bytes.len() > 8 * 1024 * 1024 || !(bytes.starts_with(b"\x89PNG\r\n\x1a\n") || bytes.starts_with(b"\xff\xd8\xff")) {
                        return Err(ValidationError::new("theme.background", "image must be PNG/JPEG and at most 8 MiB"));
                    }
                }
                Payload::Theme(theme)
            },
            ResourceKind::SpeechToText => Payload::SpeechToText(speech::parse_whisper_header(
                required(speech::MODEL_FILE),
                manifest.speech_to_text.as_ref().expect("validated"),
            )?),
            ResourceKind::Translation => {
                translation::check_model_metadata(
                    manifest.translation.as_ref().expect("validated"),
                    required(translation::CONFIG_FILE),
                    required(translation::SOURCE_VOCABULARY),
                    required(translation::TARGET_VOCABULARY),
                )?;
                Payload::Translation(translation::parse_ct2_header(required(translation::MODEL_FILE))?)
            }
            ResourceKind::SignLanguage => {
                sign::parse_labels(required(sign::LABELS_FILE))?;
                Payload::SignLanguage(sign::parse_tflite_header(required(sign::MODEL_FILE))?)
            }
        })
    }

    pub fn id(&self) -> &str {
        &self.manifest.id
    }

    pub fn kind(&self) -> ResourceKind {
        self.manifest.kind
    }

    /// Ids this pack needs, required ones first.
    pub fn dependencies(&self) -> Vec<&str> {
        let mut ids: Vec<&Requirement> = self.manifest.requires.iter().collect();
        ids.sort_by_key(|r| r.optional);
        ids.into_iter().map(|r| r.id.as_str()).collect()
    }

    pub fn info(&self) -> PackInfo {
        PackInfo {
            id: self.manifest.id.clone(),
            kind: self.manifest.kind,
            version: self.manifest.version.clone(),
            name: self.manifest.name.clone(),
            language: self.manifest.language.clone(),
            script: self.manifest.script.clone(),
            dependencies: self.dependencies().into_iter().map(String::from).collect(),
        }
    }
}

/// Compare two SemVer versions (invalid ones sort first).
pub fn compare_versions(a: &str, b: &str) -> std::cmp::Ordering {
    match (semver::Version::parse(a), semver::Version::parse(b)) {
        (Ok(a), Ok(b)) => a.cmp(&b),
        (Ok(_), Err(_)) => std::cmp::Ordering::Greater,
        (Err(_), Ok(_)) => std::cmp::Ordering::Less,
        (Err(_), Err(_)) => a.cmp(b),
    }
}

/// Does `version` satisfy the SemVer range `requirement`?
pub fn version_matches(requirement: &str, version: &str) -> bool {
    match (semver::VersionReq::parse(requirement), semver::Version::parse(version)) {
        (Ok(req), Ok(version)) => req.matches(&version),
        _ => false,
    }
}

#[cfg(test)]
mod tests;
