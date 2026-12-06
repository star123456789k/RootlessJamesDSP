package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * Manages the user-selected allowlist of audio output device profiles.
 *
 * When [isFilterEnabled] is true, rootless audio processing only runs while the
 * currently active output device profile is in [getAllowedProfileIds], and pauses
 * automatically for all other outputs (including built-in speaker or unselected devices).
 */
class ActiveProfileManager : KoinComponent {

    private val context: Context by inject()
    private val routingObserver: RoutingObserver by inject()
    private val devicePresetManager: DevicePresetManager by inject()

    private val storage by lazy {
        context.getSharedPreferences(SHARED_PREFS_NAME, Context.MODE_PRIVATE)
    }

    data class SelectableProfile(
        val id: String,
        val name: String,
        val group: RoutingObserver.DeviceGroup,
        val isActive: Boolean,
        val isConnected: Boolean,
        val isSelected: Boolean,
    )

    fun isFilterEnabled(): Boolean {
        return storage.getBoolean(KEY_FILTER_ENABLED, true)
    }

    fun setFilterEnabled(enabled: Boolean) {
        storage.edit().putBoolean(KEY_FILTER_ENABLED, enabled).apply()
        Timber.i("ActiveProfileManager: filterEnabled=$enabled")
        notifyChanged()
    }

    fun getAllowedProfileIds(): Set<String> {
        return storage.getStringSet(KEY_ALLOWED_PROFILE_IDS, emptySet())
            ?.toSet()
            ?: emptySet()
    }

    fun isProfileAllowed(profileId: String): Boolean {
        return profileId in getAllowedProfileIds()
    }

    fun setProfileAllowed(profileId: String, allowed: Boolean) {
        val updated = getAllowedProfileIds().toMutableSet()
        if (allowed) {
            updated.add(profileId)
        } else {
            updated.remove(profileId)
        }
        storage.edit().putStringSet(KEY_ALLOWED_PROFILE_IDS, updated).apply()
        Timber.i("ActiveProfileManager: profile '$profileId' allowed=$allowed (total=${updated.size})")
        notifyChanged()
    }

    fun shouldBeActiveForDevice(device: RoutingObserver.Device?): Boolean {
        if (!isFilterEnabled()) return true
        val id = device?.id ?: return false
        return id in getAllowedProfileIds()
    }

    fun getSelectableProfiles(profileManager: ProfileManager? = null): List<SelectableProfile> {
        val activeDevice = routingObserver.refreshCurrentDevice()
        activeDevice?.let { devicePresetManager.registerDevice(it) }

        val connectedDevices = routingObserver.getConnectedOutputDevices()
        connectedDevices.forEach { devicePresetManager.registerDevice(it) }

        val connectedIds = connectedDevices.map { it.id }.toSet()
        val allowedIds = getAllowedProfileIds()
        val byId = LinkedHashMap<String, SelectableProfile>()

        fun putIfAbsent(
            id: String,
            name: String,
            group: RoutingObserver.DeviceGroup,
        ) {
            if (id.isBlank() || byId.containsKey(id)) return
            byId[id] = SelectableProfile(
                id = id,
                name = name,
                group = group,
                isActive = activeDevice != null && activeDevice.id == id,
                isConnected = id in connectedIds || (activeDevice != null && activeDevice.id == id),
                isSelected = id in allowedIds,
            )
        }

        activeDevice?.let { putIfAbsent(it.id, it.name, it.group) }
        connectedDevices.forEach { putIfAbsent(it.id, it.name, it.group) }

        devicePresetManager.getAllDevices().forEach { info ->
            val group = try {
                RoutingObserver.DeviceGroup.valueOf(info.group)
            } catch (_: IllegalArgumentException) {
                RoutingObserver.DeviceGroup.OTHER
            }
            putIfAbsent(info.id, info.name, group)
        }

        profileManager?.allProfiles?.forEach { profile ->
            val group = try {
                RoutingObserver.DeviceGroup.valueOf(profile.group)
            } catch (_: IllegalArgumentException) {
                RoutingObserver.DeviceGroup.OTHER
            }
            putIfAbsent(profile.id, profile.name, group)
        }

        return byId.values.sortedWith(
            compareByDescending<SelectableProfile> { it.isActive }
                .thenByDescending { it.isConnected }
                .thenByDescending { it.isSelected }
                .thenBy { it.name.lowercase() }
        )
    }

    private fun notifyChanged() {
        context.sendLocalBroadcast(Intent(Constants.ACTION_ACTIVE_PROFILES_CHANGED))
    }

    companion object {
        private const val SHARED_PREFS_NAME = "active_profile_filter"
        private const val KEY_FILTER_ENABLED = "filter_enabled"
        private const val KEY_ALLOWED_PROFILE_IDS = "allowed_profile_ids"
    }
}
