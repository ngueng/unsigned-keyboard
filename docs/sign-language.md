# Sign Language Input

Unsigned Keyboard supports offline, on-device video sign language input backed by loadable `sign_language` model packs. Model files live in verified loadable packs, and all camera frames stay on the device.

## Pack format

A sign language pack is a standard ZIP archive containing `manifest.json`, `model.tflite`, and `labels.json`. Both `model.tflite` and `labels.json` are stored uncompressed (`STORED`) so Android can memory-map `model.tflite` directly from the verified pack archive.

Maximum pack size is `128 MiB` (`4 MiB` for `labels.json`).

### Manifest fields

```json
{
  "format": 1,
  "id": "in.unsigned.sign.asl-fingerspelling",
  "version": "1.0.0",
  "kind": "sign_language",
  "name": "ASL Fingerspelling",
  "languages": ["asl", "en"],
  "license": "Apache-2.0",
  "attribution": "...",
  "sign_language": {
    "runtime": "tflite",
    "sign_language": "asl",
    "output_language": "en",
    "mode": "static_hand2d",
    "preprocessing": "hand21_xy_wrist_norm",
    "confidence_threshold": 0.70,
    "hold_ms": 700,
    "cooldown_ms": 500,
    "smoothing_window": 5,
    "uppercase_output": false
  },
  "files": [
    { "path": "model.tflite", "sha256": "...", "size": 123456 },
    { "path": "labels.json", "sha256": "...", "size": 256 }
  ]
}
```

- `runtime`: `"tflite"` (TFLite FlatBuffer magic `TFL3` verified by `unsigned-resource-format`).
- `mode`: `"static_hand2d"`, `"static_hand3d"`, or `"sequence"` (requires `sequence_length` in `2..256`).
- `preprocessing`: `"hand21_xy_wrist_norm"`, `"hand21_xyz_wrist_norm"`, `"hand21_xy_raw"`, or `"hand21_xyz_raw"`.
- `labels.json`: JSON array of non-empty class strings matching the model output tensor indices. Special labels `space` / `<space>` commit a space, `del` / `delete` / `backspace` trigger backspace, and `nothing` / `blank` / `none` / `<blank>` are treated as idle.

## Verification and storage

- `crates/resource-format/src/sign.rs` validates the manifest, `SignOptions` bounds, stored entries, SHA-256 digests, `TFL3` header, and `labels.json`.
- `crates/packtool` builds and indexes `sign_language` packs into the static pack registry (`RegistryLimits.sign_pack`).
- `bindings/android/src/translate.rs` exposes `Engine.signPack(path)` over JNI, returning validated metadata, labels, and exact byte offsets/lengths for `model.tflite` and `labels.json`.
- Android stores installed sign packs under `noBackupFilesDir/sign` via `SignModels`, isolated from the typing pack store.

## On-device runtime

1. `SignInput` opens the selected camera (front by default) via Camera2 on a background thread and streams frames to `SignPanel`'s `TextureView` preview and an `ImageReader`.
2. `SignTfliteRunner` memory-maps `model.tflite` from the verified pack ZIP and runs TFLite inference on either preprocessed 21-point hand landmarks (with `SignSequenceBuffer` for `sequence` mode) or 4D image input tensors.
3. `SignLabelDecoder` decodes probabilities or unnormalized logits (via softmax) into the top class prediction.
4. `SignRecognizer` applies majority-vote temporal smoothing (`smoothing_window`), confidence gating (`confidence_threshold`), dwell-to-commit (`hold_ms`), and post-commit debounce (`cooldown_ms`), then commits recognized text or backspace to the active `InputConnection`.

## Usage

1. Open **Settings → Sign language** to import a local `.zip` pack or browse the pack registry.
2. Pin **Sign language** in **Settings → Toolbar** (or open it from the toolbar overflow) to launch the sign input panel.
3. Grant camera permission when prompted. Hold a sign steady until the progress bar fills to commit it, or use the **Flip**, **Space**, and **Delete** controls in the panel.
4. Adjust hold duration, cooldown, confidence threshold, output case, and default camera facing in **Settings → Sign language**.
