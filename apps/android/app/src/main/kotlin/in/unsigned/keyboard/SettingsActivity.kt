package `in`.unsigned.keyboard

import android.content.ContentResolver
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `in`.unsigned.keyboard.packs.ImportPlan
import `in`.unsigned.keyboard.packs.PackRepository
import `in`.unsigned.keyboard.settings.BackupRestoreFragment
import `in`.unsigned.keyboard.settings.HomeSettingsFragment
import `in`.unsigned.keyboard.settings.KeysFeedbackSettingsFragment
import `in`.unsigned.keyboard.settings.LanguageResourcesFragment
import `in`.unsigned.keyboard.settings.LanguagesSettingsFragment
import `in`.unsigned.keyboard.settings.LookLayoutSettingsFragment
import `in`.unsigned.keyboard.settings.PersonalDictionaryFragment
import `in`.unsigned.keyboard.settings.PrivacyClipboardSettingsFragment
import `in`.unsigned.keyboard.settings.RefreshableSettings
import `in`.unsigned.keyboard.settings.RegistryFragment
import `in`.unsigned.keyboard.settings.SettingsPalette
import `in`.unsigned.keyboard.settings.SettingsSearchFragment
import `in`.unsigned.keyboard.settings.SignSettingsFragment
import `in`.unsigned.keyboard.settings.ThemeEditorFragment
import `in`.unsigned.keyboard.settings.ThemesFragment
import `in`.unsigned.keyboard.settings.ToolbarActionsFragment
import `in`.unsigned.keyboard.settings.TranslateSettingsFragment
import `in`.unsigned.keyboard.settings.TypingSettingsFragment
import `in`.unsigned.keyboard.settings.VoiceSettingsFragment
import `in`.unsigned.keyboard.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(this)
    private var importDialog: AlertDialog? = null
    private var importJob: Job? = null
    private val onThemeChanged = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
        if (key == AppTheme.PREF_KEY || key == null) {
            AppTheme.apply(delegate, shared.getString(AppTheme.PREF_KEY, null))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.apply(delegate, AppTheme.savedMode(this))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        applySystemBars()

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.settings_container, HomeSettingsFragment())
                .commit()
            importFromIntent(intent)
            openPage(intent)
        }
    }

    private fun applySystemBars() {
        val palette = SettingsPalette.of(this)
        window.statusBarColor = palette.canvas
        window.navigationBarColor = palette.canvas
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !palette.dark
        controller.isAppearanceLightNavigationBars = !palette.dark
    }

    override fun onStart() {
        super.onStart()
        prefs.registerOnSharedPreferenceChangeListener(onThemeChanged)
        AppTheme.apply(delegate, AppTheme.savedMode(this))
        applySystemBars()
    }

    override fun onStop() {
        prefs.unregisterOnSharedPreferenceChangeListener(onThemeChanged)
        super.onStop()
    }

    override fun onDestroy() {
        importDialog?.dismiss()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        importFromIntent(intent)
        openPage(intent)
    }

    private fun openPage(intent: Intent?) = when (intent?.getStringExtra(EXTRA_PAGE)) {
        PAGE_VOICE -> showVoice()
        PAGE_SIGN -> showSign()
        PAGE_TRANSLATE -> showTranslate()
        else -> {}
    }

    private fun importFromIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: return
        importPack(uri)
    }

    internal fun importPack(uri: Uri) {
        importDialog?.dismiss()
        importJob?.cancel()
        importJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) { PackRepository.prepareImport(applicationContext, uri) }
                .onSuccess(::showImportPlan)
                .onFailure(::showImportError)
        }
    }

    private fun showImportPlan(plan: ImportPlan) {
        if (!plan.needsConfirmation) {
            installImport(plan, false)
            return
        }
        val changes = plan.packs.filter { it.replaces != null && it.status != "same" }.map { incoming ->
            getString(R.string.settings_resource_replace_item, incoming.name, incoming.id, incoming.replaces.orEmpty(), incoming.version)
        }
        importDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_resource_replace_title)
            .setMessage(changes.joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.settings_resource_replace) { _, _ ->
                installImport(plan, true)
            }
            .show()
    }

    private fun installImport(plan: ImportPlan, confirmed: Boolean) {
        importJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) { PackRepository.install(applicationContext, plan, confirmed) }
                .onSuccess { installed ->
                    val message = if (installed.size != 1) {
                        resources.getQuantityString(R.plurals.settings_resource_bundle_toast, installed.size, installed.size)
                    } else {
                        getString(R.string.settings_resource_imported_toast, installed.single().name)
                    }
                    Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_LONG).show()
                    (supportFragmentManager.findFragmentById(R.id.settings_container) as? RefreshableSettings)?.refresh()
                }
                .onFailure(::showImportError)
        }
    }

    private fun showImportError(error: Throwable) {
        importDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_resource_import_error)
            .setMessage(R.string.settings_resource_import_error_message)
            .setNeutralButton(R.string.settings_resource_details) { _, _ ->
                importDialog = MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.settings_resource_details)
                    .setMessage(error.message ?: error.javaClass.simpleName)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    internal fun showLanguages() = openSettingsPage(LanguagesSettingsFragment(), "languages")
    internal fun showLookLayout() = openSettingsPage(LookLayoutSettingsFragment(), "look")
    internal fun showTyping() = openSettingsPage(TypingSettingsFragment(), "typing")
    internal fun showKeysFeedback() = openSettingsPage(KeysFeedbackSettingsFragment(), "keys")
    internal fun showPrivacyClipboard() = openSettingsPage(PrivacyClipboardSettingsFragment(), "privacy")
    internal fun showBackupRestore() = openSettingsPage(BackupRestoreFragment(), "backup_restore")
    internal fun showThemes() = openSettingsPage(ThemesFragment(), "themes")

    internal fun showThemeEditor(base: String?) {
        openSettingsPage(ThemeEditorFragment().apply {
            arguments = Bundle().apply { putString("base", base) }
        }, "theme_editor")
    }

    internal fun showSettingsSearch() = openSettingsPage(SettingsSearchFragment(), "search")

    internal fun showSearchTarget(page: String, key: String) {
        val fragment: Fragment = when (page) {
            "languages" -> LanguagesSettingsFragment()
            "look" -> LookLayoutSettingsFragment()
            "typing" -> TypingSettingsFragment()
            "keys" -> KeysFeedbackSettingsFragment()
            "privacy" -> PrivacyClipboardSettingsFragment()
            "resources" -> LanguageResourcesFragment()
            "backup" -> BackupRestoreFragment()
            "toolbar" -> ToolbarActionsFragment()
            "voice" -> VoiceSettingsFragment()
            "sign" -> SignSettingsFragment()
            "translate" -> TranslateSettingsFragment()
            "themes" -> ThemesFragment()
            "personal_dictionary" -> PersonalDictionaryFragment()
            else -> HomeSettingsFragment()
        }
        fragment.arguments = Bundle().apply { putString("search_key", key) }
        openSettingsPage(fragment, page)
    }

    internal fun showLanguageResources() = openSettingsPage(LanguageResourcesFragment(), "language_resources")

    /** [kind]: show only that registry kind (voice models from Voice typing settings). */
    internal fun showRegistry(kind: String? = null) = openSettingsPage(RegistryFragment().apply {
        arguments = Bundle().apply { putString(RegistryFragment.ARG_KIND, kind) }
    }, "registry")

    internal fun showVoice() = openSettingsPage(VoiceSettingsFragment(), "voice")
    internal fun showSign() = openSettingsPage(SignSettingsFragment(), "sign")
    internal fun showTranslate() = openSettingsPage(TranslateSettingsFragment(), "translate")
    internal fun showPersonalDictionary() = openSettingsPage(PersonalDictionaryFragment(), "personal_dictionary")
    internal fun showToolbarActions() = openSettingsPage(ToolbarActionsFragment(), "toolbar_actions")

    private fun openSettingsPage(fragment: Fragment, name: String) {
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.settings_container, fragment)
            .addToBackStack(name)
            .commit()
    }

    companion object {
        const val EXTRA_PAGE = "in.unsigned.keyboard.extra.PAGE"
        const val PAGE_VOICE = "voice"
        const val PAGE_SIGN = "sign"
        const val PAGE_TRANSLATE = "translate"
    }
}
