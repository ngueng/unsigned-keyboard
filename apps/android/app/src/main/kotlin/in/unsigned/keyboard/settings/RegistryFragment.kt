package `in`.unsigned.keyboard.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `in`.unsigned.keyboard.BuildConfig
import `in`.unsigned.keyboard.R
import `in`.unsigned.keyboard.packs.PackRepository
import `in`.unsigned.keyboard.registry.CatalogSignature
import `in`.unsigned.keyboard.registry.RegistryClient
import `in`.unsigned.keyboard.registry.RegistryPack
import `in`.unsigned.keyboard.sign.SignModels
import `in`.unsigned.keyboard.translate.TranslationModels
import `in`.unsigned.keyboard.voice.VoiceModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Network belongs to explicit settings actions, never to the IME service or a worker. */
class RegistryFragment : PreferenceFragmentCompat() {
    private val prefs get() = preferenceManager.sharedPreferences!!
    private var client: RegistryClient? = null
    private var job: Job? = null
    private var allPacks = emptyList<RegistryPack>()
    private var packs = emptyList<RegistryPack>()
    private var filter = ""
    private var status: String? = null
    private val enabled get() = prefs.getBoolean(CONSENT, false)
    private val origin get() = BuildConfig.REGISTRY_TEST_URL.ifEmpty { RegistryClient.DEFAULT_BASE }
    /** Voice and translation settings open this page for their model kind only. */
    private val kindFilter get() = arguments?.getString(ARG_KIND)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        wrapPreferenceScreenWithHeader(super.onCreateView(inflater, container, savedInstanceState), getString(R.string.registry_title), getString(R.string.registry_subtitle))

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        PackRepository.ensureLoaded(requireContext())
        render()
    }

    private fun row(titleText: String, description: String = "", action: (() -> Unit)? = null): Preference = Preference(requireContext()).apply {
        title = titleText; summary = description; isIconSpaceReserved = false
        isSelectable = action != null
        if (action != null) setOnPreferenceClickListener { action(); true }
    }

    private fun render() {
        if (context == null) return
        preferenceScreen.removeAll()
        preferenceScreen.addPreference(SwitchPreferenceCompat(requireContext()).apply {
            key = CONSENT; title = getString(R.string.registry_allow_title)
            summary = getString(R.string.registry_allow_summary)
            isIconSpaceReserved = false
            setOnPreferenceChangeListener { _, value ->
                prefs.edit().putBoolean(CONSENT, value as Boolean).apply()
                if (!value) { cancel(); allPacks = emptyList(); packs = emptyList(); status = getString(R.string.registry_status_off) }
                render(); false
            }
            isChecked = enabled
        })
        preferenceScreen.addPreference(row(getString(R.string.registry_row_registry), getString(R.string.registry_origin_desc, origin, CatalogSignature.UNSIGNED_REGISTRY_NPUB_SHORT)))
        preferenceScreen.addPreference(row(getString(R.string.registry_row_status), status ?: getString(R.string.registry_status_initial)).apply { key = "registry_progress" })
        if (!enabled) return
        if (job?.isActive == true) {
            preferenceScreen.addPreference(row(getString(R.string.registry_cancel_title), getString(R.string.registry_cancel_desc)) { cancel(); status = getString(R.string.registry_status_cancelled); render() })
            return
        }
        preferenceScreen.addPreference(row(getString(R.string.registry_browse_title), getString(R.string.registry_browse_desc)) { browse() })
        preferenceScreen.addPreference(row(getString(R.string.registry_updates_title), getString(R.string.registry_updates_desc)) { updates() })
        preferenceScreen.addPreference(EditTextPreference(requireContext()).apply {
            key = "registry_filter"; title = getString(R.string.registry_search_title); dialogTitle = getString(R.string.registry_search_title); summary = filter.ifEmpty { getString(R.string.registry_search_summary) }
            isPersistent = false; text = filter; isIconSpaceReserved = false
            setOnPreferenceChangeListener { _, value -> filter = value.toString().take(128); render(); true }
        })
        val installed = PackRepository.packs().associateBy { it.id }
        val models = installedModels()
        for (pack in packs.filter { (kindFilter == null || it.kind == kindFilter) && (filter.isBlank() || (it.id + it.name + it.languages.joinToString()).contains(filter, true)) }) {
            if (pack.modelPack) {
                val version = models[pack.id]
                val state = when {
                    version == null -> getString(R.string.registry_state_available)
                    version == pack.version -> getString(R.string.registry_state_current, pack.version)
                    else -> getString(R.string.registry_state_update, version, pack.version)
                }
                preferenceScreen.addPreference(row(pack.name, getString(R.string.registry_model_row_summary, state, modelLabel(pack), pack.languages.joinToString(), pack.license, pack.size / (1024 * 1024))) { details(pack) })
                continue
            }
            val current = installed[pack.id]
            val state = when {
                current == null -> getString(R.string.registry_state_available)
                current.removed -> getString(R.string.registry_state_removed)
                current.version == pack.version -> getString(R.string.registry_state_current, pack.version)
                else -> getString(R.string.registry_state_update, current.version, pack.version)
            } + if (current?.disabled == true) getString(R.string.registry_state_disabled_suffix) else ""
            preferenceScreen.addPreference(row(pack.name, getString(R.string.registry_pack_row_summary, state, pack.kind, pack.license, pack.size)) { details(pack) })
        }
    }

    private fun cancel() {
        val transport = client
        job?.cancel(); job = null; client = null
        transport?.cancel()
    }
    override fun onStop() { cancel(); super.onStop() }
    override fun onResume() { super.onResume(); render() }

    private fun <T> request(work: (RegistryClient) -> T, success: (T) -> Unit, retry: () -> Unit) {
        cancel()
        val errOff = getString(R.string.registry_err_off)
        val transport = RegistryClient(origin, BuildConfig.DEBUG && BuildConfig.REGISTRY_TEST_URL.isNotEmpty()) { enabled }
        client = transport
        job = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { work(transport) }
                ensureActive(); check(enabled) { errOff }
                status = getString(R.string.registry_status_complete)
                job = null; client = null
                success(result)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                status = getString(R.string.registry_status_failed, error.message ?: getString(R.string.registry_err_unavailable))
                job = null; client = null
                render()
                if (isAdded && enabled) MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.registry_dialog_failed_title)
                    .setMessage(error.message ?: getString(R.string.registry_err_unavailable))
                    .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.registry_retry) { _, _ -> retry() }.show()
            }
            finally { if (client === transport) { client = null; job = null } }
        }
        status = getString(R.string.registry_status_connecting); render()
    }

    private fun browse() = request({ transport ->
        val minTs = prefs.getLong(LAST_VERIFIED_CREATED_AT, 0L)
        val verified = transport.fetchVerifiedCatalog(minTs)
        prefs.edit().putLong(LAST_VERIFIED_CREATED_AT, verified.signature.createdAt).apply()
        val latest = RegistryPack.latestStable(verified.packs).filter { kindFilter == null || it.kind == kindFilter }
        verified.packs to latest
    }, { (catalog, latest) ->
        allPacks = catalog
        packs = latest
        status = getString(R.string.registry_status_browse_done, latest.size)
        render()
    }, ::browse)

    private fun updates() {
        val installed = PackRepository.packs().filterNot { it.removed }.map { it.id to it.version } +
            installedModels().map { (id, version) -> id to version }
        request({ transport ->
            val minTs = prefs.getLong(LAST_VERIFIED_CREATED_AT, 0L)
            val verified = transport.fetchVerifiedCatalog(minTs)
            prefs.edit().putLong(LAST_VERIFIED_CREATED_AT, verified.signature.createdAt).apply()
            val catalog = verified.packs
            val results = RegistryPack.checkUpdates(installed, catalog)
            val found = results.mapNotNull { it.pack }.distinctBy { it.id }
            val counts = results.groupingBy { it.status.name.lowercase().replace('_', ' ') }.eachCount()
            val summary = counts.entries.sortedBy { it.key }.joinToString { "${it.value} ${it.key}" }
            Triple(catalog, found, summary)
        }, { (catalog, found, message) ->
            allPacks = catalog
            packs = found
            status = getString(R.string.registry_status_updates_done, message.ifEmpty { getString(R.string.registry_no_installed_packs) })
            render()
        }, ::updates)
    }

    private fun details(pack: RegistryPack) {
        if (pack.modelPack) {
            modelDetails(pack)
            return
        }
        val current = PackRepository.packs().firstOrNull { it.id == pack.id }
        val message = getString(
            R.string.registry_pack_details,
            pack.id,
            pack.version,
            pack.kind,
            pack.languages.joinToString().ifEmpty { getString(R.string.registry_neutral_lang) },
            pack.size,
            pack.hash,
            pack.license,
            pack.attribution,
            pack.dependencies.joinToString("\n").ifEmpty { getString(R.string.registry_none) },
            current?.version ?: getString(R.string.registry_not_installed),
        )
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(pack.name).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
        if (current?.removed == true) {
            dialog.setPositiveButton(R.string.registry_restore_included) { _, _ ->
                PackRepository.restore(requireContext(), pack.id).onSuccess { status = getString(R.string.registry_status_restored, current.name, current.version) }
                    .onFailure { status = it.message.orEmpty() }
                render()
            }
        } else dialog.setPositiveButton(R.string.registry_download_install) { _, _ -> prepare(pack) }
        if (current?.removable == true && !current.removed) dialog.setNeutralButton(R.string.registry_remove) { _, _ ->
            PackRepository.remove(requireContext(), pack.id).onFailure { error -> status = error.message.orEmpty() }
            render()
        }
        dialog.show()
    }

    private fun prepare(pack: RegistryPack) {
        val appCtx = requireContext().applicationContext
        val errTooLarge = getString(R.string.registry_err_group_too_large)
        request({ transport ->
            val catalog = allPacks.ifEmpty { transport.fetchCatalog() }
            val installed = PackRepository.packs().associateBy { it.id }
            val resolved = RegistryPack.resolveInstallPlan(pack, catalog).onEach { dep ->
                check(installed[dep.id]?.let { old -> old.removed && old.version == dep.version } != true) { appCtx.getString(R.string.registry_err_restore_dep, dep.id) }
            }.filter { it.id == pack.id || installed[it.id]?.let { old -> old.removed || old.version != it.version } != false }
            require(resolved.sumOf { p -> p.size.toLong() } <= RegistryClient.MAX_BYTES - 65536) { errTooLarge }
            catalog to resolved
        }, { (catalog, plan) ->
            allPacks = catalog
            render()
            val items = plan.joinToString("\n\n") {
                getString(R.string.registry_confirm_item, it.name, it.id, it.version, it.size, it.license, it.attribution)
            }
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.registry_confirm_title)
                .setMessage(items + getString(R.string.registry_confirm_footer))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.registry_download_and_install) { _, _ -> download(plan) }.show()
        }, { prepare(pack) })
    }

    private fun download(plan: List<RegistryPack>) {
        val appCtx = requireContext().applicationContext
        val errMismatch = getString(R.string.registry_err_identity_mismatch)
        request({ transport ->
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { zip ->
                for ((index, pack) in plan.withIndex()) {
                    var percent = -1
                    val bytes = transport.download(pack.hash, pack.size) { done ->
                        val next = (done.toLong() * 100 / pack.size).toInt()
                        if (next != percent) {
                            percent = next
                            activity?.runOnUiThread { if (isAdded && client === transport) { status = getString(R.string.registry_downloading_pack, index + 1, plan.size, pack.name, next); findPreference<Preference>("registry_progress")?.summary = status } }
                        }
                    }
                    zip.putNextEntry(ZipEntry("${pack.id}.zip")); zip.write(bytes); zip.closeEntry()
                }
            }
            PackRepository.planImport(appCtx, output.toByteArray()).also { proposed ->
                require(proposed.packs.map { it.id to it.version }.toSet() == plan.map { it.id to it.version }.toSet()) { errMismatch }
            }
        }, { import ->
            // The verified whole group is validated before the durable, rollback-capable install.
            check(enabled)
            PackRepository.install(requireContext(), import, confirmed = true).getOrThrow()
            status = getString(R.string.registry_status_installed, import.packs.joinToString { it.name + " " + it.version })
            render()
        }, { download(plan) })
    }

    /** Installed voice, sign-language, and translation models: id -> version. */
    private fun installedModels(): Map<String, String> {
        val context = requireContext()
        return VoiceModels.installed(context).associate { it.id to it.version } +
            SignModels.installed(context).associate { it.id to it.version } +
            TranslationModels.installed(context).associate { it.id to it.version }
    }

    private fun modelLabel(pack: RegistryPack) = getString(
        when {
            pack.voiceModel -> R.string.registry_kind_voice
            pack.signModel -> R.string.registry_kind_sign
            else -> R.string.registry_kind_translation
        }
    )

    private fun modelDetails(pack: RegistryPack) {
        require(pack.install == listOf(pack.id to pack.version)) { getString(R.string.registry_err_model_deps) }
        val current = installedModels()[pack.id]
        val privacy = getString(
            when {
                pack.voiceModel -> R.string.registry_privacy_voice
                pack.signModel -> R.string.registry_privacy_sign
                else -> R.string.registry_privacy_translation
            }
        )
        val sizeMib = pack.size / (1024 * 1024)
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(pack.name)
            .setMessage(getString(
                R.string.registry_model_details,
                pack.id,
                pack.version,
                modelLabel(pack),
                pack.languages.joinToString(),
                sizeMib,
                pack.size,
                pack.hash,
                pack.license,
                pack.attribution,
                current ?: getString(R.string.registry_not_installed),
                privacy,
            ))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(getString(R.string.registry_download_mib, sizeMib)) { _, _ -> downloadModel(pack) }
        if (current != null) dialog.setNeutralButton(R.string.registry_remove) { _, _ ->
            when {
                pack.voiceModel -> VoiceModels.remove(requireContext(), pack.id)
                pack.signModel -> SignModels.remove(requireContext(), pack.id)
                else -> TranslationModels.remove(requireContext(), pack.id)
            }
            render()
        }
        dialog.show()
    }

    /** Streams the model to app-private storage, then the Rust verifier checks it before it is used. */
    private fun downloadModel(pack: RegistryPack) {
        val context = requireContext().applicationContext
        val errOff = getString(R.string.registry_err_off)
        val voice = pack.voiceModel
        val sign = pack.signModel
        request({ transport ->
            when {
                voice -> VoiceModels.clearTemp(context)
                sign -> SignModels.clearTemp(context)
                else -> TranslationModels.clearTemp(context)
            }
            val target = when {
                voice -> VoiceModels.tempFile(context)
                sign -> SignModels.tempFile(context)
                else -> TranslationModels.tempFile(context)
            }
            var percent = -1
            transport.downloadToFile(pack.hash, pack.size, RegistryPack.maxBytes(pack.kind), target) { done ->
                val next = (done.toLong() * 100 / pack.size).toInt()
                if (next != percent) {
                    percent = next
                    activity?.runOnUiThread { if (isAdded && client === transport) { status = getString(R.string.registry_downloading_model, pack.name, next); findPreference<Preference>("registry_progress")?.summary = status } }
                }
            }
            check(enabled) { errOff }
            when {
                voice -> VoiceModels.install(context, target, pack.id, pack.version).let { it.id to "${it.name} ${it.version}" }
                sign -> SignModels.install(context, target, pack.id, pack.version).let { it.id to "${it.name} ${it.version}" }
                else -> TranslationModels.install(context, target, pack.id, pack.version).let { it.id to "${it.name} ${it.version}" }
            }
        }, { (id, label) ->
            if (voice && prefs.getString(VoiceModels.PREF_MODEL, null) == null) prefs.edit().putString(VoiceModels.PREF_MODEL, id).apply()
            if (sign && prefs.getString(SignModels.PREF_MODEL, null) == null) prefs.edit().putString(SignModels.PREF_MODEL, id).apply()
            status = getString(R.string.registry_status_model_installed, modelLabel(pack), label)
            render()
        }, { downloadModel(pack) })
    }

    companion object {
        private const val CONSENT = "registry_access"
        private const val LAST_VERIFIED_CREATED_AT = "registry_last_verified_created_at"
        const val ARG_KIND = "kind"
    }
}
