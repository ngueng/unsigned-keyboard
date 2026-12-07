package `in`.unsigned.keyboard.registry

import org.json.JSONObject

/** Display metadata only; Rust remains the authority for ZIPs and installed dependencies. */
internal data class RegistryPack(
    val id: String, val version: String, val kind: String, val name: String,
    val languages: List<String>, val dependencies: List<String>, val size: Int,
    val hash: String, val license: String, val attribution: String,
    val install: List<Pair<String, String>>
) {
    val voiceModel get() = kind == SPEECH
    val translationModel get() = kind == TRANSLATION
    val signModel get() = kind == SIGN_LANGUAGE
    /** Model packs are kept out of the typing pack store and streamed to disk. */
    val modelPack get() = voiceModel || translationModel || signModel

    enum class UpdateStatus { AVAILABLE, UPDATE_AVAILABLE, CURRENT, NEWER_INSTALLED, NOT_FOUND }

    data class UpdateCheck(
        val id: String,
        val installedVersion: String?,
        val status: UpdateStatus,
        val pack: RegistryPack?
    )

    private data class Semver(
        val major: Long,
        val minor: Long,
        val patch: Long,
        val prerelease: List<String>
    ) : Comparable<Semver> {
        override fun compareTo(other: Semver): Int {
            compareValuesBy(this, other, Semver::major, Semver::minor, Semver::patch).let {
                if (it != 0) return it
            }
            if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
            if (prerelease.isEmpty()) return 1
            if (other.prerelease.isEmpty()) return -1
            val limit = minOf(prerelease.size, other.prerelease.size)
            for (i in 0 until limit) {
                val a = prerelease[i]
                val b = other.prerelease[i]
                if (a == b) continue
                val aNum = a.toLongOrNull()
                val bNum = b.toLongOrNull()
                return when {
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    aNum != null -> -1
                    bNum != null -> 1
                    else -> a.compareTo(b)
                }
            }
            return prerelease.size.compareTo(other.prerelease.size)
        }
    }

    companion object {
        const val SPEECH = "speech_to_text"
        const val TRANSLATION = "translation"
        const val SIGN_LANGUAGE = "sign_language"
        private val SEMVER_RE = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")

        fun maxBytes(kind: String) = when (kind) {
            SPEECH -> `in`.unsigned.keyboard.voice.VoiceModels.MAX_PACK_BYTES
            TRANSLATION -> `in`.unsigned.keyboard.translate.TranslationModels.MAX_PACK_BYTES
            SIGN_LANGUAGE -> `in`.unsigned.keyboard.sign.SignModels.MAX_PACK_BYTES
            else -> RegistryClient.MAX_BYTES
        }

        private fun parseSemver(version: String): Semver {
            val match = SEMVER_RE.matchEntire(version)
                ?: throw IllegalArgumentException("Invalid SemVer: $version")
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
            return Semver(
                match.groupValues[1].toLong(),
                match.groupValues[2].toLong(),
                match.groupValues[3].toLong(),
                pre
            )
        }

        fun isPrerelease(version: String): Boolean = parseSemver(version).prerelease.isNotEmpty()

        /** SemVer 2.0.0 precedence comparison (ignores +build metadata). */
        fun compareSemver(a: String, b: String): Int = parseSemver(a).compareTo(parseSemver(b))

        fun parse(json: JSONObject): RegistryPack {
            val id = json.getString("id")
            val version = json.getString("version")
            require(RegistryClient.validId(id) && RegistryClient.validVersion(version)) { "Invalid resource id/version" }
            val kind = json.getString("kind")
            require(kind in setOf("theme", "keyboard_layout", "input_method", "dictionary", "transliteration", "emoji", "emoji_annotations", "cldr_data", "kaomoji", SPEECH, TRANSLATION, SIGN_LANGUAGE))
            val size = json.getLong("size")
            require(size in 1..maxBytes(kind).toLong()) { "Invalid resource size" }
            val hash = json.getString("sha256")
            require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256" }
            val name = json.getString("name"); require(name.length in 1..256)
            val license = json.getString("license"); require(license.length in 1..1024)
            val attribution = json.getString("attribution"); require(attribution.length <= 65536)
            val languages = json.getJSONArray("languages"); require(languages.length() <= 100)
            val dependencies = json.getJSONArray("dependencies"); require(dependencies.length() <= 64)
            val descriptions = (0 until dependencies.length()).map {
                val item = dependencies.getJSONObject(it)
                val dep = item.getString("id"); val range = item.getString("version")
                require(RegistryClient.validId(dep) && range.length in 1..128)
                "$dep $range" + if (item.optBoolean("optional")) " (optional)" else ""
            }
            val refs = json.getJSONArray("install"); require(refs.length() in 1..64)
            val plan = (0 until refs.length()).map {
                val item = refs.getJSONObject(it)
                val dep = item.getString("id"); val v = item.getString("version")
                require(RegistryClient.validId(dep) && RegistryClient.validVersion(v))
                dep to v
            }
            require(plan.map { it.first }.distinct().size == plan.size && (id to version) in plan)
            return RegistryPack(id, version, kind, name, (0 until languages.length()).map { languages.getString(it) }, descriptions, size.toInt(), hash, license, attribution, plan)
        }

        /** Parse static `/catalog.json` emitted by `packtool registry`. */
        fun parseCatalog(raw: String): List<RegistryPack> {
            val root = JSONObject(raw)
            require(root.getInt("schema_version") == 1) { "Unsupported registry schema version" }
            val items = root.getJSONArray("packs")
            require(items.length() in 1..512) { "Catalog must contain 1–512 packs" }
            val packs = (0 until items.length()).map { parse(items.getJSONObject(it)) }
            require(packs.map { it.id to it.version }.distinct().size == packs.size) { "Duplicate resource version in catalog" }
            return packs
        }

        /** Latest stable (non-prerelease) version per pack ID, sorted by ID. */
        fun latestStable(packs: List<RegistryPack>): List<RegistryPack> {
            val chosen = LinkedHashMap<String, RegistryPack>()
            for (pack in packs) {
                if (isPrerelease(pack.version)) continue
                val existing = chosen[pack.id]
                if (existing == null || compareSemver(pack.version, existing.version) > 0) {
                    chosen[pack.id] = pack
                }
            }
            return chosen.values.sortedBy { it.id }
        }

        /** Resolve every pinned (id, version) entry in [pack]'s install closure from [allPacks]. */
        fun resolveInstallPlan(pack: RegistryPack, allPacks: List<RegistryPack>): List<RegistryPack> {
            val byKey = allPacks.associateBy { it.id to it.version }
            return pack.install.map { ref ->
                byKey[ref] ?: throw IllegalArgumentException("Missing catalog dependency ${ref.first} ${ref.second}")
            }
        }

        /** Compare installed (id, version) pairs locally against the static catalog (nothing uploaded). */
        fun checkUpdates(installed: List<Pair<String, String>>, allPacks: List<RegistryPack>): List<UpdateCheck> {
            val latestById = latestStable(allPacks).associateBy { it.id }
            return installed.map { (id, version) ->
                val latest = latestById[id]
                val status = when {
                    latest == null -> UpdateStatus.NOT_FOUND
                    else -> {
                        val cmp = compareSemver(latest.version, version)
                        when {
                            cmp > 0 -> UpdateStatus.UPDATE_AVAILABLE
                            cmp == 0 -> UpdateStatus.CURRENT
                            else -> UpdateStatus.NEWER_INSTALLED
                        }
                    }
                }
                UpdateCheck(id, version, status, latest)
            }
        }
    }
}
