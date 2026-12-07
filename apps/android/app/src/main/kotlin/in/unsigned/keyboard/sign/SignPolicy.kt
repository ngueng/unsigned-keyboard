package `in`.unsigned.keyboard.sign

import android.text.InputType
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

internal const val PREF_SIGN_HOLD_MS = "sign_hold_ms"
internal const val PREF_SIGN_COOLDOWN_MS = "sign_cooldown_ms"
internal const val PREF_SIGN_CONFIDENCE = "sign_confidence_threshold"
internal const val PREF_SIGN_UPPERCASE = "sign_uppercase_output"
internal const val PREF_SIGN_CAMERA_FACING = "sign_camera_facing"
internal const val CAMERA_FACING_FRONT = "front"
internal const val CAMERA_FACING_BACK = "back"
internal const val SIGN_PREF_PACK_DEFAULT = "pack"

internal enum class SignMode(val wire: String) {
    STATIC_HAND2D("static_hand2d"),
    STATIC_HAND3D("static_hand3d"),
    SEQUENCE("sequence");

    companion object {
        fun parse(value: String): SignMode =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unsupported sign_language mode: $value")
    }
}

internal enum class SignPreprocessing(val wire: String, val dimsPerLandmark: Int, val wristNormalized: Boolean) {
    HAND21_XY_WRIST_NORM("hand21_xy_wrist_norm", 2, true),
    HAND21_XYZ_WRIST_NORM("hand21_xyz_wrist_norm", 3, true),
    HAND21_XY_RAW("hand21_xy_raw", 2, false),
    HAND21_XYZ_RAW("hand21_xyz_raw", 3, false);

    val featureCount: Int get() = LANDMARK_COUNT * dimsPerLandmark

    companion object {
        const val LANDMARK_COUNT = 21

        fun parse(value: String): SignPreprocessing =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unsupported sign_language preprocessing: $value")
    }
}

internal data class SignOptions(
    val runtime: String,
    val signLanguage: String,
    val outputLanguage: String?,
    val mode: SignMode,
    val preprocessing: SignPreprocessing,
    val confidenceThreshold: Float = 0.70f,
    val holdMs: Int = 700,
    val cooldownMs: Int = 500,
    val smoothingWindow: Int = 5,
    val sequenceLength: Int? = null,
    val uppercaseOutput: Boolean = false,
) {
    init {
        require(runtime == "tflite") { "Unsupported runtime: $runtime" }
        require(confidenceThreshold > 0f && confidenceThreshold <= 1f && confidenceThreshold.isFinite()) {
            "confidence_threshold must be in (0, 1]"
        }
        require(holdMs in 100..5000) { "hold_ms must be in 100..5000" }
        require(cooldownMs in 0..5000) { "cooldown_ms must be in 0..5000" }
        require(smoothingWindow in 1..60) { "smoothing_window must be in 1..60" }
        if (mode == SignMode.SEQUENCE) {
            require(sequenceLength != null && sequenceLength in 2..256) {
                "sequence mode requires sequence_length in 2..256"
            }
        } else {
            require(sequenceLength == null) { "sequence_length is only valid for sequence mode" }
        }
    }

    fun withOverrides(
        confidenceOverride: Float? = null,
        holdMsOverride: Int? = null,
        cooldownMsOverride: Int? = null,
        uppercaseOverride: Boolean? = null,
    ): SignOptions = copy(
        confidenceThreshold = confidenceOverride?.coerceIn(0.1f, 0.99f) ?: confidenceThreshold,
        holdMs = holdMsOverride?.coerceIn(100, 5000) ?: holdMs,
        cooldownMs = cooldownMsOverride?.coerceIn(0, 5000) ?: cooldownMs,
        uppercaseOutput = uppercaseOverride ?: uppercaseOutput,
    )

    companion object {
        fun parse(json: JSONObject): SignOptions {
            val mode = SignMode.parse(json.getString("mode"))
            val seq = if (json.isNull("sequence_length") || !json.has("sequence_length")) null else json.getInt("sequence_length")
            val outLang = if (json.isNull("output_language")) null else json.optString("output_language").ifEmpty { null }
            return SignOptions(
                runtime = json.getString("runtime"),
                signLanguage = json.getString("sign_language"),
                outputLanguage = outLang,
                mode = mode,
                preprocessing = SignPreprocessing.parse(json.getString("preprocessing")),
                confidenceThreshold = json.optDouble("confidence_threshold", 0.70).toFloat(),
                holdMs = json.optInt("hold_ms", 700),
                cooldownMs = json.optInt("cooldown_ms", 500),
                smoothingWindow = json.optInt("smoothing_window", 5),
                sequenceLength = seq,
                uppercaseOutput = json.optBoolean("uppercase_output", false),
            )
        }
    }
}

internal object SignLandmarkPreprocessor {
    /**
     * Converts 21 hand landmarks into the feature vector expected by [preprocessing].
     * [landmarks] contains 21*(x, y, z) floats (length >= 63) or 21*(x, y) floats (length >= 42) for 2D modes.
     */
    fun preprocess(landmarks: FloatArray, preprocessing: SignPreprocessing): FloatArray {
        val count = SignPreprocessing.LANDMARK_COUNT
        val dims = preprocessing.dimsPerLandmark
        val inputStride = when {
            landmarks.size >= count * 3 -> 3
            dims == 2 && landmarks.size >= count * 2 -> 2
            else -> throw IllegalArgumentException("Expected at least ${count * dims} landmark coordinates, got ${landmarks.size}")
        }
        val out = FloatArray(count * dims)
        val wx = landmarks[0]
        val wy = landmarks[1]
        val wz = if (dims == 3) landmarks[2] else 0f

        if (!preprocessing.wristNormalized) {
            for (i in 0 until count) {
                val base = i * inputStride
                val dst = i * dims
                out[dst] = landmarks[base]
                out[dst + 1] = landmarks[base + 1]
                if (dims == 3) out[dst + 2] = landmarks[base + 2]
            }
            return out
        }

        var maxDist = 0f
        for (i in 0 until count) {
            val base = i * inputStride
            val dx = landmarks[base] - wx
            val dy = landmarks[base + 1] - wy
            val d = if (dims == 3) {
                val dz = landmarks[base + 2] - wz
                sqrt(dx * dx + dy * dy + dz * dz)
            } else {
                hypot(dx, dy)
            }
            if (d > maxDist) maxDist = d
        }
        val scale = if (maxDist > 1e-6f) maxDist else 1f
        for (i in 0 until count) {
            val base = i * inputStride
            val dst = i * dims
            out[dst] = (landmarks[base] - wx) / scale
            out[dst + 1] = (landmarks[base + 1] - wy) / scale
            if (dims == 3) out[dst + 2] = (landmarks[base + 2] - wz) / scale
        }
        return out
    }
}

internal class SignSequenceBuffer(val sequenceLength: Int, val featureDim: Int) {
    private val frames = ArrayDeque<FloatArray>(sequenceLength)

    init {
        require(sequenceLength >= 2) { "sequenceLength must be >= 2" }
        require(featureDim >= 1) { "featureDim must be >= 1" }
    }

    val size: Int get() = frames.size
    val isFull: Boolean get() = frames.size == sequenceLength

    fun push(frame: FloatArray): Boolean {
        require(frame.size == featureDim) { "Expected frame of length $featureDim, got ${frame.size}" }
        if (frames.size == sequenceLength) frames.removeFirst()
        frames.addLast(frame.copyOf())
        return frames.size == sequenceLength
    }

    fun toFlatArray(): FloatArray? {
        if (!isFull) return null
        val flat = FloatArray(sequenceLength * featureDim)
        var offset = 0
        for (frame in frames) {
            System.arraycopy(frame, 0, flat, offset, featureDim)
            offset += featureDim
        }
        return flat
    }

    fun clear() {
        frames.clear()
    }
}

internal data class SignPrediction(val labelIndex: Int, val label: String, val confidence: Float)

internal sealed interface SignCommit {
    data class Text(val value: String) : SignCommit
    data object Backspace : SignCommit
}

internal data class SignStep(
    val displayLabel: String?,
    val confidence: Float,
    val holdProgress: Float,
    val commit: SignCommit? = null,
)

/**
 * Decodes raw classifier scores (probabilities or unnormalized logits) into the top [SignPrediction].
 */
internal object SignLabelDecoder {
    fun decode(scores: FloatArray, labels: List<String>): SignPrediction? {
        if (scores.isEmpty() || labels.isEmpty()) return null
        val limit = minOf(scores.size, labels.size)
        var allProb = true
        var sum = 0.0
        var maxVal = Float.NEGATIVE_INFINITY
        for (i in 0 until limit) {
            val v = scores[i]
            if (!v.isFinite()) return null
            if (v < 0f || v > 1f) allProb = false
            sum += v
            if (v > maxVal) maxVal = v
        }
        val probs = if (allProb && sum in 0.98..1.02) {
            scores
        } else {
            val out = FloatArray(limit)
            var expSum = 0.0
            for (i in 0 until limit) {
                val e = exp((scores[i] - maxVal).toDouble())
                out[i] = e.toFloat()
                expSum += e
            }
            if (expSum <= 0.0) return null
            for (i in 0 until limit) out[i] = (out[i] / expSum).toFloat()
            out
        }
        var bestIdx = 0
        var bestScore = probs[0]
        for (i in 1 until limit) {
            if (probs[i] > bestScore) {
                bestScore = probs[i]
                bestIdx = i
            }
        }
        return SignPrediction(bestIdx, labels[bestIdx], bestScore.coerceIn(0f, 1f))
    }
}

/**
 * Temporal smoothing, confidence gating, hold-to-commit dwell timer, and post-commit cooldown.
 */
internal class SignRecognizer(private val options: SignOptions) {
    private data class Sample(val label: String, val confidence: Float)

    private val window = ArrayDeque<Sample>(options.smoothingWindow)
    private var activeLabel: String? = null
    private var holdStartMs: Long = -1L
    private var cooldownUntilMs: Long = 0L
    private var committedInHold: Boolean = false

    fun reset() {
        window.clear()
        activeLabel = null
        holdStartMs = -1L
        committedInHold = false
    }

    fun onNoHand(): SignStep {
        reset()
        return SignStep(displayLabel = null, confidence = 0f, holdProgress = 0f)
    }

    fun onFrame(prediction: SignPrediction?, nowMs: Long): SignStep {
        if (prediction == null || !prediction.confidence.isFinite()) {
            return onNoHand()
        }
        if (window.size == options.smoothingWindow) window.removeFirst()
        window.addLast(Sample(prediction.label, prediction.confidence))

        val smoothed = smoothedPrediction() ?: return SignStep(null, 0f, 0f)
        val rawLabel = smoothed.label
        if (isIgnoredLabel(rawLabel) || smoothed.confidence < options.confidenceThreshold) {
            activeLabel = null
            holdStartMs = -1L
            committedInHold = false
            return SignStep(displayLabel = null, confidence = smoothed.confidence, holdProgress = 0f)
        }

        val formatted = formatDisplayLabel(rawLabel, options.uppercaseOutput)
        if (nowMs < cooldownUntilMs) {
            return SignStep(displayLabel = formatted, confidence = smoothed.confidence, holdProgress = 0f)
        }

        if (activeLabel != rawLabel) {
            activeLabel = rawLabel
            holdStartMs = nowMs
            committedInHold = false
            return SignStep(displayLabel = formatted, confidence = smoothed.confidence, holdProgress = 0f)
        }

        if (committedInHold) {
            return SignStep(displayLabel = formatted, confidence = smoothed.confidence, holdProgress = 1f)
        }

        val elapsed = max(0L, nowMs - holdStartMs)
        val progress = (elapsed.toFloat() / options.holdMs.toFloat()).coerceIn(0f, 1f)
        if (elapsed >= options.holdMs) {
            committedInHold = true
            cooldownUntilMs = nowMs + options.cooldownMs
            val commit = toCommit(rawLabel, options.uppercaseOutput)
            return SignStep(displayLabel = formatted, confidence = smoothed.confidence, holdProgress = 1f, commit = commit)
        }
        return SignStep(displayLabel = formatted, confidence = smoothed.confidence, holdProgress = progress)
    }

    private fun smoothedPrediction(): Sample? {
        if (window.isEmpty()) return null
        val counts = LinkedHashMap<String, Int>()
        val confSum = LinkedHashMap<String, Float>()
        for (sample in window) {
            counts[sample.label] = (counts[sample.label] ?: 0) + 1
            confSum[sample.label] = (confSum[sample.label] ?: 0f) + sample.confidence
        }
        var bestLabel: String? = null
        var bestCount = -1
        var bestWeight = -1f
        for ((label, count) in counts) {
            val weight = confSum[label] ?: 0f
            if (count > bestCount || (count == bestCount && weight > bestWeight)) {
                bestLabel = label
                bestCount = count
                bestWeight = weight
            }
        }
        val winner = bestLabel ?: return null
        return Sample(winner, (confSum[winner] ?: 0f) / bestCount.toFloat())
    }

    companion object {
        private val IGNORED_LABELS = setOf("", "nothing", "blank", "none", "_", "<blank>", "<pad>")
        private val SPACE_LABELS = setOf("space", "<space>", " ")
        private val DELETE_LABELS = setOf("del", "delete", "backspace", "<del>")

        internal fun isIgnoredLabel(label: String): Boolean = label.trim().lowercase() in IGNORED_LABELS

        internal fun formatDisplayLabel(label: String, uppercase: Boolean): String {
            val lower = label.trim().lowercase()
            return when {
                lower in SPACE_LABELS -> "Space"
                lower in DELETE_LABELS -> "Backspace"
                uppercase -> label.trim().uppercase()
                else -> label.trim()
            }
        }

        internal fun toCommit(label: String, uppercase: Boolean): SignCommit {
            val lower = label.trim().lowercase()
            return when {
                lower in SPACE_LABELS -> SignCommit.Text(" ")
                lower in DELETE_LABELS -> SignCommit.Backspace
                uppercase -> SignCommit.Text(label.trim().uppercase())
                else -> SignCommit.Text(label.trim())
            }
        }
    }
}

/** Why sign language input is unavailable for an editor, or null when it may run. */
internal fun signBlockedReason(inputType: Int, incognito: Boolean): String? {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    val klass = inputType and InputType.TYPE_MASK_CLASS
    return when {
        klass == InputType.TYPE_NULL -> "This field does not accept typed text"
        klass == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        ) -> "Sign language input is off in password fields"
        klass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD ->
            "Sign language input is off in password fields"
        klass != InputType.TYPE_CLASS_TEXT -> "Sign language input is for text fields"
        incognito -> "Sign language input is off in incognito"
        else -> null
    }
}

/**
 * Formats committed sign text for insertion. Single-character fingerspelling appends directly;
 * multi-character sign glosses insert a separating space after non-whitespace text.
 */
internal fun signInsertion(text: String, before: CharSequence?): String? {
    if (text == " ") return " "
    val clean = text.trim().replace(Regex("\\s+"), " ")
    if (clean.isEmpty()) return null
    if (clean.length == 1) return clean
    val previous = before?.lastOrNull()
    return if (previous != null && !previous.isWhitespace()) " $clean" else clean
}

internal data class SignTarget(val generation: Long, val packageName: String?, val fieldId: Int, val inputType: Int)
