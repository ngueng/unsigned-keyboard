//! packtool: build and check Unsigned Keyboard packs.
//!
//! ```text
//! packtool build <out-dir> --platform <android|web|extension|linux> [--packs <packs-dir>]
//!     Zip every pack in <packs-dir> the platform bundles into <out-dir>/<id>.zip and write
//!     <out-dir>/index.json (catalogue with removable flags and the default input method, from
//!     <packs-dir>/catalog.json). Every build step (Gradle, web, extension, Linux, CLI) calls this.
//! packtool check [<packs-dir>]
//!     Read every pack (hashes, manifest, payload) and check that every requirement is bundled.
//!
//! <packs-dir> defaults to `$UNSIGNED_PACK_SOURCES/default`: pack sources live outside the
//! repository (docs/packs.md), and every build names them with that one setting.
//! packtool hash <pack-dir>...
//!     Rewrite the files list of each pack.json (size, SHA-256) after editing payload files.
//! packtool zip <pack-dir> <out.zip>
//!     Zip one pack directory (for pack authors).
//! packtool registry <out-dir> <source-dir-or-zip>...
//!     Validate and prepare an atomic local-only registry catalog and immutable standard ZIPs.
//! ```

use std::collections::{BTreeMap, BTreeSet};
mod registry;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use serde::Deserialize;
use unsigned_resource_format::container::{build_pack, manifest_json, sha256_hex, write_zip_storing};
use unsigned_resource_format::{sign, sources, speech, translation};
use unsigned_resource_format::index::{Index, IndexEntry};
use unsigned_resource_format::registry_sig::{verify_catalog_signature, UNSIGNED_REGISTRY_PUBKEY};
use unsigned_resource_format::{version_matches, Manifest, Pack, ResourceKind, FORMAT_VERSION, MANIFEST};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Catalog {
    /// Packs every install keeps.
    unremovable: BTreeSet<String>,
    platforms: BTreeMap<String, Platform>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Platform {
    default_input_method: String,
    /// Kinds this platform has no use for.
    #[serde(default)]
    exclude_kinds: BTreeSet<ResourceKind>,
}

fn pack_dirs(root: &Path) -> Result<Vec<PathBuf>, String> {
    let mut dirs: Vec<PathBuf> = fs::read_dir(root)
        .map_err(|e| format!("{}: {e}", root.display()))?
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.join(MANIFEST).is_file())
        .collect();
    dirs.sort();
    Ok(dirs)
}

type DirPack = (Pack, Vec<(String, Vec<u8>)>);

fn read_dir_pack(dir: &Path) -> Result<DirPack, String> {
    let mut cached: std::collections::HashMap<String, Vec<u8>> = std::collections::HashMap::new();
    let pack = Pack::from_files(|path| {
        if let Some(bytes) = cached.get(path) {
            return Some(bytes.clone());
        }
        let bytes = fs::read(dir.join(path)).ok()?;
        cached.insert(path.to_string(), bytes.clone());
        Some(bytes)
    })
    .map_err(|e| format!("{}: {e}", dir.display()))?;
    let name = dir.file_name().unwrap_or_default().to_string_lossy();
    if name != pack.manifest.id {
        return Err(format!("{}: the directory must be named after the pack id {}", dir.display(), pack.manifest.id));
    }
    let manifest_bytes = cached
        .remove(MANIFEST)
        .ok_or_else(|| format!("{}: missing {MANIFEST}", dir.display()))?;
    let mut files = vec![(MANIFEST.to_string(), manifest_bytes)];
    for file in &pack.manifest.files {
        let bytes = match cached.remove(&file.path) {
            Some(bytes) => bytes,
            None => fs::read(dir.join(&file.path)).map_err(|e| e.to_string())?,
        };
        files.push((file.path.clone(), bytes));
    }
    Ok((pack, files))
}

fn check_requirements(packs: &[Pack]) -> Result<(), String> {
    for pack in packs {
        for requirement in &pack.manifest.requires {
            match packs.iter().find(|p| p.manifest.id == requirement.id) {
                Some(found) if version_matches(&requirement.version, &found.manifest.version) => {}
                Some(found) => {
                    return Err(format!(
                        "{} needs {} {}, found {}",
                        pack.manifest.id, requirement.id, requirement.version, found.manifest.version
                    ))
                }
                None if requirement.optional => {}
                None => return Err(format!("{} needs {}, which isn't there", pack.manifest.id, requirement.id)),
            }
        }
    }
    Ok(())
}

fn build(src: &Path, out: &Path, platform_name: &str) -> Result<(), String> {
    let catalog: Catalog = serde_json::from_slice(&fs::read(src.join("catalog.json")).map_err(|e| format!("catalog.json: {e}"))?)
        .map_err(|e| format!("catalog.json: {e}"))?;
    let platform = catalog.platforms.get(platform_name).ok_or_else(|| format!("catalog.json has no platform {platform_name}"))?;
    let mut packs = Vec::new();
    let mut sources = Vec::new();
    for dir in pack_dirs(src)? {
        let (pack, files) = read_dir_pack(&dir)?;
        if platform.exclude_kinds.contains(&pack.manifest.kind) {
            continue;
        }
        packs.push(pack);
        sources.push(files);
    }
    check_requirements(&packs)?;
    for id in &catalog.unremovable {
        if !src.join(id).join(MANIFEST).is_file() {
            return Err(format!("catalog.json: unremovable {id} isn't a pack"));
        }
    }
    if !packs.iter().any(|p| p.manifest.id == platform.default_input_method && p.manifest.kind == ResourceKind::InputMethod) {
        return Err(format!("catalog.json: default input method {} isn't bundled", platform.default_input_method));
    }
    fs::create_dir_all(out).map_err(|e| format!("{}: {e}", out.display()))?;
    for entry in fs::read_dir(out).map_err(|e| e.to_string())?.flatten() {
        let path = entry.path();
        if path.extension().is_some_and(|e| e == "zip") || path.file_name().is_some_and(|n| n == "index.json") {
            fs::remove_file(&path).map_err(|e| format!("{}: {e}", path.display()))?;
        }
    }
    let mut entries = Vec::new();
    for (pack, files) in packs.iter().zip(sources) {
        let bytes = unsigned_resource_format::container::write_zip(&files).map_err(|e| e.to_string())?;
        Pack::from_zip(&bytes).map_err(|e| format!("{}: {e}", pack.manifest.id))?;
        let file = format!("{}.zip", pack.manifest.id);
        fs::write(out.join(&file), &bytes).map_err(|e| e.to_string())?;
        entries.push(IndexEntry::new(
            &pack.manifest,
            file,
            bytes.len() as u64,
            sha256_hex(&bytes),
            !catalog.unremovable.contains(&pack.manifest.id),
        ));
    }
    let index = Index {
        format_version: FORMAT_VERSION,
        platform: platform_name.to_string(),
        default_input_method: platform.default_input_method.clone(),
        packs: entries,
    };
    let mut json = serde_json::to_string_pretty(&index).map_err(|e| e.to_string())?;
    json.push('\n');
    fs::write(out.join("index.json"), json).map_err(|e| e.to_string())?;
    println!("{} packs for {platform_name} in {}", index.packs.len(), out.display());
    Ok(())
}

fn check(src: &Path) -> Result<(), String> {
    let mut packs = Vec::new();
    for dir in pack_dirs(src)? {
        packs.push(read_dir_pack(&dir)?.0);
    }
    check_requirements(&packs)?;
    println!("{} packs OK", packs.len());
    Ok(())
}

fn hash(dir: &Path) -> Result<(), String> {
    let path = dir.join(MANIFEST);
    let mut manifest: Manifest = serde_json::from_slice(&fs::read(&path).map_err(|e| format!("{}: {e}", path.display()))?)
        .map_err(|e| format!("{}: {e}", path.display()))?;
    let payload: Vec<(String, Vec<u8>)> = manifest
        .files
        .iter()
        .map(|f| fs::read(dir.join(&f.path)).map(|b| (f.path.clone(), b)).map_err(|e| format!("{}: {e}", f.path)))
        .collect::<Result<_, _>>()?;
    let (filled, _) = build_pack(manifest.clone(), payload).map_err(|e| format!("{}: {e}", dir.display()))?;
    manifest.files = filled.files;
    let json = manifest_json(&manifest).map_err(|e| e.to_string())?;
    fs::write(&path, json).map_err(|e| e.to_string())?;
    println!("{}", manifest.id);
    Ok(())
}

fn zip(dir: &Path, out: &Path) -> Result<(), String> {
    let (pack, files) = read_dir_pack(dir)?;
    if pack.manifest.kind == ResourceKind::SpeechToText {
        // The model entry is stored so apps can read it in place; verify like an app would.
        let bytes = write_zip_storing(&files, &[speech::MODEL_FILE]).map_err(|e| e.to_string())?;
        speech::open_speech_pack(std::io::Cursor::new(&bytes)).map_err(|e| e.to_string())?;
        return fs::write(out, bytes).map_err(|e| e.to_string());
    }
    if pack.manifest.kind == ResourceKind::Translation {
        let bytes = write_zip_storing(&files, &translation::ENGINE_FILES).map_err(|e| e.to_string())?;
        translation::open_translation_pack(std::io::Cursor::new(&bytes)).map_err(|e| e.to_string())?;
        return fs::write(out, bytes).map_err(|e| e.to_string());
    }
    if pack.manifest.kind == ResourceKind::SignLanguage {
        let bytes = write_zip_storing(&files, &sign::ENGINE_FILES).map_err(|e| e.to_string())?;
        sign::open_sign_pack(std::io::Cursor::new(&bytes)).map_err(|e| e.to_string())?;
        return fs::write(out, bytes).map_err(|e| e.to_string());
    }
    let bytes = unsigned_resource_format::container::write_zip(&files).map_err(|e| e.to_string())?;
    fs::write(out, bytes).map_err(|e| e.to_string())
}

/// An explicit packs directory, or the default packs from `$UNSIGNED_PACK_SOURCES`.
fn packs_dir(explicit: Option<&String>) -> Result<PathBuf, String> {
    match explicit {
        Some(dir) => Ok(PathBuf::from(dir)),
        None => sources::default_packs(),
    }
}

fn verify_catalog_cmd(catalog_path: &Path, sig_path: &Path, pubkey: &str) -> Result<(), String> {
    let catalog = fs::read(catalog_path).map_err(|e| format!("{}: {e}", catalog_path.display()))?;
    let sig_json = fs::read_to_string(sig_path).map_err(|e| format!("{}: {e}", sig_path.display()))?;
    let verified = verify_catalog_signature(&catalog, &sig_json, pubkey, 0)?;
    println!(
        "OK: catalog {} verified (event {}, pubkey {}, created_at {})",
        verified.catalog_sha256, verified.event_id, verified.pubkey, verified.created_at
    );
    Ok(())
}

fn run(args: &[String]) -> Result<(), String> {
    let usage = "usage: packtool build <out-dir> --platform <name> [--packs <packs-dir>] | check [<packs-dir>] | hash <pack-dir>... | zip <pack-dir> <out.zip> | registry <out-dir> <source-dir-or-zip>... | verify-catalog <catalog.json> [<catalog.json.sig>] [--pubkey <hex>]";
    match (args.first().map(String::as_str), args.get(1..).unwrap_or_default()) {
        (Some("registry"), [out, sources @ ..]) if !sources.is_empty() => registry::build(Path::new(out), sources),
        (Some("verify-catalog"), [catalog]) => {
            let sig = PathBuf::from(format!("{catalog}.sig"));
            verify_catalog_cmd(Path::new(catalog), &sig, UNSIGNED_REGISTRY_PUBKEY)
        }
        (Some("verify-catalog"), [catalog, sig]) => {
            verify_catalog_cmd(Path::new(catalog), Path::new(sig), UNSIGNED_REGISTRY_PUBKEY)
        }
        (Some("verify-catalog"), [catalog, sig, flag, pubkey]) if flag == "--pubkey" => {
            verify_catalog_cmd(Path::new(catalog), Path::new(sig), pubkey)
        }
        (Some("build"), [out, flag, platform]) if flag == "--platform" => build(&packs_dir(None)?, Path::new(out), platform),
        (Some("build"), [out, flag, platform, packs_flag, packs]) if flag == "--platform" && packs_flag == "--packs" => {
            build(&packs_dir(Some(packs))?, Path::new(out), platform)
        }
        (Some("check"), []) => check(&packs_dir(None)?),
        (Some("check"), [packs]) => check(&packs_dir(Some(packs))?),
        (Some("hash"), dirs) if !dirs.is_empty() => dirs.iter().try_for_each(|d| hash(Path::new(d))),
        (Some("zip"), [dir, out]) => zip(Path::new(dir), Path::new(out)),
        _ => Err(usage.to_string()),
    }
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match run(&args) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("packtool: {e}");
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The committed synthetic packs (fixtures/packs; not language data) with their own catalog.
    fn fixture_packs() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../fixtures/packs")
    }

    #[test]
    fn every_fixture_pack_reads_and_its_requirements_are_bundled() {
        check(&fixture_packs()).unwrap();
    }

    #[test]
    fn build_writes_an_index_with_removable_flags_and_verifiable_zips() {
        let out = std::env::temp_dir().join(format!("packtool-test-{}", std::process::id()));
        build(&fixture_packs(), &out, "android").unwrap();
        let index: Index = serde_json::from_slice(&fs::read(out.join("index.json")).unwrap()).unwrap();
        assert_eq!(index.default_input_method, "org.example.input.latin");
        let entry = |id: &str| index.packs.iter().find(|p| p.id == id).unwrap_or_else(|| panic!("{id} missing"));
        for id in ["org.example.layout.letters", "org.example.theme.light"] {
            assert!(!entry(id).removable, "{id}");
        }
        for id in ["org.example.input.toy", "org.example.dictionary.latin", "org.example.theme.dark", "org.example.kaomoji"] {
            assert!(entry(id).removable, "{id}");
        }
        let letters = entry("org.example.layout.letters");
        let bytes = fs::read(out.join(&letters.file)).unwrap();
        assert_eq!(sha256_hex(&bytes), letters.sha256);
        assert_eq!(Pack::from_zip(&bytes).unwrap().manifest.id, "org.example.layout.letters");
        let ids: Vec<&str> = index.closure("org.example.input.toy").iter().map(|e| e.id.as_str()).collect();
        assert_eq!(ids, ["org.example.layout.letters", "org.example.transliteration.toy", "org.example.dictionary.toy", "org.example.input.toy"]);
        build(&fixture_packs(), &out, "web").unwrap();
        let web: Index = serde_json::from_slice(&fs::read(out.join("index.json")).unwrap()).unwrap();
        assert!(!web.packs.iter().any(|p| p.kind == ResourceKind::Kaomoji));
        assert!(!out.join("org.example.kaomoji.zip").exists(), "stale zips are removed");
        fs::remove_dir_all(out).unwrap();
    }

    #[test]
    fn unknown_platforms_and_broken_requirements_are_refused() {
        let out = std::env::temp_dir().join(format!("packtool-test-bad-{}", std::process::id()));
        assert!(build(&fixture_packs(), &out, "toaster").unwrap_err().contains("no platform toaster"));
        let packs: Vec<Pack> = pack_dirs(&fixture_packs()).unwrap().iter().map(|d| read_dir_pack(d).unwrap().0).collect();
        let without_letters: Vec<Pack> = packs.into_iter().filter(|p| p.manifest.id != "org.example.layout.letters").collect();
        assert!(check_requirements(&without_letters).unwrap_err().contains("needs org.example.layout.letters"));
    }

    #[test]
    fn the_command_line_names_the_packs_or_needs_the_pack_sources_setting() {
        let out = std::env::temp_dir().join(format!("packtool-test-cli-{}", std::process::id()));
        let args = |list: &[&str]| list.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        let fixtures = fixture_packs().to_string_lossy().into_owned();
        let out_arg = out.to_string_lossy().into_owned();
        run(&args(&["build", &out_arg, "--platform", "linux", "--packs", &fixtures])).unwrap();
        let index: Index = serde_json::from_slice(&fs::read(out.join("index.json")).unwrap()).unwrap();
        assert_eq!((index.platform.as_str(), index.packs.len()), ("linux", 8));
        run(&args(&["check", &fixtures])).unwrap();
        // The old positional form is not accepted.
        assert!(run(&args(&["build", &fixtures, &out_arg, "--platform", "linux"])).unwrap_err().starts_with("usage: "));
        fs::remove_dir_all(out).unwrap();
    }

    /// Every real default pack (`--features pack-sources`, `$UNSIGNED_PACK_SOURCES`).
    #[cfg(feature = "pack-sources")]
    mod sources_tests {
        use super::*;

        #[test]
        fn every_default_pack_reads_and_builds_for_every_platform() {
            let packs = sources::default_packs().unwrap_or_else(|e| panic!("{e}"));
            check(&packs).unwrap();
            let out = std::env::temp_dir().join(format!("packtool-sources-{}", std::process::id()));
            build(&packs, &out, "android").unwrap();
            let index: Index = serde_json::from_slice(&fs::read(out.join("index.json")).unwrap()).unwrap();
            assert_eq!(index.default_input_method, "in.unsigned.input.en");
            let entry = |id: &str| index.packs.iter().find(|p| p.id == id).unwrap_or_else(|| panic!("{id} missing"));
            for id in ["in.unsigned.layout.qwerty", "in.unsigned.layout.symbols", "in.unsigned.theme.light", "in.unsigned.emoji", "in.unsigned.cldr"] {
                assert!(!entry(id).removable, "{id}");
            }
            for id in ["in.unsigned.input.as.phonetic", "in.unsigned.dictionary.en", "in.unsigned.emoji.annotations.hi", "in.unsigned.kaomoji"] {
                assert!(entry(id).removable, "{id}");
            }
            let ids: Vec<&str> = index.closure("in.unsigned.input.as.phonetic").iter().map(|e| e.id.as_str()).collect();
            assert_eq!(ids, ["in.unsigned.layout.qwerty", "in.unsigned.transliteration.as", "in.unsigned.dictionary.as", "in.unsigned.input.as.phonetic"]);
            for platform in ["web", "extension", "linux"] {
                build(&packs, &out, platform).unwrap();
            }
            let linux: Index = serde_json::from_slice(&fs::read(out.join("index.json")).unwrap()).unwrap();
            assert!(!linux.packs.iter().any(|p| p.kind == ResourceKind::Emoji || p.kind == ResourceKind::Theme));
            fs::remove_dir_all(out).unwrap();
        }

        #[test]
        fn every_extra_pack_reads_beside_the_default_packs() {
            let mut packs = Vec::new();
            for dir in [sources::default_packs(), sources::extra_packs()].map(|d| d.unwrap_or_else(|e| panic!("{e}"))) {
                for pack in pack_dirs(&dir).unwrap() {
                    packs.push(read_dir_pack(&pack).unwrap().0);
                }
            }
            check_requirements(&packs).unwrap();
        }
    }

    #[test]
    fn speech_model_packs_are_zipped_stored_and_published_beside_typing_packs() {
        let base = std::env::temp_dir().join(format!("packtool-speech-{}", std::process::id()));
        let dir = base.join("src/org.example.voice.tiny");
        fs::create_dir_all(&dir).unwrap();
        let limits = registry::RegistryLimits {
            typing_pack: 16 * 1024,
            speech_pack: 64 * 1024,
            translation_pack: 128 * 1024,
            sign_pack: 64 * 1024,
            typing_catalog: 64 * 1024,
            model_catalog: 256 * 1024,
        };
        // Synthetic whisper.cpp GGML header + filler: a format fixture, not a model. Larger than
        // the parameterized typing-pack limit, which speech packs are allowed to exceed.
        let mut model = 0x6767_6d6cu32.to_le_bytes().to_vec();
        for value in [51865i32, 1500, 384, 6, 4, 448, 384, 6, 4, 80, 1008] {
            model.extend_from_slice(&value.to_le_bytes());
        }
        model.resize(20 * 1024, 7);
        fs::write(dir.join("model.bin"), &model).unwrap();
        fs::write(dir.join("LICENSE"), "MIT").unwrap();
        let manifest = serde_json::json!({
            "format_version": 2, "id": "org.example.voice.tiny", "kind": "speech_to_text", "version": "1.0.0",
            "name": "Voice tiny", "license": "MIT", "attribution": "test", "engine": {"abi": 1},
            "files": [
                {"path": "model.bin", "sha256": sha256_hex(&model), "size": model.len()},
                {"path": "LICENSE", "sha256": sha256_hex(b"MIT"), "size": 3}
            ],
            "speech_to_text": {"format": "whisper.cpp-ggml", "languages": ["en", "hi"]}
        });
        fs::write(dir.join("pack.json"), serde_json::to_vec_pretty(&manifest).unwrap()).unwrap();
        let zipped = base.join("voice.zip");
        zip(&dir, &zipped).unwrap();
        let pack = speech::open_speech_pack(fs::File::open(&zipped).unwrap()).unwrap();
        assert_eq!(pack.model_size, model.len() as u64);
        let catalog = base.join("catalog");
        registry::build_with_limits(&catalog, &[dir.to_string_lossy().into(), fixture_packs().join("org.example.theme.light").to_string_lossy().into()], limits).unwrap();
        let index: serde_json::Value = serde_json::from_slice(&fs::read(catalog.join("catalog.json")).unwrap()).unwrap();
        let entry = index["packs"].as_array().unwrap().iter().find(|p| p["id"] == "org.example.voice.tiny").unwrap();
        assert_eq!(entry["kind"], "speech_to_text");
        assert_eq!(entry["languages"], serde_json::json!(["en", "hi"]));
        let object = catalog.join("objects").join(format!("{}.zip", entry["sha256"].as_str().unwrap()));
        assert_eq!(fs::read(&object).unwrap(), fs::read(&zipped).unwrap(), "same deterministic stored ZIP");
        // A tampered model is refused before anything is published.
        fs::write(dir.join("model.bin"), [&model[..100], &[0u8], &model[101..]].concat()).unwrap();
        assert!(registry::build_with_limits(&base.join("bad"), &[dir.to_string_lossy().into()], limits).unwrap_err().contains("model.bin"));
        assert!(!base.join("bad/catalog.json").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn translation_model_packs_are_stored_verified_and_published_with_their_languages() {
        let base = std::env::temp_dir().join(format!("packtool-translate-{}", std::process::id()));
        let dir = base.join("src/org.example.translate.en-indic");
        fs::create_dir_all(&dir).unwrap();
        // Parameterized limits mirror the production tiering (translation > speech > typing,
        // and two translation packs > typing_catalog) without writing ~800 MiB to temp storage.
        let limits = registry::RegistryLimits {
            typing_pack: 16 * 1024,
            speech_pack: 32 * 1024,
            translation_pack: 128 * 1024,
            sign_pack: 64 * 1024,
            typing_catalog: 64 * 1024,
            model_catalog: 256 * 1024,
        };
        let model_size = 40 * 1024;
        // Synthetic CTranslate2 header + filler: a format fixture, not a model. Larger than the
        // parameterized speech limit, which translation packs may exceed.
        let mut model = 6u32.to_le_bytes().to_vec();
        model.extend_from_slice(&16u16.to_le_bytes());
        model.extend_from_slice(b"TransformerSpec\0");
        model.resize(model_size, 3);
        let vocabulary = br#"["<s>", "<blank>", "</s>", "<unk>", "eng_Latn", "hin_Deva", "asm_Beng"]"#.to_vec();
        let files: Vec<(&str, Vec<u8>)> = vec![
            ("model.bin", model),
            ("config.json", br#"{"add_source_eos": true, "decoder_start_token": "</s>"}"#.to_vec()),
            ("source_vocabulary.json", vocabulary.clone()),
            ("target_vocabulary.json", vocabulary),
            ("source.spm", b"spm".to_vec()),
            ("target.spm", b"spm".to_vec()),
            ("LICENSE", b"MIT".to_vec()),
        ];
        for (name, data) in &files {
            fs::write(dir.join(name), data).unwrap();
        }
        let manifest = serde_json::json!({
            "format_version": 2, "id": "org.example.translate.en-indic", "kind": "translation", "version": "1.0.0",
            "name": "English to Indic", "license": "MIT", "attribution": "test", "engine": {"abi": 1},
            "files": files.iter().map(|(name, data)| serde_json::json!({"path": name, "sha256": sha256_hex(data), "size": data.len()})).collect::<Vec<_>>(),
            "translation": {"format": "ctranslate2", "preprocessing": "indictrans2", "source_languages": ["en"], "target_languages": ["hi", "as"]}
        });
        fs::write(dir.join("pack.json"), serde_json::to_vec_pretty(&manifest).unwrap()).unwrap();
        let zipped = base.join("translate.zip");
        zip(&dir, &zipped).unwrap();
        let pack = translation::open_translation_pack(fs::File::open(&zipped).unwrap()).unwrap();
        assert_eq!(pack.regions["model.bin"].size, model_size as u64);
        // The opposite direction as a second pack: together over the typing packs' catalog budget.
        let reverse = base.join("src/org.example.translate.indic-en");
        fs::create_dir_all(&reverse).unwrap();
        for (name, data) in &files {
            fs::write(reverse.join(name), data).unwrap();
        }
        let mut reverse_manifest = manifest.clone();
        reverse_manifest["id"] = "org.example.translate.indic-en".into();
        reverse_manifest["translation"]["source_languages"] = serde_json::json!(["hi", "as"]);
        reverse_manifest["translation"]["target_languages"] = serde_json::json!(["en"]);
        fs::write(reverse.join("pack.json"), serde_json::to_vec_pretty(&reverse_manifest).unwrap()).unwrap();
        let catalog = base.join("catalog");
        registry::build_with_limits(&catalog, &[dir.to_string_lossy().into(), reverse.to_string_lossy().into()], limits).unwrap();
        let index: serde_json::Value = serde_json::from_slice(&fs::read(catalog.join("catalog.json")).unwrap()).unwrap();
        let entry = &index["packs"][0];
        assert_eq!((entry["kind"].as_str(), &entry["languages"]), (Some("translation"), &serde_json::json!(["en", "hi", "as"])));
        assert_eq!(index["packs"][1]["languages"], serde_json::json!(["hi", "as", "en"]));
        let object = catalog.join("objects").join(format!("{}.zip", entry["sha256"].as_str().unwrap()));
        assert_eq!(fs::read(&object).unwrap(), fs::read(&zipped).unwrap(), "same deterministic stored ZIP");
        // A vocabulary without a tag for an offered language is refused before publishing.
        let mut broken = manifest.clone();
        broken["translation"]["target_languages"] = serde_json::json!(["bn"]);
        fs::write(dir.join("pack.json"), serde_json::to_vec_pretty(&broken).unwrap()).unwrap();
        assert!(registry::build_with_limits(&base.join("bad"), &[dir.to_string_lossy().into()], limits).unwrap_err().contains("has no ben_Beng tag"));
        assert!(!base.join("bad/catalog.json").exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn sign_language_model_packs_are_stored_verified_and_published() {
        let base = std::env::temp_dir().join(format!("packtool-sign-{}", std::process::id()));
        let dir = base.join("src/org.example.sign.isl");
        fs::create_dir_all(&dir).unwrap();
        let limits = registry::RegistryLimits {
            typing_pack: 16 * 1024,
            speech_pack: 32 * 1024,
            translation_pack: 128 * 1024,
            sign_pack: 64 * 1024,
            typing_catalog: 64 * 1024,
            model_catalog: 256 * 1024,
        };
        let mut model = vec![0x1c, 0x00, 0x00, 0x00, b'T', b'F', b'L', b'3'];
        model.resize(20 * 1024, 5);
        let labels = br#"["A", "B", "C"]"#.to_vec();
        let files: Vec<(&str, Vec<u8>)> = vec![
            ("model.tflite", model.clone()),
            ("labels.json", labels),
            ("LICENSE", b"MIT".to_vec()),
        ];
        for (name, data) in &files {
            fs::write(dir.join(name), data).unwrap();
        }
        let manifest = serde_json::json!({
            "format_version": 2, "id": "org.example.sign.isl", "kind": "sign_language", "version": "1.0.0",
            "name": "ISL Fingerspelling", "license": "MIT", "attribution": "test", "engine": {"abi": 1},
            "files": files.iter().map(|(name, data)| serde_json::json!({"path": name, "sha256": sha256_hex(data), "size": data.len()})).collect::<Vec<_>>(),
            "sign_language": {
                "runtime": "tflite",
                "sign_language": "ins",
                "output_language": "en",
                "mode": "static_hand2d",
                "preprocessing": "hand21_xy_wrist_norm"
            }
        });
        fs::write(dir.join("pack.json"), serde_json::to_vec_pretty(&manifest).unwrap()).unwrap();
        let zipped = base.join("sign.zip");
        zip(&dir, &zipped).unwrap();
        let pack = sign::open_sign_pack(fs::File::open(&zipped).unwrap()).unwrap();
        assert_eq!(pack.model_size, model.len() as u64);
        assert_eq!(pack.labels, vec!["A", "B", "C"]);
        let catalog = base.join("catalog");
        registry::build_with_limits(&catalog, &[dir.to_string_lossy().into()], limits).unwrap();
        let index: serde_json::Value = serde_json::from_slice(&fs::read(catalog.join("catalog.json")).unwrap()).unwrap();
        let entry = &index["packs"][0];
        assert_eq!(entry["kind"], "sign_language");
        assert_eq!(entry["languages"], serde_json::json!(["ins", "en"]));
        let object = catalog.join("objects").join(format!("{}.zip", entry["sha256"].as_str().unwrap()));
        assert_eq!(fs::read(&object).unwrap(), fs::read(&zipped).unwrap());
        fs::write(dir.join("model.tflite"), [&model[..100], &[0u8], &model[101..]].concat()).unwrap();
        assert!(registry::build_with_limits(&base.join("bad"), &[dir.to_string_lossy().into()], limits).unwrap_err().contains("model.tflite"));
        assert!(!base.join("bad/catalog.json").exists());
        fs::remove_dir_all(base).unwrap();
    }
}
