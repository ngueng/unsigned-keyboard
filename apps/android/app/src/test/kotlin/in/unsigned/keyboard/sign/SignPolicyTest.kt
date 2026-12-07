package `in`.unsigned.keyboard.sign

import android.text.InputType
import `in`.unsigned.keyboard.registry.RegistryPack
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SignPolicyTest {

    @Test
    fun parseOptionsAndOverrides() {
        val json = JSONObject()
            .put("runtime", "tflite")
            .put("sign_language", "asl")
            .put("output_language", "en")
            .put("mode", "static_hand2d")
            .put("preprocessing", "hand21_xy_wrist_norm")
            .put("confidence_threshold", 0.75)
            .put("hold_ms", 600)
            .put("cooldown_ms", 400)
            .put("smoothing_window", 4)
            .put("uppercase_output", true)

        val opts = SignOptions.parse(json)
        assertEquals("tflite", opts.runtime)
        assertEquals("asl", opts.signLanguage)
        assertEquals("en", opts.outputLanguage)
        assertEquals(SignMode.STATIC_HAND2D, opts.mode)
        assertEquals(SignPreprocessing.HAND21_XY_WRIST_NORM, opts.preprocessing)
        assertEquals(0.75f, opts.confidenceThreshold, 1e-4f)
        assertEquals(600, opts.holdMs)
        assertEquals(400, opts.cooldownMs)
        assertEquals(4, opts.smoothingWindow)
        assertNull(opts.sequenceLength)
        assertTrue(opts.uppercaseOutput)

        val overridden = opts.withOverrides(confidenceOverride = 0.85f, holdMsOverride = 900, cooldownMsOverride = 300, uppercaseOverride = false)
        assertEquals(0.85f, overridden.confidenceThreshold, 1e-4f)
        assertEquals(900, overridden.holdMs)
        assertEquals(300, overridden.cooldownMs)
        assertFalse(overridden.uppercaseOutput)
    }

    @Test(expected = IllegalArgumentException::class)
    fun sequenceModeRequiresSequenceLength() {
        SignOptions(
            runtime = "tflite",
            signLanguage = "isl",
            outputLanguage = "en",
            mode = SignMode.SEQUENCE,
            preprocessing = SignPreprocessing.HAND21_XYZ_WRIST_NORM,
            sequenceLength = null,
        )
    }

    @Test
    fun signModelMetadataRoundTrip() {
        val sha = "a".repeat(64)
        val json = JSONObject()
            .put("id", "in.unsigned.sign.asl")
            .put("version", "1.0.0")
            .put("name", "ASL Fingerspelling")
            .put("license", "Apache-2.0")
            .put("attribution", "Unsigned Labs")
            .put("runtime", "tflite")
            .put("sign_language", "asl")
            .put("output_language", "en")
            .put("mode", "static_hand2d")
            .put("preprocessing", "hand21_xy_wrist_norm")
            .put("labels", JSONArray(listOf("a", "b", "space", "del")))
            .put("model_offset", 128L)
            .put("model_size", 4096L)
            .put("labels_offset", 4224L)
            .put("labels_size", 32L)
            .put("sha256", sha)
            .put("size", 5000L)
        val file = File("/tmp/in.unsigned.sign.asl-1.0.0.zip")
        val parsed = SignModel.parse(json, file)
        assertEquals("in.unsigned.sign.asl", parsed.id)
        assertEquals(4, parsed.labels.size)
        val reparsed = SignModel.parse(parsed.toJson(), file)
        assertEquals(parsed, reparsed)
    }

    @Test
    fun landmarkPreprocessingWristNormalizedIsScaleAndShiftInvariant() {
        val raw1 = FloatArray(21 * 3) { i ->
            val idx = i / 3
            when (i % 3) {
                0 -> 0.2f + idx * 0.01f
                1 -> 0.3f + idx * 0.02f
                else -> 0.1f + idx * 0.005f
            }
        }
        val raw2 = FloatArray(21 * 3) { i ->
            val idx = i / 3
            when (i % 3) {
                0 -> 0.5f + idx * 0.02f
                1 -> 0.1f + idx * 0.04f
                else -> 0.4f + idx * 0.01f
            }
        }
        val f1 = SignLandmarkPreprocessor.preprocess(raw1, SignPreprocessing.HAND21_XY_WRIST_NORM)
        val f2 = SignLandmarkPreprocessor.preprocess(raw2, SignPreprocessing.HAND21_XY_WRIST_NORM)
        assertEquals(42, f1.size)
        assertEquals(0f, f1[0], 1e-5f)
        assertEquals(0f, f1[1], 1e-5f)
        for (i in f1.indices) {
            assertEquals(f1[i], f2[i], 1e-4f)
        }

        val f3 = SignLandmarkPreprocessor.preprocess(raw1, SignPreprocessing.HAND21_XYZ_RAW)
        assertEquals(63, f3.size)
        assertEquals(0.2f, f3[0], 1e-5f)
    }

    @Test
    fun sequenceBufferSlidesAndFlattens() {
        val buf = SignSequenceBuffer(sequenceLength = 3, featureDim = 2)
        assertFalse(buf.push(floatArrayOf(1f, 2f)))
        assertNull(buf.toFlatArray())
        assertFalse(buf.push(floatArrayOf(3f, 4f)))
        assertTrue(buf.push(floatArrayOf(5f, 6f)))
        assertEquals(listOf(1f, 2f, 3f, 4f, 5f, 6f), buf.toFlatArray()!!.toList())

        assertTrue(buf.push(floatArrayOf(7f, 8f)))
        assertEquals(listOf(3f, 4f, 5f, 6f, 7f, 8f), buf.toFlatArray()!!.toList())
        buf.clear()
        assertEquals(0, buf.size)
    }

    @Test
    fun labelDecoderHandlesProbabilitiesAndLogits() {
        val labels = listOf("a", "b", "c")
        val p1 = SignLabelDecoder.decode(floatArrayOf(0.1f, 0.8f, 0.1f), labels)!!
        assertEquals("b", p1.label)
        assertEquals(0.8f, p1.confidence, 1e-4f)

        val p2 = SignLabelDecoder.decode(floatArrayOf(0.5f, 4.0f, -1.0f), labels)!!
        assertEquals("b", p2.label)
        assertTrue(p2.confidence > 0.95f)

        assertNull(SignLabelDecoder.decode(floatArrayOf(Float.NaN, 1f, 0f), labels))
    }

    @Test
    fun recognizerSmoothingHoldCommitAndCooldown() {
        val opts = SignOptions(
            runtime = "tflite",
            signLanguage = "asl",
            outputLanguage = "en",
            mode = SignMode.STATIC_HAND2D,
            preprocessing = SignPreprocessing.HAND21_XY_WRIST_NORM,
            confidenceThreshold = 0.70f,
            holdMs = 500,
            cooldownMs = 400,
            smoothingWindow = 3,
            uppercaseOutput = true,
        )
        val rec = SignRecognizer(opts)

        // First frame starts hold at t=1000
        val s0 = rec.onFrame(SignPrediction(0, "a", 0.9f), 1000L)
        assertEquals("A", s0.displayLabel)
        assertNull(s0.commit)

        // Halfway through hold
        val s1 = rec.onFrame(SignPrediction(0, "a", 0.9f), 1250L)
        assertEquals(0.5f, s1.holdProgress, 1e-3f)
        assertNull(s1.commit)

        // Single noisy frame does not break majority vote
        val sNoise = rec.onFrame(SignPrediction(1, "b", 0.8f), 1400L)
        assertEquals("A", sNoise.displayLabel)
        assertNull(sNoise.commit)

        // Hold reached at t=1500 -> commits once
        val sCommit = rec.onFrame(SignPrediction(0, "a", 0.95f), 1500L)
        assertEquals(SignCommit.Text("A"), sCommit.commit)

        // Continuing to hold same sign does not double-commit
        val sHeld = rec.onFrame(SignPrediction(0, "a", 0.95f), 2200L)
        assertNull(sHeld.commit)

        // Releasing hand resets hold; during cooldown nothing commits
        rec.onNoHand()
        val sCool = rec.onFrame(SignPrediction(2, "del", 0.95f), 1700L)
        assertEquals("Backspace", sCool.displayLabel)
        assertEquals(0f, sCool.holdProgress, 1e-4f)
        assertNull(sCool.commit)

        // After cooldown (1500 + 400 = 1900), new hold begins and commits Backspace
        rec.onFrame(SignPrediction(2, "del", 0.95f), 2000L)
        val sDel = rec.onFrame(SignPrediction(2, "del", 0.95f), 2500L)
        assertEquals(SignCommit.Backspace, sDel.commit)
    }

    @Test
    fun blockedReasonsAndInsertionFormatting() {
        assertNotNull(signBlockedReason(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, false))
        assertNotNull(signBlockedReason(InputType.TYPE_CLASS_NUMBER, false))
        assertNotNull(signBlockedReason(InputType.TYPE_CLASS_TEXT, true))
        assertNull(signBlockedReason(InputType.TYPE_CLASS_TEXT, false))

        assertEquals("a", signInsertion("a", "hi"))
        assertEquals(" hello", signInsertion("hello", "hi"))
        assertEquals("hello", signInsertion("hello", "hi "))
        assertEquals(" ", signInsertion(" ", "hi"))
    }

    @Test
    fun registryCatalogParsesSignLanguagePack() {
        val sha = "b".repeat(64)
        val json = """
            {
              "schema_version": 1,
              "packs": [
                {
                  "id": "in.unsigned.sign.asl",
                  "version": "1.0.0",
                  "name": "ASL Fingerspelling",
                  "kind": "sign_language",
                  "languages": ["asl", "en"],
                  "dependencies": [],
                  "license": "Apache-2.0",
                  "attribution": "Unsigned Labs",
                  "sha256": "$sha",
                  "size": 1048576,
                  "install": [{"id": "in.unsigned.sign.asl", "version": "1.0.0"}]
                }
              ]
            }
        """.trimIndent()
        val packs = RegistryPack.parseCatalog(json)
        assertEquals(1, packs.size)
        val pack = packs.first()
        assertEquals(RegistryPack.SIGN_LANGUAGE, pack.kind)
        assertTrue(pack.signModel)
        assertTrue(pack.modelPack)
        assertEquals(128 * 1024 * 1024, RegistryPack.maxBytes(RegistryPack.SIGN_LANGUAGE))
    }
}
