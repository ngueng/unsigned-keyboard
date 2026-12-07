//! Speech and translation pack inspection and IndicTrans2 pre/post-processing JNI exports.

use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use serde_json::json;

use crate::jni_helpers::{jni_catch, result_string, string};

/// Stream-verify a speech model pack file on disk (sizes, SHA-256s, GGML header) without
/// loading it or touching the typing engine. Returns its manifest and the stored model region.
#[no_mangle]
pub extern "C" fn Java_in_unsigned_keyboard_Engine_speechPack(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    jni_catch(&mut env, std::ptr::null_mut(), |env| {
        let path = string(env, &path);
        let result = std::fs::File::open(&path)
            .map_err(|e| format!("voice model file: {e}"))
            .and_then(|file| {
                transliterator::format::speech::open_speech_pack(std::io::BufReader::new(file))
                    .map_err(|e| e.to_string())
            })
            .and_then(|pack| {
                let speech = pack
                    .manifest
                    .speech_to_text
                    .as_ref()
                    .ok_or_else(|| "speech pack missing speech_to_text metadata".to_string())?;
                Ok(json!({
                    "id": pack.manifest.id, "version": pack.manifest.version, "name": pack.manifest.name,
                    "license": pack.manifest.license, "attribution": pack.manifest.attribution,
                    "languages": speech.languages, "format": speech.format,
                    "multilingual": pack.header.multilingual, "ftype": pack.header.ftype,
                    "model_offset": pack.model_offset, "model_size": pack.model_size,
                    "sha256": pack.sha256, "size": pack.size,
                })
                .to_string())
            });
        result_string(env, result)
    })
}

/// Stream-verify a translation model pack file on disk (sizes, SHA-256s, CTranslate2 header,
/// vocabulary tags) without loading it. Returns its manifest, directions and the stored
/// region of every engine file.
#[no_mangle]
pub extern "C" fn Java_in_unsigned_keyboard_Engine_translationPack(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    jni_catch(&mut env, std::ptr::null_mut(), |env| {
        let path = string(env, &path);
        let result = std::fs::File::open(&path)
            .map_err(|e| format!("translation model file: {e}"))
            .and_then(|file| {
                transliterator::format::translation::open_translation_pack(
                    std::io::BufReader::new(file),
                )
                .map_err(|e| e.to_string())
            })
            .and_then(|pack| {
                let options = pack
                    .manifest
                    .translation
                    .as_ref()
                    .ok_or_else(|| "translation pack missing translation metadata".to_string())?;
                let regions: serde_json::Map<String, serde_json::Value> = pack
                    .regions
                    .iter()
                    .map(|(name, r)| (name.clone(), json!([r.offset, r.size])))
                    .collect();
                Ok(json!({
                    "id": pack.manifest.id, "version": pack.manifest.version, "name": pack.manifest.name,
                    "license": pack.manifest.license, "attribution": pack.manifest.attribution,
                    "format": options.format, "preprocessing": options.preprocessing,
                    "source_languages": options.source_languages, "target_languages": options.target_languages,
                    "regions": regions, "sha256": pack.sha256, "size": pack.size,
                })
                .to_string())
            });
        result_string(env, result)
    })
}

#[no_mangle]
pub extern "C" fn Java_in_unsigned_keyboard_Engine_signPack(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    jni_catch(&mut env, std::ptr::null_mut(), |env| {
        let path = string(env, &path);
        let result = std::fs::File::open(&path)
            .map_err(|e| format!("sign language model file: {e}"))
            .and_then(|file| {
                transliterator::format::sign::open_sign_pack(std::io::BufReader::new(file))
                    .map_err(|e| e.to_string())
            })
            .and_then(|pack| {
                let options = pack
                    .manifest
                    .sign_language
                    .as_ref()
                    .ok_or_else(|| "sign language pack missing sign_language metadata".to_string())?;
                Ok(json!({
                    "id": pack.manifest.id, "version": pack.manifest.version, "name": pack.manifest.name,
                    "license": pack.manifest.license, "attribution": pack.manifest.attribution,
                    "runtime": options.runtime, "sign_language": options.sign_language,
                    "output_language": options.output_language,
                    "mode": options.mode, "preprocessing": options.preprocessing,
                    "confidence_threshold": options.confidence_threshold,
                    "hold_ms": options.hold_ms, "cooldown_ms": options.cooldown_ms,
                    "smoothing_window": options.smoothing_window,
                    "sequence_length": options.sequence_length,
                    "uppercase_output": options.uppercase_output,
                    "labels": pack.labels,
                    "model_offset": pack.model_offset, "model_size": pack.model_size,
                    "labels_offset": pack.labels_offset, "labels_size": pack.labels_size,
                    "sha256": pack.sha256, "size": pack.size,
                })
                .to_string())
            });
        result_string(env, result)
    })
}

/// IndicTrans2 input for `text`: JSON {source_tag, target_tag, target, segments:[{source,…}]}.
#[no_mangle]
pub extern "C" fn Java_in_unsigned_keyboard_Engine_translationPrepare(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
    source: JString,
    target: JString,
) -> jstring {
    jni_catch(&mut env, std::ptr::null_mut(), |env| {
        let (text, source, target) = (
            string(env, &text),
            string(env, &source),
            string(env, &target),
        );
        let result = transliterator::translation::prepare(&text, &source, &target)
            .map_err(|e| e.to_string())
            .and_then(|prepared| serde_json::to_string(&prepared).map_err(|e| e.to_string()));
        result_string(env, result)
    })
}

/// Text from raw engine outputs (one per segment of `prepared`).
#[no_mangle]
pub extern "C" fn Java_in_unsigned_keyboard_Engine_translationFinish(
    mut env: JNIEnv,
    _class: JClass,
    prepared: JString,
    outputs: JObjectArray,
) -> jstring {
    jni_catch(&mut env, std::ptr::null_mut(), |env| {
        let prepared = string(env, &prepared);
        let count = env.get_array_length(&outputs).unwrap_or(0).max(0);
        let mut raw = Vec::with_capacity(count as usize);
        for i in 0..count {
            let item = env.get_object_array_element(&outputs, i).map(JString::from);
            match item {
                Ok(item) => {
                    raw.push(string(env, &item));
                    let _ = env.delete_local_ref(item);
                }
                Err(e) => return result_string(env, Err(e.to_string())),
            }
        }
        let result = serde_json::from_str::<transliterator::translation::Prepared>(&prepared)
            .map_err(|e| e.to_string())
            .and_then(|prepared| {
                transliterator::translation::finish(&prepared, &raw).map_err(|e| e.to_string())
            });
        result_string(env, result)
    })
}
