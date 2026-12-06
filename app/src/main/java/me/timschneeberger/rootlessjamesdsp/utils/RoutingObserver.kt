package me.timschneeberger.rootlessjamesdsp.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.content.getSystemService
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup.Companion.usesSingleProfile
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import kotlin.properties.Delegates


class RoutingObserver(val context: Context) : MediaRouter.Callback(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val callbacks = mutableListOf<RoutingChangedCallback>()
    private val router by lazy { MediaRouter.getInstance(context) }
    private val audioManager by lazy { context.getSystemService<AudioManager>()!! }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs: Preferences.App by inject()
    private var mediaRouter2Bridge: Any? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink }) {
                refreshCurrentDevice()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink }) {
                refreshCurrentDevice()
            }
        }
    }

    var currentDevice by Delegates.observable<Device?>(null) { _, old, new ->
        if (old?.id != new?.id || old?.group != new?.group || old?.name != new?.name) {
            Timber.d("RoutingObserver: currentDevice changed ${old?.id} -> ${new?.id} (${new?.name})")
            callbacks.toList().forEach { it.onRoutingDeviceChanged(new) }
        }
    }

    private val AudioDeviceInfo.deviceGroup: DeviceGroup
        get() = DeviceGroup.from(type)

    fun refreshCurrentDevice(): Device? {
        val resolved = resolveCurrentDevice()
        currentDevice = resolved
        return resolved
    }

    private fun resolveCurrentDevice(): Device? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bridge = getOrCreateMediaRouter2Bridge()
            bridge.resolveCurrentDevice()?.let { return it }
        }
        return router.selectedRoute.findOutputDevice()
    }

    fun getConnectedOutputDevices(): List<Device> {
        val devices = mutableListOf<Device>()
        resolveCurrentDevice()?.let { devices.add(it) }

        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .asSequence()
            .filter(AudioDeviceInfo::isSink)
            .filter { info ->
                when (info.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    AudioDeviceInfo.TYPE_HEARING_AID,
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_USB_ACCESSORY,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_HDMI,
                    AudioDeviceInfo.TYPE_HDMI_ARC,
                    AudioDeviceInfo.TYPE_HDMI_EARC -> true
                    else -> false
                }
            }
            .map { info ->
                Device(
                    info.productName?.toString().orEmpty(),
                    info.address.orEmpty(),
                    info.deviceGroup,
                )
            }
            .forEach { device -> devices.add(device) }

        return devices.distinctBy { it.id }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun getOrCreateMediaRouter2Bridge(): MediaRouter2Bridge {
        return (mediaRouter2Bridge as? MediaRouter2Bridge)
            ?: MediaRouter2Bridge().also { mediaRouter2Bridge = it }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private inner class MediaRouter2Bridge {
        private val mr2: MediaRouter2 = MediaRouter2.getInstance(context)
        private var registered = false

        private val routeCallback = object : MediaRouter2.RouteCallback() {
            override fun onRoutesUpdated(routes: List<MediaRoute2Info>) {
                refreshCurrentDevice()
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesAdded(routes: List<MediaRoute2Info>) {
                refreshCurrentDevice()
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesRemoved(routes: List<MediaRoute2Info>) {
                refreshCurrentDevice()
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesChanged(routes: List<MediaRoute2Info>) {
                refreshCurrentDevice()
            }
        }

        private val controllerCallback = object : MediaRouter2.ControllerCallback() {
            override fun onControllerUpdated(controller: MediaRouter2.RoutingController) {
                refreshCurrentDevice()
            }
        }

        private val transferCallback = object : MediaRouter2.TransferCallback() {
            override fun onTransfer(
                oldController: MediaRouter2.RoutingController,
                newController: MediaRouter2.RoutingController,
            ) {
                refreshCurrentDevice()
            }

            override fun onStop(controller: MediaRouter2.RoutingController) {
                refreshCurrentDevice()
            }
        }

        fun register() {
            if (registered) return
            registered = true
            try {
                val preference = RouteDiscoveryPreference.Builder(
                    listOf(MediaRoute2Info.FEATURE_LIVE_AUDIO),
                    false,
                ).build()
                mr2.registerRouteCallback(context.mainExecutor, routeCallback, preference)
                mr2.registerControllerCallback(context.mainExecutor, controllerCallback)
                mr2.registerTransferCallback(context.mainExecutor, transferCallback)
            } catch (ex: Exception) {
                registered = false
                Timber.w(ex, "MediaRouter2: failed to register callbacks")
            }
        }

        fun unregister() {
            if (!registered) return
            registered = false
            runCatching { mr2.unregisterRouteCallback(routeCallback) }
            runCatching { mr2.unregisterControllerCallback(controllerCallback) }
            runCatching { mr2.unregisterTransferCallback(transferCallback) }
        }

        fun resolveCurrentDevice(): Device? {
            val selectedRoute = try {
                mr2.systemController.selectedRoutes.firstOrNull()
            } catch (ex: Exception) {
                Timber.w(ex, "MediaRouter2: failed to read selectedRoutes")
                null
            } ?: return null

            val routeName = selectedRoute.name?.toString()?.trim().orEmpty()
            val routeId = selectedRoute.id
            val targetGroup = resolveGroup(selectedRoute, routeId)

            val sinks = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter(AudioDeviceInfo::isSink)

            if (targetGroup == DeviceGroup.SPEAKER) {
                val speakerSink = sinks.firstOrNull { it.deviceGroup == DeviceGroup.SPEAKER }
                return Device(
                    speakerSink?.productName?.toString().orEmpty(),
                    speakerSink?.address.orEmpty(),
                    DeviceGroup.SPEAKER,
                )
            }

            // Prefer exact product name match within target group (distinguishes multiple BT/USB devices)
            val matchedSink = sinks.firstOrNull { info ->
                info.deviceGroup == targetGroup &&
                    routeName.isNotEmpty() &&
                    info.productName?.toString().equals(routeName, ignoreCase = true)
            } ?: sinks.firstOrNull { info ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    info.type == selectedRoute.type
            } ?: sinks.firstOrNull { info ->
                info.deviceGroup == targetGroup
            }

            if (matchedSink != null) {
                val resolvedName = matchedSink.productName?.toString()?.takeIf { it.isNotBlank() } ?: routeName
                return Device(resolvedName, matchedSink.address.orEmpty(), matchedSink.deviceGroup)
            }

            if (targetGroup != DeviceGroup.OTHER || routeName.isNotEmpty()) {
                val fallbackAddr = routeId.substringAfter("address=", "").trim()
                return Device(routeName, fallbackAddr, targetGroup)
            }

            return null
        }

        private fun resolveGroup(route: MediaRoute2Info, routeId: String): DeviceGroup {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                when (route.type) {
                    MediaRoute2Info.TYPE_BUILTIN_SPEAKER -> return DeviceGroup.SPEAKER
                    MediaRoute2Info.TYPE_WIRED_HEADSET,
                    MediaRoute2Info.TYPE_WIRED_HEADPHONES -> return DeviceGroup.ANALOG
                    MediaRoute2Info.TYPE_BLUETOOTH_A2DP,
                    MediaRoute2Info.TYPE_BLE_HEADSET,
                    MediaRoute2Info.TYPE_HEARING_AID -> return DeviceGroup.BLUETOOTH
                    MediaRoute2Info.TYPE_USB_DEVICE,
                    MediaRoute2Info.TYPE_USB_ACCESSORY,
                    MediaRoute2Info.TYPE_USB_HEADSET -> return DeviceGroup.USB
                    MediaRoute2Info.TYPE_HDMI -> return DeviceGroup.HDMI
                    else -> {
                        val mapped = DeviceGroup.from(route.type)
                        if (mapped != DeviceGroup.OTHER) return mapped
                    }
                }
            }

            val upperId = routeId.uppercase()
            return when {
                upperId.contains("BUILTIN_SPEAKER") -> DeviceGroup.SPEAKER
                upperId.contains("BLUETOOTH") || upperId.contains("BLE_") || upperId.contains("HEARING_AID") -> DeviceGroup.BLUETOOTH
                upperId.contains("USB") -> DeviceGroup.USB
                upperId.contains("WIRED_HEAD") -> DeviceGroup.ANALOG
                upperId.contains("HDMI") -> DeviceGroup.HDMI
                else -> DeviceGroup.OTHER
            }
        }
    }

    private fun MediaRouter.RouteInfo.findOutputDevice(): Device? {
        val sinks = audioManager
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter(AudioDeviceInfo::isSink)

        val targetGroup = when {
            isBluetooth -> DeviceGroup.BLUETOOTH
            isUsb -> DeviceGroup.USB
            isHeadphone -> DeviceGroup.ANALOG
            isHdmi -> DeviceGroup.HDMI
            isDeviceSpeaker -> DeviceGroup.SPEAKER
            else -> DeviceGroup.OTHER
        }

        val routeName = name?.toString()?.trim().orEmpty()
        val matched = sinks.firstOrNull { info ->
            info.deviceGroup == targetGroup &&
                routeName.isNotEmpty() &&
                info.productName?.toString().equals(routeName, ignoreCase = true)
        } ?: sinks.firstOrNull { info ->
            info.deviceGroup == targetGroup
        }

        return matched?.let { device ->
            Device(
                device.productName?.toString().orEmpty(),
                device.address.orEmpty(),
                device.deviceGroup,
            )
        }
    }

    private val MediaRouter.RouteInfo.isHdmi: Boolean
        @SuppressLint("DiscouragedApi")
        /*
            Breaking changes in Android 14:
            - 'HDMI' was replaced with 'External Device'
            - resource 'default_audio_route_name_hdmi' was renamed to 'default_audio_route_name_external_device'
            https://cs.android.com/android/_/android/platform/frameworks/base/+/376bae463a9e46437047efbd082c7ac56e1ced3f
         */
        get() = try {
            Resources.getSystem().getText(
                Resources.getSystem().getIdentifier(
                    sdkAbove(34 /* FIXME Build.VERSION_CODES.UPSIDE_DOWN_CAKE */) {
                        "default_audio_route_name_external_device"
                    }.below {
                        "default_audio_route_name_hdmi"
                    },
                    "string", "android"
                )
            ).let { hdmiName ->
                router.defaultRoute == this && hdmiName == name
            }
        }
        catch (ex: Resources.NotFoundException) {
            Timber.e("HDMI route name string not found")
            Timber.i(ex)
            // Fallback to unsafe check
            router.defaultRoute == this && name.contains("HDMI")
        }


    private val MediaRouter.RouteInfo.isUsb: Boolean
        @SuppressLint("DiscouragedApi")
        get() = sdkAbove(Build.VERSION_CODES.Q) {
            Resources.getSystem().getText(
                Resources.getSystem().getIdentifier(
                    "default_audio_route_name_usb", "string", "android"
                )
            )
        }.below {
            ""
        }.let { usbName ->
            router.defaultRoute == this && usbName == name
        }

    private val MediaRouter.RouteInfo.isHeadphone: Boolean
        @SuppressLint("DiscouragedApi")
        get() = Resources.getSystem().getText(
            Resources.getSystem().getIdentifier(
                "default_audio_route_name_headphones", "string", "android"
            )
        ).let { hpName ->
            router.defaultRoute == this && hpName == name
        }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when(key) {
            context.getString(R.string.key_device_profiles_enable) -> {
                if(prefs.get<Boolean>(R.string.key_device_profiles_enable))
                    retrigger()
            }
        }
    }

    override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
        refreshCurrentDevice()
    }

    override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
        refreshCurrentDevice()
    }

    override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
        router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)
        refreshCurrentDevice()
    }

    fun retrigger() {
        refreshCurrentDevice()
        callbacks.toList().forEach { callback -> currentDevice?.let(callback::onRoutingDeviceChanged) }
    }

    fun registerOnRoutingChangeListener(callback: RoutingChangedCallback) {
        if (callbacks.isEmpty()) {
            prefs.registerOnSharedPreferenceChangeListener(this)
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getOrCreateMediaRouter2Bridge().register()
            } else {
                router.addCallback(
                    MediaRouteSelector.Builder()
                        .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
                        .build(),
                    this,
                    0
                )
            }
        }
        if (!callbacks.contains(callback)) {
            callbacks.add(callback)
        }
        val prevId = currentDevice?.id
        val resolved = refreshCurrentDevice()
        if (resolved != null && resolved.id == prevId) {
            callback.onRoutingDeviceChanged(resolved)
        }
    }

    fun unregisterOnRoutingChangeListener(callback: RoutingChangedCallback) {
        callbacks.remove(callback)

        if (callbacks.isEmpty()) {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                (mediaRouter2Bridge as? MediaRouter2Bridge)?.unregister()
            } else {
                router.removeCallback(this)
            }
        }
    }

    interface RoutingChangedCallback {
        fun onRoutingDeviceChanged(device: Device?)
    }

    inner class Device(
        private val productName: String,
        private val address: String,
        val group: DeviceGroup,
    ) {
        init {
            // Log unexpected events
            if(!group.usesSingleProfile() && !hasProductName() && address.isBlank()) {
                Timber.w("Device has no valid product name or address: group=$group")
            }
        }

        private fun bluetoothIdentifier(): String {
            val cleanAddr = address.trim()
            if (cleanAddr.isNotEmpty() && cleanAddr != "02:00:00:00:00:00") return cleanAddr
            return productName.trim()
        }

        val id: String
            get() = if(group.usesSingleProfile())
                group.name.lowercase()
            else
                "${group.name.lowercase()}_${(if(group == DeviceGroup.BLUETOOTH) bluetoothIdentifier() else productName).lowercase().sanitize()}"
        val name: String
            // If single profile, only use generic name
            get() = if(group.usesSingleProfile())
                context.getString(group.nameRes)
            // If Bluetooth device without name or address, resort to generic unknown label
            else if(group == DeviceGroup.BLUETOOTH && !hasProductName() && address.isBlank())
                "${context.getString(group.nameRes)} (${context.getString(R.string.group_unknown)})"
            else {
                "${if(hasProductName()) productName else address} (${context.getString(group.nameRes)})".let {
                    // Cleanup USB driver name prefix
                    if(group == DeviceGroup.USB)
                        it.replace("USB-Audio - ", "")
                    else
                        it
                }
            }


        override fun toString() = "Device(id=$id, group=$group, name='$name', productName='$productName', address='$address')"
        private fun hasProductName(): Boolean {
            // Special case: you can connect two phones of the same model name via bluetooth
            return (productName != Build.MODEL || group == DeviceGroup.BLUETOOTH) && productName.isNotEmpty()
        }
        private fun String.sanitize() = this.replace("[ \\;/:*?\"<>|&']".toRegex(),"_")
    }

    enum class DeviceGroup(@StringRes val nameRes: Int) {
        /* WARNING: Names of existing enum members are used as stable ids and must not be changed */
        ANALOG(R.string.group_wired_headphones),
        BLUETOOTH(R.string.group_bluetooth),
        HDMI(R.string.group_hdmi),
        SPEAKER(R.string.group_speaker),
        USB(R.string.group_usb),
        OTHER(R.string.group_unknown);

        companion object {
            fun DeviceGroup.usesSingleProfile() = this == ANALOG || this == SPEAKER || this == OTHER

            fun from(type: Int) = when (type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> SPEAKER
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> ANALOG
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_HEARING_AID -> BLUETOOTH
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET -> USB
                AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_HDMI_EARC,
                AudioDeviceInfo.TYPE_HDMI -> HDMI
                else -> OTHER
            }
        }
    }
}