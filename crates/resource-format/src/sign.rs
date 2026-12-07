//! `sign_language` packs: an on-device TFLite sign language classifier plus its class labels.
//!
//! The payload keeps its upstream format: `model.tflite` (TensorFlow Lite / LiteRT FlatBuffer)
//! and `labels.json` (JSON array of class labels in output-index order). Like speech and
//! translation packs, sign language packs are never loaded into the typing engine:
//! [`open_sign_pack`] stream-verifies a pack on disk and reports where the stored model lies
//! inside the ZIP.

use std::io::{Read, Seek};

use serde::{Deserialize, Serialize};

use crate::model_pack::{archive, verify_model_pack};
use crate::{Manifest, ResourceError, ResourceKind, ValidationError};

pub const MODEL_FILE: &str = "model.tflite";
pub const LABELS_FILE: &str = "labels.json";
pub const ENGINE_FILES: [&str; 2] = [MODEL_FILE, LABELS_FILE];
pub const RUNTIME_TFLITE: &str = "tflite";
pub const MAX_SIGN_PACK_BYTES: u64 = 128 * 1024 * 1024;
const MAX_LABELS_BYTES: u64 = 4 * 1024 * 1024;
pub const HEADER_BYTES: usize = 8;

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum SignMode {
    StaticHand2d,
    StaticHand3d,
    Sequence,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum SignPreprocessing {
    Hand21XyWristNorm,
    Hand21XyzWristNorm,
    Hand21XyRaw,
    Hand21XyzRaw,
}

fn default_confidence_threshold() -> f32 {
    0.70
}

fn default_hold_ms() -> u32 {
    700
}

fn default_cooldown_ms() -> u32 {
    500
}

fn default_smoothing_window() -> u32 {
    5
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SignOptions {
    pub runtime: String,
    /// BCP 47 sign language tag (e.g. `ase` for ASL, `ins` for ISL).
    pub sign_language: String,
    /// Optional BCP 47 tag for the written text language produced (e.g. `en`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub output_language: Option<String>,
    pub mode: SignMode,
    pub preprocessing: SignPreprocessing,
    #[serde(default = "default_confidence_threshold")]
    pub confidence_threshold: f32,
    #[serde(default = "default_hold_ms")]
    pub hold_ms: u32,
    #[serde(default = "default_cooldown_ms")]
    pub cooldown_ms: u32,
    #[serde(default = "default_smoothing_window")]
    pub smoothing_window: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sequence_length: Option<u32>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub uppercase_output: bool,
}

impl SignOptions {
    pub fn validate(&self) -> Result<(), ValidationError> {
        if self.runtime != RUNTIME_TFLITE {
            return Err(ValidationError::new("sign_language.runtime", format!("must be {RUNTIME_TFLITE:?}")));
        }
        crate::validate_language(&self.sign_language, "sign_language.sign_language")?;
        if self.sign_language.contains('-') {
            return Err(ValidationError::new(
                "sign_language.sign_language",
                "must be a bare language subtag such as \"ase\" or \"ins\"",
            ));
        }
        if let Some(out) = &self.output_language {
            crate::validate_language(out, "sign_language.output_language")?;
        }
        if !self.confidence_threshold.is_finite() || self.confidence_threshold <= 0.0 || self.confidence_threshold > 1.0 {
            return Err(ValidationError::new(
                "sign_language.confidence_threshold",
                "must be in (0.0, 1.0]",
            ));
        }
        if !(100..=5000).contains(&self.hold_ms) {
            return Err(ValidationError::new("sign_language.hold_ms", "must be 100–5000 ms"));
        }
        if self.cooldown_ms > 5000 {
            return Err(ValidationError::new("sign_language.cooldown_ms", "must be 0–5000 ms"));
        }
        if !(1..=60).contains(&self.smoothing_window) {
            return Err(ValidationError::new("sign_language.smoothing_window", "must be 1–60 frames"));
        }
        match (self.mode, self.sequence_length) {
            (SignMode::Sequence, Some(n)) if (2..=256).contains(&n) => {}
            (SignMode::Sequence, _) => {
                return Err(ValidationError::new(
                    "sign_language.sequence_length",
                    "sequence mode requires sequence_length in 2–256",
                ));
            }
            (_, Some(_)) => {
                return Err(ValidationError::new(
                    "sign_language.sequence_length",
                    "only applies when mode is \"sequence\"",
                ));
            }
            (_, None) => {}
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TfliteHeader {
    pub identifier: String,
}

pub fn parse_tflite_header(bytes: &[u8]) -> Result<TfliteHeader, ValidationError> {
    if bytes.len() < HEADER_BYTES || &bytes[4..8] != b"TFL3" {
        return Err(ValidationError::new(MODEL_FILE, "is not a TFLite model (missing TFL3 identifier)"));
    }
    Ok(TfliteHeader { identifier: "TFL3".into() })
}

pub fn parse_labels(bytes: &[u8]) -> Result<Vec<String>, ValidationError> {
    let labels: Vec<String> = serde_json::from_slice(bytes)
        .map_err(|e| ValidationError::new(LABELS_FILE, format!("must be a JSON array of label strings: {e}")))?;
    if labels.is_empty() || labels.len() > 10_000 {
        return Err(ValidationError::new(LABELS_FILE, "must list 1–10000 labels"));
    }
    for (i, label) in labels.iter().enumerate() {
        if label.trim().is_empty() {
            return Err(ValidationError::new(format!("{LABELS_FILE}[{i}]"), "label cannot be empty"));
        }
    }
    Ok(labels)
}

#[derive(Debug, Clone, Serialize)]
pub struct SignPack {
    pub manifest: Manifest,
    pub header: TfliteHeader,
    pub labels: Vec<String>,
    pub model_offset: u64,
    pub model_size: u64,
    pub labels_offset: u64,
    pub labels_size: u64,
    pub sha256: String,
    pub size: u64,
}

pub fn open_sign_pack<R: Read + Seek>(reader: R) -> Result<SignPack, ResourceError> {
    let (verified, mut zip) = verify_model_pack(reader, ResourceKind::SignLanguage, MAX_SIGN_PACK_BYTES, HEADER_BYTES)?;
    let model = verified.entries.get(MODEL_FILE).ok_or_else(|| ValidationError::new("files", "needs model.tflite"))?;
    let model_offset =
        model.offset.ok_or_else(|| ValidationError::new(MODEL_FILE, "must be stored uncompressed in the ZIP"))?;
    let labels_entry =
        verified.entries.get(LABELS_FILE).ok_or_else(|| ValidationError::new("files", "needs labels.json"))?;
    let labels_offset =
        labels_entry.offset.ok_or_else(|| ValidationError::new(LABELS_FILE, "must be stored uncompressed in the ZIP"))?;
    let header = parse_tflite_header(&model.head)?;
    let entry = zip.by_name(LABELS_FILE).map_err(archive)?;
    if entry.size() > MAX_LABELS_BYTES {
        return Err(ValidationError::new(LABELS_FILE, "larger than 4 MiB").into());
    }
    let mut labels_bytes = Vec::new();
    entry.take(MAX_LABELS_BYTES).read_to_end(&mut labels_bytes).map_err(archive)?;
    let labels = parse_labels(&labels_bytes)?;
    Ok(SignPack {
        manifest: verified.manifest,
        header,
        labels,
        model_offset,
        model_size: model.size,
        labels_offset,
        labels_size: labels_entry.size,
        sha256: verified.sha256,
        size: verified.size,
    })
}
