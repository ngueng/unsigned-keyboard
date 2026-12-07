package `in`.unsigned.keyboard.settings

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import `in`.unsigned.keyboard.R
import `in`.unsigned.keyboard.SettingsActivity
import `in`.unsigned.keyboard.sign.CAMERA_FACING_BACK
import `in`.unsigned.keyboard.sign.CAMERA_FACING_FRONT
import `in`.unsigned.keyboard.sign.PREF_SIGN_CAMERA_FACING
import `in`.unsigned.keyboard.sign.PREF_SIGN_CONFIDENCE
import `in`.unsigned.keyboard.sign.PREF_SIGN_COOLDOWN_MS
import `in`.unsigned.keyboard.sign.PREF_SIGN_HOLD_MS
import `in`.unsigned.keyboard.sign.PREF_SIGN_UPPERCASE
import `in`.unsigned.keyboard.sign.SIGN_PREF_PACK_DEFAULT
import `in`.unsigned.keyboard.sign.SignModel
import `in`.unsigned.keyboard.sign.SignModels
import `in`.unsigned.keyboard.sign.SignPermissionActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Sign language input settings: installed model packs, local ZIP import, registry link,
 * camera permission, and recognition tuning overrides.
 */
class SignSettingsFragment : PreferenceFragmentCompat() {

    private val importPack = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importFromUri(uri)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        rebuild()
    }

    override fun onResume() {
        super.onResume()
        rebuild()
    }

    private fun rebuild() {
        val ctx = requireContext()
        val screen = preferenceScreen
        screen.removeAll()
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val installed = SignModels.installed(ctx)
        val selectedId = SignModels.selected(ctx, prefs.getString(SignModels.PREF_MODEL, null))?.id

        val modelsCategory = PreferenceCategory(ctx).apply {
            title = getString(R.string.sign_models_category)
            isIconSpaceReserved = false
        }
        screen.addPreference(modelsCategory)

        if (installed.isEmpty()) {
            modelsCategory.addPreference(Preference(ctx).apply {
                title = getString(R.string.sign_no_models_installed)
                summary = getString(R.string.sign_no_models_summary)
                isSelectable = false
                isIconSpaceReserved = false
            })
        } else {
            for (model in installed) {
                val isSelected = model.id == selectedId
                modelsCategory.addPreference(Preference(ctx).apply {
                    title = if (isSelected) "${model.name} (${getString(R.string.sign_model_active)})" else model.name
                    summary = formatModelSummary(model)
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showModelDialog(model, isSelected)
                        true
                    }
                })
            }
        }

        modelsCategory.addPreference(Preference(ctx).apply {
            title = getString(R.string.sign_import_pack)
            summary = getString(R.string.sign_import_pack_summary)
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                importPack.launch(arrayOf("application/zip", "application/octet-stream"))
                true
            }
        })

        modelsCategory.addPreference(Preference(ctx).apply {
            title = getString(R.string.sign_browse_registry)
            summary = getString(R.string.sign_browse_registry_summary)
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.showRegistry()
                true
            }
        })

        val optionsCategory = PreferenceCategory(ctx).apply {
            title = getString(R.string.sign_options_category)
            isIconSpaceReserved = false
        }
        screen.addPreference(optionsCategory)

        val hasCamera = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        optionsCategory.addPreference(Preference(ctx).apply {
            title = getString(R.string.sign_camera_permission_title)
            summary = getString(if (hasCamera) R.string.sign_camera_permission_granted else R.string.sign_camera_permission_missing)
            isIconSpaceReserved = false
            isEnabled = !hasCamera
            setOnPreferenceClickListener {
                startActivity(Intent(ctx, SignPermissionActivity::class.java))
                true
            }
        })

        optionsCategory.addPreference(ListPreference(ctx).apply {
            key = PREF_SIGN_CAMERA_FACING
            title = getString(R.string.sign_camera_facing_title)
            entries = arrayOf(getString(R.string.sign_camera_front), getString(R.string.sign_camera_back))
            entryValues = arrayOf(CAMERA_FACING_FRONT, CAMERA_FACING_BACK)
            setDefaultValue(CAMERA_FACING_FRONT)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })

        optionsCategory.addPreference(ListPreference(ctx).apply {
            key = PREF_SIGN_HOLD_MS
            title = getString(R.string.sign_hold_duration_title)
            entries = arrayOf(getString(R.string.sign_pack_default), "400 ms", "700 ms", "1000 ms", "1500 ms")
            entryValues = arrayOf(SIGN_PREF_PACK_DEFAULT, "400", "700", "1000", "1500")
            setDefaultValue(SIGN_PREF_PACK_DEFAULT)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })

        optionsCategory.addPreference(ListPreference(ctx).apply {
            key = PREF_SIGN_COOLDOWN_MS
            title = getString(R.string.sign_cooldown_duration_title)
            entries = arrayOf(getString(R.string.sign_pack_default), "250 ms", "500 ms", "800 ms", "1200 ms")
            entryValues = arrayOf(SIGN_PREF_PACK_DEFAULT, "250", "500", "800", "1200")
            setDefaultValue(SIGN_PREF_PACK_DEFAULT)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })

        optionsCategory.addPreference(ListPreference(ctx).apply {
            key = PREF_SIGN_CONFIDENCE
            title = getString(R.string.sign_confidence_title)
            entries = arrayOf(getString(R.string.sign_pack_default), "60%", "70%", "80%", "90%")
            entryValues = arrayOf(SIGN_PREF_PACK_DEFAULT, "0.60", "0.70", "0.80", "0.90")
            setDefaultValue(SIGN_PREF_PACK_DEFAULT)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })

        optionsCategory.addPreference(ListPreference(ctx).apply {
            key = PREF_SIGN_UPPERCASE
            title = getString(R.string.sign_uppercase_title)
            entries = arrayOf(getString(R.string.sign_pack_default), getString(R.string.sign_case_lowercase), getString(R.string.sign_case_uppercase))
            entryValues = arrayOf(SIGN_PREF_PACK_DEFAULT, "false", "true")
            setDefaultValue(SIGN_PREF_PACK_DEFAULT)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })
    }

    private fun formatModelSummary(model: SignModel): String {
        val mb = (model.packSize / (1024.0 * 1024.0) * 10.0).roundToInt() / 10.0
        return "${model.options.signLanguage} · ${model.options.mode.wire} · ${model.labels.size} labels · ${mb} MB · v${model.version}"
    }

    private fun showModelDialog(model: SignModel, isSelected: Boolean) {
        val ctx = requireContext()
        val builder = AlertDialog.Builder(ctx)
            .setTitle(model.name)
            .setMessage(
                buildString {
                    append(formatModelSummary(model))
                    if (model.license.isNotEmpty()) append("\nLicense: ${model.license}")
                    if (model.attribution.isNotEmpty()) append("\n${model.attribution}")
                }
            )
            .setNegativeButton(R.string.sign_delete_model) { _, _ ->
                SignModels.remove(ctx, model.id)
                val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
                if (prefs.getString(SignModels.PREF_MODEL, null) == model.id) {
                    prefs.edit().remove(SignModels.PREF_MODEL).apply()
                }
                rebuild()
            }
            .setNeutralButton(android.R.string.cancel, null)
        if (!isSelected) {
            builder.setPositiveButton(R.string.sign_use_model) { _, _ ->
                PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putString(SignModels.PREF_MODEL, model.id)
                    .apply()
                rebuild()
            }
        }
        builder.show()
    }

    private fun importFromUri(uri: Uri) {
        val ctx = requireContext().applicationContext
        Toast.makeText(ctx, R.string.sign_importing_pack, Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SignModels.importUri(ctx, uri) }
            }
            if (!isAdded) return@launch
            result.onSuccess { model ->
                PreferenceManager.getDefaultSharedPreferences(ctx)
                    .edit()
                    .putString(SignModels.PREF_MODEL, model.id)
                    .apply()
                Toast.makeText(requireContext(), getString(R.string.sign_imported_pack, model.name), Toast.LENGTH_SHORT).show()
                rebuild()
            }.onFailure { err ->
                Toast.makeText(requireContext(), err.message ?: getString(R.string.sign_import_failed), Toast.LENGTH_LONG).show()
            }
        }
    }
}
