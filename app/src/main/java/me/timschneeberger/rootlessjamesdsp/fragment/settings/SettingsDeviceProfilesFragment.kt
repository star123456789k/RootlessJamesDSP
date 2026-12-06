package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.Intent
import android.os.Bundle
import androidx.preference.Preference
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.ActiveProfilesActivity
import me.timschneeberger.rootlessjamesdsp.utils.ActiveProfileManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import org.koin.android.ext.android.inject

class SettingsDeviceProfilesFragment : SettingsBaseFragment() {

    private val activeProfileManager: ActiveProfileManager by inject()
    private val activeProfilesPref by lazy {
        findPreference<Preference>(getString(R.string.key_device_profiles_active_filter))
    }
    private val profilesInfo by lazy { findPreference<Preference>(getString(R.string.key_device_profiles_info)) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_device_profiles_preferences, rootKey)

        activeProfilesPref?.isVisible = isRootless()
        activeProfilesPref?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), ActiveProfilesActivity::class.java))
            true
        }
        updateActiveProfilesSummary()

        profilesInfo?.setOnPreferenceClickListener {
            context?.showAlert(
                R.string.profiles_info_title,
                R.string.profiles_info_content
            )
            true
        }
    }

    override fun onResume() {
        super.onResume()
        updateActiveProfilesSummary()
    }

    private fun updateActiveProfilesSummary() {
        val pref = activeProfilesPref ?: return
        pref.summary = if (!activeProfileManager.isFilterEnabled()) {
            getString(R.string.active_profiles_settings_summary_disabled)
        } else {
            val count = activeProfileManager.getAllowedProfileIds().size
            if (count == 0) {
                getString(R.string.active_profiles_settings_summary_empty)
            } else {
                getString(R.string.active_profiles_settings_summary_enabled, count)
            }
        }
    }

    companion object {
        fun newInstance(): SettingsDeviceProfilesFragment {
            return SettingsDeviceProfilesFragment()
        }
    }
}