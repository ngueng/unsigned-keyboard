package `in`.unsigned.keyboard.sign

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import `in`.unsigned.keyboard.Engine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** An installed sign_language pack: verified pack ZIP, stored model.tflite region, labels and options. */
internal data class SignModel(
    val id: String,
    val version: String,
    val name: String,
    val license: String,
    val attribution: String,
    val options: SignOptions,
    val labels: List<String>,
    val file: File,
    val modelOffset: Long,
    val modelSize: Long,
    val labelsOffset: Long,
    val labelsSize: Long,
    val sha256: String,
    val packSize: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("version", version)
        .put("name", name)
        .put("license", license)
        .put("attribution", attribution)
        .put("runtime", options.runtime)
        .put("sign_language", options.signLanguage)
        .put("output_language", options.outputLanguage)
        .put("mode", options.mode.wire)
        .put("preprocessing", options.preprocessing.wire)
        .put("confidence_threshold", options.confidenceThreshold.toDouble())
        .put("hold_ms", options.holdMs)
        .put("cooldown_ms", options.cooldownMs)
        .put("smoothing_window", options.smoothingWindow)
        .put("sequence_length", options.sequenceLength)
        .put("uppercase_output", options.uppercaseOutput)
        .put("labels", JSONArray(labels))
        .put("file", file.name)
        .put("model_offset", modelOffset)
        .put("model_size", modelSize)
        .put("labels_offset", labelsOffset)
        .put("labels_size", labelsSize)
        .put("sha256", sha256)
        .put("size", packSize)

    companion object {
        /** Parse Engine.signPack output or an index entry. */
        fun parse(json: JSONObject, file: File): SignModel {
            val labelsArr = json.getJSONArray("labels")
            val labels = (0 until labelsArr.length()).map { labelsArr.getString(it) }
            require(labels.isNotEmpty()) { "Sign language model has no labels" }
            val options = SignOptions.parse(json)
            val modelOffset = json.getLong("model_offset")
            val modelSize = json.getLong("model_size")
            val labelsOffset = json.getLong("labels_offset")
            val labelsSize = json.getLong("labels_size")
            val sha256 = json.getString("sha256")
            val packSize = json.optLong("size", file.length())
            require(modelOffset >= 0 && modelSize > 0 && labelsOffset >= 0 && labelsSize > 0 && sha256.matches(Regex("[0-9a-f]{64}"))) {
                "Invalid sign language model metadata"
            }
            return SignModel(
                id = json.getString("id"),
                version = json.getString("version"),
                name = json.getString("name"),
                license = json.getString("license"),
                attribution = if (json.isNull("attribution")) "" else json.optString("attribution"),
                options = options,
                labels = labels,
                file = file,
                modelOffset = modelOffset,
                modelSize = modelSize,
                labelsOffset = labelsOffset,
                labelsSize = labelsSize,
                sha256 = sha256,
                packSize = packSize,
            )
        }
    }
}

/**
 * App-private store of installed sign_language packs under noBackupFilesDir/sign,
 * kept separate from the typing pack store so the typing engine never loads model bytes.
 */
internal object SignModels {
    /** Mirrors resource-format's MAX_SIGN_PACK_BYTES. */
    const val MAX_PACK_BYTES = 128 * 1024 * 1024
    const val PREF_MODEL = "sign_model"
    private const val INDEX = "models.json"
    private val lock = Any()

    fun dir(context: Context) = File(context.noBackupFilesDir, "sign").apply { mkdirs() }

    /** Full streamed verification (SHA-256s, TFLite header, labels.json). Never on the main thread. */
    fun verify(file: File): SignModel = SignModel.parse(JSONObject(Engine.signPack(file.path)), file)

    fun installed(context: Context): List<SignModel> = synchronized(lock) {
        val dir = dir(context)
        val index = AtomicFile(File(dir, INDEX))
        if (!index.baseFile.exists()) return emptyList()
        runCatching {
            val array = JSONArray(String(index.readFully(), Charsets.UTF_8))
            (0 until array.length()).mapNotNull { i ->
                val json = array.getJSONObject(i)
                val file = File(dir, json.getString("file"))
                if (file.parentFile != dir || !file.isFile) null else SignModel.parse(json, file)
            }
        }.getOrDefault(emptyList())
    }

    fun selected(context: Context, preferred: String?): SignModel? =
        installed(context).let { all -> all.firstOrNull { it.id == preferred } ?: all.firstOrNull() }

    fun tempFile(context: Context): File = File(dir(context), ".download-${System.nanoTime()}.part")

    fun clearTemp(context: Context) {
        dir(context).listFiles { f -> f.name.startsWith(".download-") }?.forEach { it.delete() }
    }

    /** Verify a downloaded registry pack and atomically install it. */
    fun install(context: Context, download: File, id: String, version: String): SignModel = synchronized(lock) {
        try {
            val checked = verify(download)
            require(checked.id == id && checked.version == version) {
                "Downloaded sign language model identity/version differs from catalog"
            }
            commitInstall(context, download, checked)
        } finally {
            download.delete()
        }
    }

    /** Stream-copy a user-selected local ZIP URI to app storage, verify via Rust, and install it. */
    fun importUri(context: Context, uri: Uri): SignModel = synchronized(lock) {
        val temp = tempFile(context)
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("Could not open selected file")
            var total = 0L
            input.use { src ->
                temp.outputStream().use { dst ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        total += n
                        require(total <= MAX_PACK_BYTES) { "Sign language pack exceeds 128 MiB limit" }
                        dst.write(buf, 0, n)
                    }
                }
            }
            val checked = verify(temp)
            commitInstall(context, temp, checked)
        } finally {
            temp.delete()
        }
    }

    private fun commitInstall(context: Context, temp: File, checked: SignModel): SignModel {
        val dir = dir(context)
        val target = File(dir, "${checked.id}-${checked.version}.zip")
        if (target.exists()) target.delete()
        check(temp.renameTo(target)) { "Could not store sign language model" }
        val model = checked.copy(file = target)
        val others = installed(context).filter { it.id != checked.id }
        writeIndex(dir, others + model)
        dir.listFiles { f -> f.name.startsWith("${checked.id}-") && f.name.endsWith(".zip") && f != target }?.forEach { it.delete() }
        return model
    }

    fun remove(context: Context, id: String) = synchronized(lock) {
        val dir = dir(context)
        val all = installed(context)
        writeIndex(dir, all.filter { it.id != id })
        all.filter { it.id == id }.forEach { it.file.delete() }
    }

    private fun writeIndex(dir: File, models: List<SignModel>) {
        val index = AtomicFile(File(dir, INDEX))
        val stream = index.startWrite()
        try {
            stream.write(JSONArray(models.map { it.toJson() }).toString().toByteArray())
            index.finishWrite(stream)
        } catch (error: Exception) {
            index.failWrite(stream)
            throw error
        }
    }
}
