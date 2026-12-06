package me.timschneeberger.rootlessjamesdsp.activity

import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.ActivityActiveProfilesBinding
import me.timschneeberger.rootlessjamesdsp.databinding.ItemActiveProfileBinding
import me.timschneeberger.rootlessjamesdsp.utils.ActiveProfileManager
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import org.koin.android.ext.android.inject

/**
 * Dedicated screen allowing the user to select which audio output device profiles
 * automatically turn JamesDSP ON, while pausing audio processing on all other outputs.
 */
class ActiveProfilesActivity : BaseActivity(), RoutingObserver.RoutingChangedCallback {

    private lateinit var binding: ActivityActiveProfilesBinding
    private val activeProfileManager: ActiveProfileManager by inject()
    private val routingObserver: RoutingObserver by inject()
    private lateinit var adapter: ActiveProfileAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityActiveProfilesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setTitle(R.string.title_activity_active_profiles)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        adapter = ActiveProfileAdapter { profile ->
            activeProfileManager.setProfileAllowed(profile.id, !profile.isSelected)
            refreshUi()
        }
        binding.profilesRecycler.layoutManager = LinearLayoutManager(this)
        binding.profilesRecycler.adapter = adapter
        binding.profilesRecycler.itemAnimator = null

        binding.filterSwitch.isChecked = activeProfileManager.isFilterEnabled()
        binding.filterSwitch.setOnCheckedChangeListener { _, isChecked ->
            activeProfileManager.setFilterEnabled(isChecked)
            refreshUi()
        }

        refreshUi()
    }

    override fun onStart() {
        super.onStart()
        routingObserver.registerOnRoutingChangeListener(this)
        refreshUi()
    }

    override fun onStop() {
        routingObserver.unregisterOnRoutingChangeListener(this)
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_active_profiles, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_refresh -> {
                refreshUi()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
        runOnUiThread { refreshUi() }
    }

    private fun refreshUi() {
        val filterEnabled = activeProfileManager.isFilterEnabled()
        val currentDevice = routingObserver.refreshCurrentDevice()
        val currentName = currentDevice?.name ?: getString(R.string.active_profiles_current_unknown)

        binding.currentStatusText.text = when {
            !filterEnabled -> getString(R.string.active_profiles_current_all, currentName)
            activeProfileManager.shouldBeActiveForDevice(currentDevice) ->
                getString(R.string.active_profiles_current_on, currentName)
            else -> getString(R.string.active_profiles_current_off, currentName)
        }

        val profiles = activeProfileManager.getSelectableProfiles(app.profileManager)
        adapter.submit(profiles, filterEnabled)

        binding.profilesRecycler.visibility = if (profiles.isEmpty()) View.GONE else View.VISIBLE
        binding.emptyText.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
    }

    private class ActiveProfileAdapter(
        private val onToggle: (ActiveProfileManager.SelectableProfile) -> Unit,
    ) : RecyclerView.Adapter<ActiveProfileAdapter.ViewHolder>() {

        private var items: List<ActiveProfileManager.SelectableProfile> = emptyList()
        private var filterEnabled: Boolean = true

        fun submit(newItems: List<ActiveProfileManager.SelectableProfile>, enabled: Boolean) {
            items = newItems
            filterEnabled = enabled
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemActiveProfileBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position], filterEnabled)
        }

        override fun getItemCount(): Int = items.size

        inner class ViewHolder(
            private val binding: ItemActiveProfileBinding,
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(item: ActiveProfileManager.SelectableProfile, enabled: Boolean) {
                val ctx = binding.root.context
                binding.profileName.text = item.name

                val statusBadge = when {
                    item.isActive -> ctx.getString(R.string.active_profiles_badge_active)
                    item.isConnected -> ctx.getString(R.string.active_profiles_badge_connected)
                    else -> ctx.getString(R.string.active_profiles_badge_saved)
                }
                val groupLabel = ctx.getString(item.group.nameRes)
                binding.profileSubtitle.text = "$statusBadge • $groupLabel"

                binding.profileIcon.setImageDrawable(
                    ContextCompat.getDrawable(ctx, iconForGroup(item.group))
                )

                val indicatorColor = ContextCompat.getColor(
                    ctx,
                    if (item.isActive) R.color.accent_device_active else R.color.device_outline_default
                )
                binding.activeIndicator.setBackgroundColor(indicatorColor)
                binding.root.strokeWidth = if (item.isActive) 2 else 0

                binding.profileCheckbox.isChecked = item.isSelected
                binding.profileCheckbox.isEnabled = enabled
                binding.root.alpha = if (enabled) 1.0f else 0.55f
                binding.root.isEnabled = enabled
                binding.root.setOnClickListener {
                    if (enabled) onToggle(item)
                }
            }

            private fun iconForGroup(group: RoutingObserver.DeviceGroup): Int = when (group) {
                RoutingObserver.DeviceGroup.ANALOG -> R.drawable.ic_twotone_headphones_24dp
                RoutingObserver.DeviceGroup.BLUETOOTH -> R.drawable.ic_twotone_bluetooth_24dp
                RoutingObserver.DeviceGroup.HDMI -> R.drawable.ic_twotone_settings_input_hdmi_24dp
                RoutingObserver.DeviceGroup.SPEAKER -> R.drawable.ic_twotone_speaker_24dp
                RoutingObserver.DeviceGroup.USB -> R.drawable.ic_twotone_usb_24dp
                RoutingObserver.DeviceGroup.OTHER -> R.drawable.ic_twotone_device_unknown_24dp
            }
        }
    }
}
