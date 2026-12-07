//! Local-only registry preparation. Immutable objects first, one atomic catalog rename last.
use serde::Serialize;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::Path,
};
use unsigned_resource_format::{
    container::{sha256_hex, write_zip, write_zip_storing, MAX_PACK_BYTES},
    sign::{open_sign_pack, ENGINE_FILES as SIGN_ENGINE_FILES, MAX_SIGN_PACK_BYTES},
    speech::{open_speech_pack, MAX_SPEECH_PACK_BYTES, MODEL_FILE},
    translation::{open_translation_pack, ENGINE_FILES, MAX_TRANSLATION_PACK_BYTES},
    Pack, Payload, Requirement, ResourceKind, MANIFEST,
};

/// Size limits enforced when assembling a registry catalog.
#[derive(Clone, Copy)]
pub(crate) struct RegistryLimits {
    pub typing_pack: u64,
    pub speech_pack: u64,
    pub translation_pack: u64,
    pub sign_pack: u64,
    pub typing_catalog: usize,
    pub model_catalog: usize,
}

impl RegistryLimits {
    pub const DEFAULT: Self = Self {
        typing_pack: MAX_PACK_BYTES,
        speech_pack: MAX_SPEECH_PACK_BYTES,
        translation_pack: MAX_TRANSLATION_PACK_BYTES,
        sign_pack: MAX_SIGN_PACK_BYTES,
        typing_catalog: 256 * 1024 * 1024,
        model_catalog: 1024 * 1024 * 1024,
    };

    /// Largest file any kind may have (translation models by default).
    fn max_model_pack(self) -> u64 {
        self.translation_pack.max(self.speech_pack).max(self.sign_pack).max(self.typing_pack)
    }

    /// Size limit of a kind: model packs have their own, typing packs 32 MiB by default.
    fn for_kind(self, kind: ResourceKind) -> u64 {
        match kind {
            ResourceKind::SpeechToText => self.speech_pack,
            ResourceKind::Translation => self.translation_pack,
            ResourceKind::SignLanguage => self.sign_pack,
            _ => self.typing_pack,
        }
    }
}

#[derive(Serialize)]
struct Entry {
    id: String,
    version: String,
    kind: ResourceKind,
    name: String,
    languages: Vec<String>,
    dependencies: Vec<Requirement>,
    size: usize,
    sha256: String,
    license: String,
    attribution: String,
    install: Vec<Reference>,
}
#[derive(Serialize)]
struct Reference {
    id: String,
    version: String,
}
struct Source {
    pack: Pack,
    bytes: Vec<u8>,
}

/// Reads at most the largest model-pack limit; [`source`] applies each kind's own limit.
fn read(path: &Path, max_bytes: u64) -> Result<Vec<u8>, String> {
    let metadata = fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    if !metadata.is_file() || metadata.len() > max_bytes {
        return Err(format!("unsafe or oversized file {}", path.display()));
    }
    let mut bytes = Vec::new();
    File::open(path)
        .map_err(|e| e.to_string())?
        .take(max_bytes + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    if bytes.len() as u64 > max_bytes {
        return Err("file exceeds the model pack limit".into());
    }
    Ok(bytes)
}
fn source(path: &Path, limits: RegistryLimits) -> Result<Source, String> {
    if fs::symlink_metadata(path)
        .map_err(|e| e.to_string())?
        .file_type()
        .is_symlink()
    {
        return Err("source symlink refused".into());
    }
    let max_bytes = limits.max_model_pack();
    let bytes = if path.is_dir() {
        let manifest_bytes = read(&path.join(MANIFEST), max_bytes)?;
        let manifest = unsigned_resource_format::Manifest::parse(&manifest_bytes)
            .map_err(|e| e.to_string())?;
        let limit = limits.for_kind(manifest.kind);
        if manifest.files.len() >= 64
            || manifest
                .files
                .iter()
                .map(|f| f.size)
                .try_fold(0u64, |n, size| n.checked_add(size))
                .is_none_or(|n| n > limit)
        {
            return Err("source pack exceeds container limits".into());
        }
        let mut files = vec![(MANIFEST.to_owned(), manifest_bytes)];
        let mut total = files[0].1.len() as u64;
        for file in &manifest.files {
            // Never follow an author-controlled directory symlink outside the source.
            let mut parent = path.to_path_buf();
            for part in file.path.split('/') {
                parent.push(part);
                if fs::symlink_metadata(&parent)
                    .map_err(|e| e.to_string())?
                    .file_type()
                    .is_symlink()
                {
                    return Err("source symlink refused".into());
                }
            }
            let data = read(&path.join(&file.path), max_bytes)?;
            total += data.len() as u64;
            if total > limit {
                return Err("source pack exceeds container limits".into());
            }
            files.push((file.path.clone(), data));
        }
        if manifest.kind == ResourceKind::SpeechToText {
            // Stored, so clients read the model in place instead of extracting a copy.
            write_zip_storing(&files, &[MODEL_FILE]).map_err(|e| e.to_string())?
        } else if manifest.kind == ResourceKind::Translation {
            write_zip_storing(&files, &ENGINE_FILES).map_err(|e| e.to_string())?
        } else if manifest.kind == ResourceKind::SignLanguage {
            write_zip_storing(&files, &SIGN_ENGINE_FILES).map_err(|e| e.to_string())?
        } else {
            write_zip(&files).map_err(|e| e.to_string())?
        }
    } else {
        read(path, max_bytes)?
    };
    let peeked = unsigned_resource_format::container::peek_manifest(&bytes).map_err(|e| format!("{}: {e}", path.display()))?;
    if peeked.kind == ResourceKind::SpeechToText {
        // Same streamed verification the apps run before installing a model.
        let speech = open_speech_pack(std::io::Cursor::new(&bytes)).map_err(|e| format!("{}: {e}", path.display()))?;
        if !speech.manifest.requires.is_empty() {
            return Err(format!("{}: speech models cannot require other packs", path.display()));
        }
        let pack = Pack { manifest: speech.manifest, payload: Payload::SpeechToText(speech.header) };
        return Ok(Source { pack, bytes });
    }
    if peeked.kind == ResourceKind::Translation {
        let model = open_translation_pack(std::io::Cursor::new(&bytes)).map_err(|e| format!("{}: {e}", path.display()))?;
        if !model.manifest.requires.is_empty() {
            return Err(format!("{}: translation models cannot require other packs", path.display()));
        }
        let pack = Pack { manifest: model.manifest, payload: Payload::Translation(model.header) };
        return Ok(Source { pack, bytes });
    }
    if peeked.kind == ResourceKind::SignLanguage {
        let model = open_sign_pack(std::io::Cursor::new(&bytes)).map_err(|e| format!("{}: {e}", path.display()))?;
        if !model.manifest.requires.is_empty() {
            return Err(format!("{}: sign language models cannot require other packs", path.display()));
        }
        let pack = Pack { manifest: model.manifest, payload: Payload::SignLanguage(model.header) };
        return Ok(Source { pack, bytes });
    }
    if bytes.len() as u64 > limits.typing_pack {
        return Err(format!("{}: file exceeds 32 MiB", path.display()));
    }
    let pack = Pack::from_zip(&bytes).map_err(|e| format!("{}: {e}", path.display()))?;
    Ok(Source { pack, bytes })
}
fn closure<'a>(
    item: &'a Source,
    sources: &'a [Source],
    selected: &mut BTreeMap<String, &'a Source>,
    visiting: &mut BTreeSet<String>,
) -> Result<(), String> {
    let id = &item.pack.manifest.id;
    if !visiting.insert(id.clone()) {
        return Err(format!("dependency cycle at {id}"));
    }
    if let Some(old) = selected.insert(id.clone(), item) {
        if old.pack.manifest.version != item.pack.manifest.version {
            return Err(format!("conflicting versions of {id}"));
        }
    }
    for dep in &item.pack.manifest.requires {
        let found = sources.iter().rev().find(|s| {
            s.pack.manifest.id == dep.id
                && unsigned_resource_format::version_matches(&dep.version, &s.pack.manifest.version)
        });
        match found {
            Some(found) => closure(found, sources, selected, visiting)?,
            None if dep.optional => (),
            None => return Err(format!("{id} needs {} {}", dep.id, dep.version)),
        }
    }
    visiting.remove(id);
    Ok(())
}

pub fn build(out: &Path, inputs: &[String]) -> Result<(), String> {
    build_with_limits(out, inputs, RegistryLimits::DEFAULT)
}

pub(crate) fn build_with_limits(out: &Path, inputs: &[String], limits: RegistryLimits) -> Result<(), String> {
    let mut paths = Vec::new();
    for input in inputs {
        let path = Path::new(input);
        if path.join(MANIFEST).is_file() || path.is_file() {
            paths.push(path.to_path_buf());
        } else {
            for child in fs::read_dir(path).map_err(|e| e.to_string())? {
                let child = child.map_err(|e| e.to_string())?.path();
                if child.join(MANIFEST).is_file() || child.extension().is_some_and(|e| e == "zip") {
                    paths.push(child);
                }
            }
        }
    }
    if paths.is_empty() || paths.len() > 512 {
        return Err("catalog needs 1–512 packs".into());
    }
    let mut sources = Vec::new();
    let (mut typing, mut models) = (0usize, 0usize);
    // Sources are held in memory while the closure is checked; keep the whole run bounded:
    // 256 MiB of typing packs and, separately, 1 GiB of model packs (each up to its kind's limit).
    for path in paths {
        let item = source(&path, limits)?;
        let total = if limits.for_kind(item.pack.manifest.kind) > limits.typing_pack {
            &mut models
        } else {
            &mut typing
        };
        *total = total.saturating_add(item.bytes.len());
        if typing > limits.typing_catalog {
            return Err("catalog typing pack ZIPs exceed 256 MiB".into());
        }
        if models > limits.model_catalog {
            return Err("catalog model pack ZIPs exceed 1 GiB".into());
        }
        sources.push(item);
    }
    sources.sort_by(|a, b| {
        a.pack.manifest.id.cmp(&b.pack.manifest.id).then_with(|| {
            semver::Version::parse(&a.pack.manifest.version)
                .unwrap()
                .cmp(&semver::Version::parse(&b.pack.manifest.version).unwrap())
        })
    });
    let mut seen = BTreeSet::new();
    for item in &sources {
        let m = &item.pack.manifest;
        if m.name.chars().count() > 256
            || m.version.len() > 128
            || m.license.len() > 1024
            || m.attribution
                .as_ref()
                .is_some_and(|s| s.chars().count() > 65536)
            || m.requires.len() > 64
        {
            return Err(format!("{}: registry metadata exceeds limits", m.id));
        }
        if !seen.insert((&m.id, &m.version)) {
            return Err(format!("duplicate {} {}", m.id, m.version));
        }
        let mut chosen = BTreeMap::new();
        closure(item, &sources, &mut chosen, &mut BTreeSet::new())?;
        if chosen.len() > 64 {
            return Err("install closure exceeds 64 packs".into());
        }
        if matches!(m.kind, ResourceKind::SpeechToText | ResourceKind::Translation | ResourceKind::SignLanguage) {
            continue; // verified by the streamed model check; no dependencies, not a typing-store pack
        }
        // The exact shared resolver checks payload/dependency kinds, scripts and cross-references too.
        let mut manager = transliterator::PackManager::new();
        for pack in chosen.values() {
            manager
                .add_imported(pack.bytes.clone())
                .map_err(|e| e.to_string())?;
        }
        manager.build_store();
        for pack in manager.list() {
            if let Some(problem) = pack.problem {
                return Err(format!("{}: {problem}", pack.info.id));
            }
        }
    }
    fs::create_dir_all(out.join("objects")).map_err(|e| e.to_string())?;
    // Serialise writers. A crash can leave this lock; operator removes it only after checking no builder runs.
    let lock_path = out.join(".build-lock");
    let _lock = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&lock_path)
        .map_err(|e| format!("catalog builder locked: {e}"))?;
    let result = (|| {
        let mut entries = Vec::new();
        for item in &sources {
            let m = &item.pack.manifest;
            let mut chosen = BTreeMap::new();
            closure(item, &sources, &mut chosen, &mut BTreeSet::new())?;
            let install = chosen
                .values()
                .map(|s| Reference {
                    id: s.pack.manifest.id.clone(),
                    version: s.pack.manifest.version.clone(),
                })
                .collect();
            let hash = sha256_hex(&item.bytes);
            let target = out.join("objects").join(format!("{hash}.zip"));
            if target.exists() {
                // Objects are immutable; compare the whole file (speech packs included).
                if sha256_hex(&read(&target, limits.max_model_pack())?) != hash {
                    return Err("existing object is corrupt".into());
                }
            } else {
                atomic_write(&target, &item.bytes)?;
            }
            entries.push(Entry {
                id: m.id.clone(),
                version: m.version.clone(),
                kind: m.kind,
                name: m.name.clone(),
                languages: match (&m.speech_to_text, &m.translation, &m.sign_language) {
                    (Some(speech), _, _) => speech.languages.clone(),
                    (_, Some(translation), _) => {
                        let mut all = translation.source_languages.clone();
                        for language in &translation.target_languages {
                            if !all.contains(language) {
                                all.push(language.clone());
                            }
                        }
                        all
                    }
                    (_, _, Some(sign)) => {
                        let mut all = vec![sign.sign_language.clone()];
                        if let Some(out) = &sign.output_language {
                            if !all.contains(out) {
                                all.push(out.clone());
                            }
                        }
                        all
                    }
                    _ => m.language.clone().into_iter().collect(),
                },
                dependencies: m.requires.clone(),
                size: item.bytes.len(),
                sha256: hash,
                license: m.license.clone(),
                attribution: m.attribution.clone().unwrap_or_default(),
                install,
            });
        }
        File::open(out.join("objects"))
            .and_then(|f| f.sync_all())
            .map_err(|e| e.to_string())?;
        let mut json =
            serde_json::to_vec_pretty(&serde_json::json!({"schema_version":1,"packs":entries}))
                .map_err(|e| e.to_string())?;
        json.push(b'\n');
        if json.len() > 4 * 1024 * 1024 {
            return Err("catalog index exceeds 4 MiB".into());
        }
        atomic_write(&out.join("catalog.json"), &json)?;
        println!(
            "{} validated registry versions in {} (local only, unsigned)",
            entries.len(),
            out.display()
        );
        Ok(())
    })();
    fs::remove_file(lock_path).map_err(|e| e.to_string())?;
    result
}
fn atomic_write(target: &Path, bytes: &[u8]) -> Result<(), String> {
    let tmp = target.with_extension(format!("tmp-{}", std::process::id()));
    let result = (|| {
        let mut file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&tmp)
            .map_err(|e| e.to_string())?;
        file.write_all(bytes)
            .and_then(|_| file.sync_all())
            .map_err(|e| e.to_string())?;
        fs::rename(&tmp, target).map_err(|e| e.to_string())?;
        File::open(target.parent().unwrap())
            .and_then(|f| f.sync_all())
            .map_err(|e| e.to_string())
    })();
    if tmp.exists() {
        let _ = fs::remove_file(tmp);
    }
    result
}
