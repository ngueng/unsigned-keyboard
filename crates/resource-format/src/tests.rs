use super::container::{build_pack, read_zip, split_packs, write_zip};
use super::layout::{parse_cldr, write_cldr};
use super::*;

#[test]
fn backup_envelopes_cannot_be_mistaken_for_content_pack_bundles() {
    let bytes = write_zip(&[("backup.json".into(), br#"{"format":"unsigned-keyboard-backup","version":1}"#.to_vec()),
        ("packs/org.example.theme.zip".into(), vec![1, 2, 3])]).unwrap();
    assert!(split_packs(&bytes).unwrap_err().to_string().contains("use Backup and restore"));
}

fn manifest(kind: ResourceKind) -> Manifest {
    Manifest {
        format_version: 2,
        id: "test.pack".into(),
        kind,
        version: "1.0.0".into(),
        name: "Test".into(),
        language: None,
        script: None,
        license: "MIT".into(),
        attribution: None,
        engine: Engine { abi: 1 },
        requires: vec![],
        files: vec![],
        layout: None,
        input_method: None,
        dictionary: None,
        theme: None,
        speech_to_text: None,
        translation: None,
        sign_language: None,
    }
}

fn key(output: &str) -> LayoutKey {
    LayoutKey {
        label: None,
        output: Some(output.into()),
        shift: None,
        after_consonant: None,
        long_press: vec![],
        width: 1.0,
        action: None,
        target: None,
    }
}

fn action(action: KeyAction, label: &str, width: f32) -> LayoutKey {
    LayoutKey { label: Some(label.into()), output: None, action: Some(action), width, ..key("") }
}

/// A layout with everything the projection can express: two pages, shift, an indented row,
/// labels for combining marks, long press, a vowel sign after consonants and frame keys.
fn sample_layout() -> KeyboardLayout {
    let mut vowel = key("আ");
    vowel.after_consonant = Some("া".into());
    vowel.long_press = vec!["া".into(), "'".into()];
    let mut virama = key("্");
    virama.label = Some("◌্".into());
    let mut dot = key(".");
    dot.long_press = vec![",".into(), "\\".into()];
    let mut com = key(".com");
    com.shift = Some(ShiftedKey { label: ".com".into(), output: ".com".into() });
    com.width = 1.5;
    KeyboardLayout {
        name: "Sample".into(),
        input: LayoutInput::Direct,
        role: LayoutRole::Letters,
        composition: Composition { consonants: vec!["ক".into(), "য়".into()], ..Default::default() },
        pages: vec![
            LayoutPage {
                id: "main".into(),
                rows: vec![
                    LayoutRow { offset: 0.0, keys: vec![key("ক"), vowel, virama] },
                    LayoutRow { offset: 0.5, keys: vec![action(KeyAction::Shift, "⇧", 1.5), key("q"), com] },
                    LayoutRow {
                        offset: 0.0,
                        keys: vec![
                            action(KeyAction::Symbols, "?123", 1.5),
                            action(KeyAction::NextInputMethod, "🌐", 1.0),
                            LayoutKey { label: None, ..action(KeyAction::Space, "", 4.0) },
                            dot,
                            LayoutKey { target: Some("more".into()), ..action(KeyAction::Page, "১/২", 1.0) },
                            action(KeyAction::Delete, "⌫", 1.5),
                        ],
                    },
                ],
            },
            LayoutPage {
                id: "more".into(),
                rows: vec![LayoutRow {
                    offset: 0.0,
                    keys: vec![
                        LayoutKey { target: Some("main".into()), ..action(KeyAction::Page, "২/২", 1.5) },
                        key("১"),
                        action(KeyAction::Enter, "↵", 1.5),
                    ],
                }],
            },
        ],
        digits: vec![],
    }
}

#[test]
fn cldr_layout_round_trips_to_the_same_projection() {
    let layout = sample_layout();
    let (xml, options) = write_cldr(&layout, "as").unwrap();
    assert!(xml.contains("<keyboard3 xmlns=\"https://schemas.unicode.org/cldr/49/keyboard3\" locale=\"as\" conformsTo=\"49\">"));
    assert!(xml.contains("<layer id=\"shift\" modifiers=\"shift\">"));
    assert!(xml.contains("from=\"($[consonants])আ\" to=\"$1\\u{9be}\""), "{xml}");
    assert!(xml.contains("output=\"\\u{5c}\""), "a backslash is escaped: {xml}");
    assert_eq!(options.frame["delete"], FrameKey { action: FrameAction::Delete, label: "⌫".into() });
    let back = parse_cldr(&xml, &options).unwrap();
    let mut expected = layout;
    expected.pages[0].id = "base".into();
    expected.pages[1].rows[0].keys[0].target = Some("base".into());
    assert_eq!(back, expected);
}

#[test]
fn literal_marker_transforms_survive_projection_and_authoring() {
    let (xml, options) = write_cldr(&sample_layout(), "bn").unwrap();
    let start = xml.find("  <transforms").unwrap();
    let end = xml.find("</keyboard3>").unwrap();
    let xml = format!("{}<settings normalization=\"disabled\"/><transforms type=\"simple\"><transformGroup><transform from=\"\\u{{9cd}}\\m{{dead}}\\u{{9be}}\" to=\"আ\"/></transformGroup></transforms>{}", &xml[..start], &xml[end..]);
    let xml = xml.replace(r#"output="\u{9cd}""#, r#"output="\u{9cd}\m{dead}""#);
    let layout = parse_cldr(&xml, &options).expect("standard literal replacement with marker");
    let (written, options) = write_cldr(&layout, "bn").unwrap();
    assert!(written.contains("normalization=\"disabled\""));
    assert!(written.contains(r#"output="\u{9cd}\m{dead}""#), "marker remains syntax: {written}");
    assert_eq!(parse_cldr(&written, &options).unwrap(), layout);
}

#[test]
fn cldr_layouts_with_unsupported_parts_are_refused() {
    let (xml, options) = write_cldr(&sample_layout(), "as").unwrap();
    let transform = xml.replace("to=\"$1\\u{9be}\"", "to=\"\\u{9be}\"");
    assert!(parse_cldr(&transform, &options).unwrap_err().message.contains("supported form"));
    let mut no_frame = options.clone();
    no_frame.frame.remove("delete");
    assert!(parse_cldr(&xml, &no_frame).unwrap_err().message.contains("isn't a frame key"));
    let unknown = xml.replacen("keys=\"ক ", "keys=\"nope ", 1);
    assert!(parse_cldr(&unknown, &options).unwrap_err().message.contains("unknown key id nope"));
    let no_base = xml.replace("layer id=\"base\"", "layer id=\"first\"");
    assert!(parse_cldr(&no_base, &options).is_err());
}

fn layout_pack() -> (Manifest, Vec<u8>) {
    let (xml, options) = write_cldr(&sample_layout(), "as").unwrap();
    let mut m = manifest(ResourceKind::KeyboardLayout);
    m.language = Some("as".into());
    m.script = Some("Beng".into());
    m.layout = Some(options);
    build_pack(m, vec![("layout.xml".into(), xml.into_bytes())]).unwrap()
}

#[test]
fn a_built_pack_reads_back_with_hashes_checked() {
    let (written, bytes) = layout_pack();
    let pack = Pack::from_zip(&bytes).unwrap();
    assert_eq!(pack.manifest, written);
    assert_eq!(pack.manifest.files[0].size as usize, read_zip(&bytes).unwrap()["layout.xml"].len());
    let Payload::KeyboardLayout(layout) = pack.payload else { panic!("expected a layout") };
    assert_eq!(layout.pages[1].rows[0].keys[1].output.as_deref(), Some("১"));
}

#[test]
fn a_changed_payload_file_is_refused() {
    let (_, bytes) = layout_pack();
    let mut files = read_zip(&bytes).unwrap();
    let xml = String::from_utf8(files.remove("layout.xml").unwrap()).unwrap().replace("১", "২");
    let tampered = write_zip(&[("pack.json".into(), files.remove("pack.json").unwrap()), ("layout.xml".into(), xml.into_bytes())]).unwrap();
    let error = Pack::from_zip(&tampered).unwrap_err().to_string();
    assert!(error.starts_with("layout.xml: content doesn't match pack.json"), "{error}");
}

#[test]
fn a_file_with_several_packs_splits_into_them() {
    let (_, one) = layout_pack();
    let both = write_zip(&[("b.zip".into(), one.clone()), ("a.zip".into(), one.clone()), ("readme.txt".into(), b"x".to_vec())]).unwrap();
    assert_eq!(split_packs(&both).unwrap().len(), 2);
    assert_eq!(split_packs(&one).unwrap(), std::slice::from_ref(&one));
    let neither = write_zip(&[("readme.txt".into(), b"x".to_vec())]).unwrap();
    assert!(split_packs(&neither).is_err());
    assert!(split_packs(b"{\"format_version\": 1}").is_err());
}

fn check(edit: impl FnOnce(&mut Manifest)) -> String {
    let (mut m, _) = layout_pack();
    edit(&mut m);
    m.validate().map(|_| String::new()).unwrap_or_else(|e| e.to_string())
}

#[test]
fn manifests_use_standard_identifiers() {
    assert_eq!(check(|_| {}), "");
    assert!(check(|m| m.language = Some("assamese".into())).starts_with("language:"));
    assert!(check(|m| m.language = Some("as-XQ-x".into())).starts_with("language:"));
    assert_eq!(check(|m| m.language = Some("bn-IN".into())), "");
    assert!(check(|m| m.script = Some("Bngl".into())).contains("ISO 15924"));
    assert!(check(|m| m.license = "MIT AND".into()).contains("SPDX"));
    assert_eq!(check(|m| m.license = "CC-BY-SA-4.0 OR LicenseRef-SCOWL".into()), "");
    assert!(check(|m| m.version = "1.0".into()).contains("SemVer"));
    assert!(check(|m| m.id = "In.Unsigned".into()).contains("reverse-DNS"));
    assert!(check(|m| m.format_version = 1).contains("unsupported format version 1"));
    assert!(check(|m| m.engine.abi = 2).contains("ABI 2"));
    assert!(check(|m| m.files.clear()).contains("needs layout.xml"));
    assert!(check(|m| m.files[0].path = "../layout.xml".into()).contains("relative path"));
    assert!(check(|m| m.script = None).contains("go together"));
    assert!(check(|m| m.kind = ResourceKind::SpeechToText).contains("needs model.bin"));
}

#[test]
fn input_methods_list_their_parts_as_requirements() {
    let mut m = manifest(ResourceKind::InputMethod);
    m.language = Some("as".into());
    m.script = Some("Beng".into());
    m.input_method = Some(InputMethod {
        name: "অসমীয়া".into(),
        short_label: Some("অ".into()),
        layout: "in.unsigned.layout.qwerty".into(),
        transliteration: Some("in.unsigned.transliteration.as".into()),
        dictionary: Some("in.unsigned.dictionary.as".into()),
        secondary_dictionaries: vec![],
        capitalized_words: vec![],
        full_stop: Some("।".into()),
        autospace_after: None,
    });
    let requirement = |id: &str, optional| Requirement { id: id.into(), version: "^1.0.0".into(), optional };
    m.requires = vec![requirement("in.unsigned.layout.qwerty", false), requirement("in.unsigned.transliteration.as", false)];
    assert!(m.validate().unwrap_err().to_string().contains("in.unsigned.dictionary.as must also be listed"));
    m.requires.push(requirement("in.unsigned.dictionary.as", false));
    assert!(m.validate().unwrap_err().to_string().contains("optional: true"));
    m.requires[2].optional = true;
    m.validate().unwrap();
    m.requires[0].version = "one".into();
    assert!(m.validate().unwrap_err().to_string().contains("SemVer range"));
}

#[test]
fn secondary_word_lists_are_optional_requirements_listed_once() {
    let mut m = manifest(ResourceKind::InputMethod);
    m.language = Some("hi".into());
    m.script = Some("Latn".into());
    let requirement = |id: &str, optional| Requirement { id: id.into(), version: "^1.0.0".into(), optional };
    m.input_method = Some(InputMethod {
        name: "Hindi (Latin)".into(),
        short_label: None,
        layout: "org.example.layout.letters".into(),
        transliteration: None,
        dictionary: Some("org.example.dictionary.roman".into()),
        secondary_dictionaries: vec!["org.example.dictionary.latin".into()],
        capitalized_words: vec![],
        full_stop: None,
        autospace_after: None,
    });
    m.requires = vec![requirement("org.example.layout.letters", false), requirement("org.example.dictionary.roman", true)];
    assert!(m.validate().unwrap_err().to_string().contains("org.example.dictionary.latin must also be listed"));
    m.requires.push(requirement("org.example.dictionary.latin", false));
    assert_eq!(
        m.validate().unwrap_err().to_string(),
        "input_method.secondary_dictionaries[0]: the requires entry for org.example.dictionary.latin must have optional: true"
    );
    m.requires[2].optional = true;
    m.validate().unwrap();
    let method = m.input_method.as_mut().unwrap();
    method.secondary_dictionaries.push("org.example.dictionary.roman".into());
    assert_eq!(m.validate().unwrap_err().to_string(), "input_method.secondary_dictionaries[1]: lists a word list twice");
}

#[test]
fn versions_compare_and_match_by_semver() {
    assert_eq!(compare_versions("1.10.0", "1.9.9"), std::cmp::Ordering::Greater);
    assert_eq!(compare_versions("1.0.0-beta", "1.0.0"), std::cmp::Ordering::Less);
    assert!(version_matches("^1.0.0", "1.4.2"));
    assert!(!version_matches("^1.0.0", "2.0.0"));
    assert!(!version_matches(">=1.2.0", "1.1.9"));
}

/// A synthetic whisper.cpp GGML header followed by filler. A format fixture, not a model.
fn ggml(n_vocab: i32) -> Vec<u8> {
    let mut bytes = 0x6767_6d6cu32.to_le_bytes().to_vec();
    for value in [n_vocab, 1500, 384, 6, 4, 448, 384, 6, 4, 80, 1008] {
        bytes.extend_from_slice(&value.to_le_bytes());
    }
    bytes.extend((0..4096u32).map(|i| (i * 7) as u8));
    bytes
}

fn speech_manifest(model: &[u8], languages: &[&str]) -> Manifest {
    let mut m = manifest(ResourceKind::SpeechToText);
    m.license = "MIT".into();
    m.speech_to_text = Some(SpeechOptions { format: "whisper.cpp-ggml".into(), languages: languages.iter().map(|s| s.to_string()).collect() });
    m.files = vec![
        PackFile { path: "model.bin".into(), sha256: container::sha256_hex(model), size: model.len() as u64 },
        PackFile { path: "LICENSE".into(), sha256: container::sha256_hex(b"MIT"), size: 3 },
    ];
    m
}

fn speech_zip(m: &Manifest, model: &[u8], stored: &[&str], extra: Option<(&str, &[u8])>) -> Vec<u8> {
    let mut files = vec![
        ("pack.json".to_string(), container::manifest_json(m).unwrap().into_bytes()),
        ("model.bin".to_string(), model.to_vec()),
        ("LICENSE".to_string(), b"MIT".to_vec()),
    ];
    if let Some((name, data)) = extra {
        files.push((name.to_string(), data.to_vec()));
    }
    container::write_zip_storing(&files, stored).unwrap()
}

#[test]
fn speech_packs_are_verified_in_place_and_locate_the_stored_model() {
    let model = ggml(51865);
    let m = speech_manifest(&model, &["en", "hi"]);
    let bytes = speech_zip(&m, &model, &["model.bin"], None);
    let pack = speech::open_speech_pack(std::io::Cursor::new(&bytes)).unwrap();
    let start = pack.model_offset as usize;
    assert_eq!(&bytes[start..start + pack.model_size as usize], model.as_slice());
    assert_eq!(pack.sha256, container::sha256_hex(&bytes));
    assert!(pack.header.multilingual);
    assert_eq!(pack.header.ftype, 8);
    // The ordinary loader reads small speech packs too, keeping only the header.
    assert!(matches!(Pack::from_zip(&bytes).unwrap().payload, Payload::SpeechToText(h) if h.n_mels == 80));
}

#[test]
fn speech_packs_refuse_compressed_tampered_unlisted_and_mislabelled_models() {
    let model = ggml(51865);
    let m = speech_manifest(&model, &["en", "hi"]);
    let open = |bytes: Vec<u8>| speech::open_speech_pack(std::io::Cursor::new(bytes)).unwrap_err().to_string();
    assert!(open(speech_zip(&m, &model, &[], None)).contains("stored uncompressed"));
    let mut tampered = speech_zip(&m, &model, &["model.bin"], None);
    let at = tampered.windows(4).position(|w| w == [0x6c, 0x6d, 0x67, 0x67]).unwrap() + 200;
    tampered[at] ^= 1;
    let damaged = open(tampered);
    assert!(damaged.contains("checksum") || damaged.contains("doesn't match pack.json"), "{damaged}");
    assert!(open(speech_zip(&m, &model, &["model.bin"], Some(("extra.so", b"x")))).contains("isn't listed"));
    let english = ggml(51864);
    let m = speech_manifest(&english, &["en", "hi"]);
    assert!(open(speech_zip(&m, &english, &["model.bin"], None)).contains("English-only"));
    let mut bad = ggml(51865);
    bad[0] = 0;
    let m = speech_manifest(&bad, &["en"]);
    assert!(open(speech_zip(&m, &bad, &["model.bin"], None)).contains("bad magic"));
    let not_speech = write_zip(&[("pack.json".into(), container::manifest_json(&layout_pack().0).unwrap().into_bytes())]).unwrap();
    assert!(open(not_speech).contains("not a speech_to_text pack"));
}

#[test]
fn speech_manifests_need_bare_unique_languages_and_their_section() {
    let model = ggml(51865);
    let check = |edit: &dyn Fn(&mut Manifest)| {
        let mut m = speech_manifest(&model, &["en"]);
        edit(&mut m);
        m.validate().map(|_| String::new()).unwrap_or_else(|e| e.to_string())
    };
    assert_eq!(check(&|_| {}), "");
    assert!(check(&|m| m.speech_to_text.as_mut().unwrap().languages = vec!["hi-IN".into()]).contains("bare language"));
    assert!(check(&|m| m.speech_to_text.as_mut().unwrap().languages = vec!["hi".into(), "hi".into()]).contains("unique"));
    assert!(check(&|m| m.speech_to_text.as_mut().unwrap().languages.clear()).contains("1–100"));
    assert!(check(&|m| m.speech_to_text.as_mut().unwrap().format = "onnx".into()).contains("whisper.cpp-ggml"));
    assert!(check(&|m| m.speech_to_text = None).contains("speech_to_text section"));
    assert!(check(&|m| { m.language = Some("hi".into()); m.script = Some("Deva".into()); }).contains("speech_to_text.languages"));
}

/// The start of a CTranslate2 model.bin as CTranslate2 4.x writes it, plus filler: a format
/// fixture, not model weights.
fn ct2_model(version: u32, spec: &str) -> Vec<u8> {
    let mut bytes = version.to_le_bytes().to_vec();
    bytes.extend_from_slice(&((spec.len() + 1) as u16).to_le_bytes());
    bytes.extend_from_slice(spec.as_bytes());
    bytes.push(0);
    bytes.extend((0..8192u32).map(|i| (i * 13) as u8));
    bytes
}

const CT2_CONFIG: &[u8] = br#"{"add_source_bos": false, "add_source_eos": true, "bos_token": "<s>", "decoder_start_token": "</s>", "eos_token": "</s>", "unk_token": "<unk>"}"#;

fn vocabulary(extra: &[&str]) -> Vec<u8> {
    let mut tokens = vec!["<s>", "<blank>", "</s>", "<unk>"];
    tokens.extend_from_slice(extra);
    serde_json::to_vec(&tokens).unwrap()
}

/// Files of a translation pack in pack order, with the given replacements.
fn translation_files(replace: &[(&str, Vec<u8>)]) -> Vec<(String, Vec<u8>)> {
    let mut files = vec![
        ("model.bin".to_string(), ct2_model(6, "TransformerSpec")),
        ("config.json".to_string(), CT2_CONFIG.to_vec()),
        ("source_vocabulary.json".to_string(), vocabulary(&["eng_Latn", "hin_Deva", "asm_Beng", "▁the"])),
        ("target_vocabulary.json".to_string(), vocabulary(&["▁का"])),
        ("source.spm".to_string(), b"spm-source".to_vec()),
        ("target.spm".to_string(), b"spm-target".to_vec()),
        ("LICENSE".to_string(), b"MIT".to_vec()),
    ];
    for (name, data) in replace {
        files.iter_mut().find(|(n, _)| n == name).unwrap().1 = data.clone();
    }
    files
}

fn translation_manifest(files: &[(String, Vec<u8>)], targets: &[&str]) -> Manifest {
    let mut m = manifest(ResourceKind::Translation);
    m.translation = Some(TranslationOptions {
        format: "ctranslate2".into(),
        preprocessing: "indictrans2".into(),
        source_languages: vec!["en".into()],
        target_languages: targets.iter().map(|s| s.to_string()).collect(),
    });
    m.files = files.iter().map(|(path, data)| PackFile { path: path.clone(), sha256: container::sha256_hex(data), size: data.len() as u64 }).collect();
    m
}

fn translation_zip(m: &Manifest, files: &[(String, Vec<u8>)], stored: &[&str], extra: Option<(&str, &[u8])>) -> Vec<u8> {
    let mut all = vec![("pack.json".to_string(), container::manifest_json(m).unwrap().into_bytes())];
    all.extend(files.iter().cloned());
    if let Some((name, data)) = extra {
        all.push((name.to_string(), data.to_vec()));
    }
    container::write_zip_storing(&all, stored).unwrap()
}

#[test]
fn translation_packs_are_verified_in_place_and_locate_every_engine_file() {
    let files = translation_files(&[]);
    let m = translation_manifest(&files, &["hi", "as"]);
    let bytes = translation_zip(&m, &files, &translation::ENGINE_FILES, None);
    let pack = translation::open_translation_pack(std::io::Cursor::new(&bytes)).unwrap();
    for (name, data) in files.iter().filter(|(n, _)| n != "LICENSE") {
        let region = pack.regions[name];
        assert_eq!(&bytes[region.offset as usize..(region.offset + region.size) as usize], data.as_slice(), "{name}");
    }
    assert_eq!(pack.regions.len(), 6);
    assert_eq!(pack.header, Ct2Header { binary_version: 6, spec: "TransformerSpec".into() });
    assert_eq!(pack.sha256, container::sha256_hex(&bytes));
    assert_eq!(pack.manifest.translation.unwrap().directions(), vec![("en".to_string(), "hi".to_string()), ("en".to_string(), "as".to_string())]);
    // The ordinary loader accepts small translation packs too, keeping only the header.
    assert!(matches!(Pack::from_zip(&bytes).unwrap().payload, Payload::Translation(h) if h.binary_version == 6));
}

#[test]
fn translation_packs_refuse_compressed_tampered_unlisted_and_mismatched_models() {
    let open = |bytes: Vec<u8>| translation::open_translation_pack(std::io::Cursor::new(bytes)).unwrap_err().to_string();
    let files = translation_files(&[]);
    let m = translation_manifest(&files, &["hi"]);
    let all = &translation::ENGINE_FILES;
    let some: Vec<&str> = all.iter().copied().filter(|n| *n != "source_vocabulary.json").collect();
    assert_eq!(open(translation_zip(&m, &files, &some, None)), "source_vocabulary.json: must be stored uncompressed in the ZIP");
    let mut tampered = translation_zip(&m, &files, all, None);
    let at = tampered.windows(15).position(|w| w == b"TransformerSpec").unwrap() + 400;
    tampered[at] ^= 1;
    // The ZIP CRC or our SHA-256 check catches it, whichever reads the bytes first.
    let damaged = open(tampered);
    assert!(damaged == "not a pack file: Invalid checksum" || damaged.starts_with("model.bin: content doesn't match pack.json"), "{damaged}");
    assert_eq!(open(translation_zip(&m, &files, all, Some(("extra.so", b"x")))), "not a pack file: \"extra.so\" isn't listed in pack.json");
    // Bengali is offered but the vocabulary has no ben_Beng tag.
    let m = translation_manifest(&files, &["bn"]);
    assert_eq!(open(translation_zip(&m, &files, all, None)), "source_vocabulary.json: has no ben_Beng tag, so the model can't handle \"bn\"");
    let check = |replace: (&str, Vec<u8>)| {
        let files = translation_files(&[replace]);
        open(translation_zip(&translation_manifest(&files, &["hi"]), &files, all, None))
    };
    assert_eq!(check(("model.bin", ct2_model(6, "WhisperSpec"))), "model.bin: is a WhisperSpec, not a TransformerSpec translation model");
    assert_eq!(check(("model.bin", ct2_model(7, "TransformerSpec"))), "model.bin: has CTranslate2 binary version 7, which this app can't read");
    assert_eq!(check(("model.bin", b"PK\x03\x04 not a model".to_vec())), "model.bin: has CTranslate2 binary version 67324752, which this app can't read");
    let start_bos = br#"{"add_source_eos": true, "decoder_start_token": "<s>"}"#.to_vec();
    assert_eq!(check(("config.json", start_bos)), "config.json: doesn't match IndicTrans2 (add_source_eos, decoder_start_token </s>)");
    assert_eq!(check(("target_vocabulary.json", b"{}".to_vec())), "target_vocabulary.json: must be a JSON array of tokens");
    let not_translation = write_zip(&[("pack.json".into(), container::manifest_json(&layout_pack().0).unwrap().into_bytes())]).unwrap();
    assert_eq!(open(not_translation), "kind: not a translation pack");
}

#[test]
fn translation_manifests_need_supported_bare_languages_a_direction_and_their_section() {
    let files = translation_files(&[]);
    let check = |edit: &dyn Fn(&mut Manifest)| {
        let mut m = translation_manifest(&files, &["hi"]);
        edit(&mut m);
        m.validate().map(|_| String::new()).unwrap_or_else(|e| e.to_string())
    };
    assert_eq!(check(&|_| {}), "");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().target_languages = vec!["hi-IN".into()]),
        "translation.target_languages[0]: must be a unique bare language subtag such as \"hi\"");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().target_languages = vec!["ta".into()]),
        "translation.target_languages[0]: isn't a language this app's IndicTrans2 processing supports");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().target_languages = vec!["en".into()]),
        "translation: needs at least one direction between different languages");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().source_languages.clear()), "translation.source_languages: must list 1–50 languages");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().format = "onnx".into()), "translation.format: must be \"ctranslate2\"");
    assert_eq!(check(&|m| m.translation.as_mut().unwrap().preprocessing = "marian".into()), "translation.preprocessing: must be \"indictrans2\"");
    assert!(check(&|m| m.translation = None).starts_with("translation: the translation section belongs to Translation packs only"));
    assert_eq!(check(&|m| { m.language = Some("hi".into()); m.script = Some("Deva".into()); }),
        "language: translation packs list languages in the translation section");
}

fn fake_tflite() -> Vec<u8> {
    let mut bytes = vec![0x1c, 0x00, 0x00, 0x00];
    bytes.extend_from_slice(b"TFL3");
    bytes.extend_from_slice(&[0u8; 64]);
    bytes
}

fn sign_manifest(model: &[u8], labels: &[u8]) -> Manifest {
    Manifest {
        id: "in.unsigned.sign.ase.fingerspell".into(),
        name: "ASL Fingerspelling".into(),
        files: vec![
            PackFile { path: sign::MODEL_FILE.into(), sha256: container::sha256_hex(model), size: model.len() as u64 },
            PackFile { path: sign::LABELS_FILE.into(), sha256: container::sha256_hex(labels), size: labels.len() as u64 },
        ],
        sign_language: Some(SignOptions {
            runtime: sign::RUNTIME_TFLITE.into(),
            sign_language: "ase".into(),
            output_language: Some("en".into()),
            mode: SignMode::StaticHand2d,
            preprocessing: SignPreprocessing::Hand21XyWristNorm,
            confidence_threshold: 0.70,
            hold_ms: 700,
            cooldown_ms: 500,
            smoothing_window: 5,
            sequence_length: None,
            uppercase_output: false,
        }),
        ..manifest(ResourceKind::SignLanguage)
    }
}

#[test]
fn sign_packs_are_verified_in_place_and_expose_model_region_and_labels() {
    let model = fake_tflite();
    let labels = br#"["A","B","C"]"#.to_vec();
    let m = sign_manifest(&model, &labels);
    let all = vec![
        (MANIFEST.to_string(), container::manifest_json(&m).unwrap().into_bytes()),
        (sign::MODEL_FILE.to_string(), model.clone()),
        (sign::LABELS_FILE.to_string(), labels.clone()),
    ];
    let bytes = container::write_zip_storing(&all, &sign::ENGINE_FILES).unwrap();
    let pack = sign::open_sign_pack(std::io::Cursor::new(&bytes)).unwrap();
    assert_eq!(&bytes[pack.model_offset as usize..(pack.model_offset + pack.model_size) as usize], model.as_slice());
    assert_eq!(&bytes[pack.labels_offset as usize..(pack.labels_offset + pack.labels_size) as usize], labels.as_slice());
    assert_eq!(pack.labels, vec!["A", "B", "C"]);
    assert_eq!(pack.header.identifier, "TFL3");
    assert_eq!(pack.sha256, container::sha256_hex(&bytes));
    assert!(matches!(Pack::from_zip(&bytes).unwrap().payload, Payload::SignLanguage(h) if h.identifier == "TFL3"));
}

#[test]
fn sign_packs_refuse_compressed_bad_header_bad_labels_and_invalid_options() {
    let model = fake_tflite();
    let labels = br#"["A","B"]"#.to_vec();
    let m = sign_manifest(&model, &labels);
    let all = vec![
        (MANIFEST.to_string(), container::manifest_json(&m).unwrap().into_bytes()),
        (sign::MODEL_FILE.to_string(), model.clone()),
        (sign::LABELS_FILE.to_string(), labels.clone()),
    ];
    let compressed = container::write_zip(&all).unwrap();
    assert_eq!(
        sign::open_sign_pack(std::io::Cursor::new(&compressed)).unwrap_err().to_string(),
        "model.tflite: must be stored uncompressed in the ZIP"
    );

    let bad_model = b"not a tflite file".to_vec();
    let m_bad = sign_manifest(&bad_model, &labels);
    let bad_zip = container::write_zip_storing(&[
        (MANIFEST.to_string(), container::manifest_json(&m_bad).unwrap().into_bytes()),
        (sign::MODEL_FILE.to_string(), bad_model),
        (sign::LABELS_FILE.to_string(), labels.clone()),
    ], &sign::ENGINE_FILES).unwrap();
    assert_eq!(
        sign::open_sign_pack(std::io::Cursor::new(&bad_zip)).unwrap_err().to_string(),
        "model.tflite: is not a TFLite model (missing TFL3 identifier)"
    );

    let check = |edit: &dyn Fn(&mut Manifest)| {
        let mut m = sign_manifest(&model, &labels);
        edit(&mut m);
        m.validate().map(|_| String::new()).unwrap_or_else(|e| e.to_string())
    };
    assert_eq!(check(&|_| {}), "");
    assert_eq!(check(&|m| m.sign_language.as_mut().unwrap().runtime = "onnx".into()), "sign_language.runtime: must be \"tflite\"");
    assert_eq!(check(&|m| m.sign_language.as_mut().unwrap().sign_language = "ase-US".into()), "sign_language.sign_language: must be a bare language subtag such as \"ase\" or \"ins\"");
    assert_eq!(check(&|m| m.sign_language.as_mut().unwrap().mode = SignMode::Sequence), "sign_language.sequence_length: sequence mode requires sequence_length in 2–256");
    assert_eq!(check(&|m| { m.sign_language.as_mut().unwrap().mode = SignMode::Sequence; m.sign_language.as_mut().unwrap().sequence_length = Some(16); }), "");
    assert_eq!(check(&|m| { m.language = Some("en".into()); m.script = Some("Latn".into()); }), "language: sign_language packs list languages in the sign_language section");
}

fn scheme_error(edit: impl FnOnce(&mut TransliterationSchema)) -> String {
    let mut s = TransliterationSchema::new();
    s.consonants.insert("क".into(), vec!["k".into()]);
    s.vowel_marks.insert("ि".into(), vec!["i".into()]);
    s.special_char.insert("ँ".into(), vec!["*".into()]);
    s.exceptions.special_combinations.insert("ksh".into(), "क्ष".into());
    edit(&mut s);
    s.validate("scheme.json").map(|_| String::new()).unwrap_or_else(|e| e.to_string())
}

#[test]
fn loose_spellings_name_an_output_of_the_scheme() {
    assert_eq!(scheme_error(|s| { s.loose.insert("क".into(), vec!["q".into()]); }), "");
    assert_eq!(scheme_error(|s| { s.loose.insert("क्ष".into(), vec!["kkh".into()]); }), "");
    assert_eq!(scheme_error(|s| { s.loose.insert("ख".into(), vec!["kh".into()]); }),
        "scheme.json.loose.ख: is not an output of the scheme");
    assert_eq!(scheme_error(|s| { s.loose.insert("क".into(), vec![]); }),
        "scheme.json.loose.क: must contain at least one input sequence");
    assert_eq!(scheme_error(|s| { s.loose.insert("क".into(), vec!["".into()]); }),
        "scheme.json.loose.क[0]: input sequences cannot be empty");
}

#[test]
fn optional_signs_are_special_characters_listed_once() {
    assert_eq!(scheme_error(|s| s.optional_signs = vec!["ँ".into()]), "");
    assert_eq!(scheme_error(|s| s.optional_signs = vec!["क".into()]),
        "scheme.json.optional_signs[0]: must be a special_char output");
    assert_eq!(scheme_error(|s| s.optional_signs = vec!["ँ".into(), "ँ".into()]),
        "scheme.json.optional_signs[1]: lists a sign twice");
}

#[test]
fn loose_spellings_count_toward_the_input_alphabet() {
    let mut s = TransliterationSchema::new();
    s.consonants.insert("क".into(), vec!["k".into()]);
    s.loose.insert("क".into(), vec!["q".into()]);
    assert_eq!(s.input_alphabet(), ['k', 'q']);
}

fn word_list_extending(base: Option<&str>, requires: Vec<Requirement>) -> String {
    let mut m = manifest(ResourceKind::Dictionary);
    m.id = "org.example.dictionary.extra".into();
    m.language = Some("en".into());
    m.script = Some("Latn".into());
    m.files = vec![PackFile { path: "words.combined".into(), sha256: "0".repeat(64), size: 1 }];
    m.dictionary = Some(DictionaryOptions {
        frequency_scale: 0.05, frequency_counts: None, word_apostrophe: None, spelling_key: None,
        extends: base.map(str::to_string),
    });
    m.requires = requires;
    m.validate().map(|_| String::new()).unwrap_or_else(|e| e.to_string())
}

#[test]
fn a_word_list_extends_another_it_requires() {
    let base = || Requirement { id: "org.example.dictionary.latin".into(), version: "^1.0.0".into(), optional: false };
    assert_eq!(word_list_extending(Some("org.example.dictionary.latin"), vec![base()]), "");
    assert_eq!(word_list_extending(None, vec![]), "");
    assert_eq!(word_list_extending(Some("org.example.dictionary.latin"), vec![]),
        "dictionary.extends: org.example.dictionary.latin must also be listed in requires");
    assert_eq!(word_list_extending(Some("org.example.dictionary.latin"), vec![Requirement { optional: true, ..base() }]),
        "dictionary.extends: the requires entry for org.example.dictionary.latin must have optional: false");
    assert_eq!(word_list_extending(Some("org.example.dictionary.extra"), vec![]),
        "dictionary.extends: a word list cannot extend itself");
}
