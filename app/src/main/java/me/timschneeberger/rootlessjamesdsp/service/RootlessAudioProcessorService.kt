package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioPlaybackConfiguration
import android.media.AudioPlaybackConfigurationHidden
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import dev.rikka.tools.refine.Refine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.androideq.AndroidEq
import me.timschneeberger.rootlessjamesdsp.audio.DirectAudioRingBuffer
import me.timschneeberger.rootlessjamesdsp.audio.ProcessingMode
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackCaptureClient
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackPcmSource
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackCaptureUserService
import me.timschneeberger.rootlessjamesdsp.latency.LatencyTracer
import me.timschneeberger.rootlessjamesdsp.latency.LatencyTuning
import me.timschneeberger.rootlessjamesdsp.latency.PcmWriteUnits
import me.timschneeberger.rootlessjamesdsp.voiceisolation.PlaybackBufferAdapter
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.rootless.OnRootlessSessionChangeListener
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionDatabase
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionManager
import me.timschneeberger.rootlessjamesdsp.session.rootless.SessionRecordingPolicyManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_PREFERENCES_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SAMPLE_RATE_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_HARD_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_RELOAD_LIVEPROG
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_SOFT_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.ActivePlaybackSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.ActiveProfileManager
import me.timschneeberger.rootlessjamesdsp.utils.AudioOutputGuard
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.UnifiedPreampManager
import me.timschneeberger.rootlessjamesdsp.utils.UsbHardwareSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getParcelableAs
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger


@RequiresApi(Build.VERSION_CODES.Q)
class RootlessAudioProcessorService : BaseAudioProcessorService() {
    // System services
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    private val sampleRatePlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (isServiceStarted && !isServiceDisposing && !usbHardwareRateReconfigurationPending) {
                val currentDevice = routingObserver.refreshCurrentDevice()
                val allowed = shouldCaptureForDevice(currentDevice)
                if (!allowed && !isPausedForProfile) {
                    pauseCaptureForProfile(currentDevice)
                    return
                } else if (allowed && isPausedForProfile) {
                    // Don't bypass a pending Bluetooth/USB route-settle delay when playback starts mid-handshake
                    if (!mainHandler.hasCallbacks(outputRouteUpdateRunnable)) {
                        resumeCaptureForProfile()
                    }
                    return
                }
            }
            if (!isRunning) return

            // Loopback: формат микса фиксирован при регистрации policy, чужие
            // сессии не отслеживаются — детект частоты и fast-path не нужны
            if (loopbackCapture) return

            // [SPL] Быстрый mute: событие приходит в момент создания/гибели
            // трека плеера — раньше, чем пересозданную сессию отдаст dumpsys
            // (~0.5с). Вешаем mute прямо из конфига, минуя опрос
            val fastEntries = ArrayList<Triple<Int, Int, Int>>()
            configs?.forEach { config ->
                try {
                    val hidden = Refine.unsafeCast<AudioPlaybackConfigurationHidden>(config)
                    val sid = hidden.sessionId
                    val uid = hidden.clientUid
                    if (sid > 0 && uid > 0) {
                        fastEntries.add(
                            Triple(
                                sid,
                                uid,
                                config.audioAttributes?.usage ?: AudioAttributes.USAGE_UNKNOWN,
                            )
                        )
                    }
                }
                catch (ex: Exception) {
                    // Hidden API недоступен — сессию подхватит dump-путь
                }
            }
            sessionManager?.sessionDatabase?.syncFromPlaybackConfigs(fastEntries)
            Timber.d("[SPL] fast configs: ${fastEntries.size} entries [${fastEntries.joinToString(",") { "${it.first}/${it.second}" }}]")

            if (isUsbOutputConnected() && followUsbHardwareRate()) {
                applicationScope.launch(Dispatchers.IO) {
                    val sourceRate = ActivePlaybackSampleRateDetector.detect(
                        this@RootlessAudioProcessorService,
                        Process.myUid(),
                    )
                    mainHandler.post {
                        if (sourceRate > 0 && sourceRate != lastUsbSourceSampleRate) {
                            lastUsbSourceSampleRate = sourceRate
                            scheduleUsbHardwareRateReconfiguration()
                        }
                    }
                }
                return
            }

            // On Bluetooth (A2DP/BLE), Android routes through a fixed BT HAL sample rate.
            // Skip content sample-rate dumpsys + pipeline restarts to avoid dropouts on app switches.
            if (isBluetoothOutputActive()) {
                return
            }

            val generation = ++sampleRateDetectionGeneration
            val callbackRate = detectActiveContentSampleRate(configs)
            if (callbackRate > 0) {
                // Рейтинг контента скачет при каждом старте/паузе трека (в миксе
                // плееры с разными 44.1/48 кГц, новые плееры отдают ставку 0).
                // Рестарт пайплайна на каждый флип создавал окна без mute →
                // SPL-удар. Применяем только устоявшийся рейтинг: новое событие
                // сдвигает задержку и отменяет предыдущую заявку
                mainHandler.postDelayed({
                    if (generation == sampleRateDetectionGeneration && isRunning)
                        applyActiveContentSampleRate(callbackRate)
                }, CONTENT_RATE_SETTLE_DELAY_MS)
                return
            }

            applicationScope.launch(Dispatchers.IO) {
                val dumpRate = ActivePlaybackSampleRateDetector.detect(
                    this@RootlessAudioProcessorService,
                    Process.myUid(),
                )
                mainHandler.postDelayed({
                    if (generation == sampleRateDetectionGeneration && isRunning) {
                        applyActiveContentSampleRate(dumpRate)
                    }
                }, CONTENT_RATE_SETTLE_DELAY_MS)
            }
        }
    }
    private val outputRouteUpdateRunnable: Runnable = Runnable {
        val usbChanged = usbRouteChangedPending
        usbRouteChangedPending = false
        handleOutputRouteChanged(usbChanged)
    }
    private var pendingProfilePauseDevice: RoutingObserver.Device? = null
    private val pendingProfilePauseStopRetry: Runnable = object : Runnable {
        override fun run() {
            if (isServiceDisposing || !isPausedForProfile) {
                pendingProfilePauseDevice = null
                return
            }
            if (stopRecording()) {
                isProcessorDisposing = false
                val standbyDevice = pendingProfilePauseDevice ?: routingObserver.currentDevice
                pendingProfilePauseDevice = null
                Timber.i("Profile pause: delayed capture thread stop completed; releasing MediaProjection for standby")
                finalizeProfileStandby(standbyDevice)
            } else {
                Timber.w("Profile pause: capture thread still stopping; retrying")
                mainHandler.postDelayed(this, PROFILE_PAUSE_STOP_RETRY_MS)
            }
        }
    }
    private val routingChangedCallback = object : RoutingObserver.RoutingChangedCallback {
        override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
            if (!isServiceStarted || isServiceDisposing) return
            mainHandler.removeCallbacks(outputRouteUpdateRunnable)
            if (!shouldCaptureForDevice(device)) {
                usbRouteChangedPending = false
                pauseCaptureForProfile(device)
            } else {
                val delayMs = when {
                    usbRouteChangedPending || device?.group == RoutingObserver.DeviceGroup.USB ->
                        USB_ROUTE_SETTLE_DELAY_MS
                    device?.group == RoutingObserver.DeviceGroup.BLUETOOTH ->
                        BT_ROUTE_SETTLE_DELAY_MS
                    else -> OUTPUT_ROUTE_SETTLE_DELAY_MS
                }
                mainHandler.postDelayed(outputRouteUpdateRunnable, delayMs)
            }
        }
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!isServiceStarted || isServiceDisposing) return
            if (addedDevices.none { it.isSink }) return

            if (addedDevices.any { it.isSink && isUsbAudioDevice(it) }) {
                usbRouteChangedPending = true
            }
            val btAdded = addedDevices.any { it.isSink && isBluetoothAudioDevice(it) }
            routingObserver.refreshCurrentDevice()
            mainHandler.removeCallbacks(outputRouteUpdateRunnable)
            // USB profiles and Bluetooth A2DP/SSC/LDAC codecs negotiate asynchronously after
            // device-added; wait long enough for the route and HAL rate to settle before opening
            // AudioRecord/AudioTrack.
            val delayMs = when {
                usbRouteChangedPending -> USB_ROUTE_SETTLE_DELAY_MS
                btAdded -> BT_ROUTE_SETTLE_DELAY_MS
                else -> OUTPUT_ROUTE_SETTLE_DELAY_MS
            }
            mainHandler.postDelayed(outputRouteUpdateRunnable, delayMs)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (!isServiceStarted || isServiceDisposing) return
            if (removedDevices.none { it.isSink }) return

            if (removedDevices.any { it.isSink && isUsbAudioDevice(it) }) {
                activeUsbHardwareSampleRate = 0
                usbRouteChangedPending = true
                cancelPendingUsbHardwareRateReconfiguration()
            }
            val currentDevice = routingObserver.refreshCurrentDevice()
            mainHandler.removeCallbacks(outputRouteUpdateRunnable)
            if (!shouldCaptureForDevice(currentDevice)) {
                usbRouteChangedPending = false
                pauseCaptureForProfile(currentDevice)
            } else {
                mainHandler.post(outputRouteUpdateRunnable)
            }
        }
    }
    private var preferredMixerAttributesListener:
        AudioManager.OnPreferredMixerAttributesChangedListener? = null

    // Media projection token
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionStartIntent: Intent? = null
    private var isForegroundStarted = false
    private var currentFgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    @Volatile
    private var isReleasingProjection = false
    private var projectionRequestInFlight = false
    private var projectionRequestStartedAtMs = 0L
    private var projectionDeniedForDeviceId: String? = null
    private var lastObservedDeviceId: String? = null
    private var userPresentReceiverRegistered = false

    private val userPresentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_USER_PRESENT) return
            if (isServiceStarted && isPausedForProfile && !isServiceDisposing) {
                Timber.d("Device unlocked while in profile standby; checking active profile")
                projectionRequestInFlight = false
                projectionDeniedForDeviceId = null
                mainHandler.removeCallbacks(outputRouteUpdateRunnable)
                handleOutputRouteChanged(usbChanged = false)
            }
        }
    }

    // Processing
    private var recreateRecorderRequested = false
    @Volatile
    private var recorderThread: Thread? = null
    @Volatile
    private var captureInputThread: Thread? = null
    @Volatile
    private var activeRingBuffer: DirectAudioRingBuffer? = null
    private var isServiceStarted = false
    @Volatile
    private var isPausedForProfile = false
    private var usbRouteChangedPending = false

    // BUG-02: per-run cancellation token. Каждый запуск capture-потока получает
    // уникальный generation; stopRecording() инвалидирует текущее поколение, и
    // цикл завершается детерминированно, не полагаясь на interrupt() (read()/
    // write()/Future.get() его не прерывают). captureLock охраняет ссылку потока.
    private val captureGeneration = AtomicLong(0)
    private val captureLock = Any()
    private val wakeLockGuard = Any()
    private var captureWakeLock: PowerManager.WakeLock? = null

    // Текущие ресурсы capture-потока: нужны stopRecording(), чтобы снять
    // блокирующие IO-вызовы до join (иначе поток не завершится за timeout)
    @Volatile
    private var activeAudioRecord: AudioRecord? = null
    private var activeContentSampleRate = 0
    private var activeUsbHardwareSampleRate = 0
    private var lastUsbSourceSampleRate = 0
    private var lastCaptureDeviceId: String? = null
    private var lastCaptureDeviceGroup: RoutingObserver.DeviceGroup? = null
    private var lastCaptureSampleRate = 0
    private var ioErrorRestartCount = 0
    @Volatile
    private var dspBlowupRecoveryCount = 0
    @Volatile
    private var usbHardwareRateReconfigurationPending = false
    private var usbReconfigRunnable: Runnable? = null
    private var usbReconfigJob: Job? = null
    private var sampleRateDetectionGeneration = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var preferredUsbMixerDevice: AudioDeviceInfo? = null
    private var preferredUsbMixerAudioAttributes: AudioAttributes? = null
    private lateinit var engine: JamesDspLocalEngine
    private val isRunning: Boolean
        get() = recorderThread != null || captureInputThread != null

    // Privileged loopback capture (Shizuku): альтернативный источник PCM.
    // Оригинал не рендерится на устройство (AudioPolicy LOOP_BACK) — mute-
    // механика не нужна; sessionManager в этом режиме не создаётся
    private var loopbackCapture = false
    private var loopbackClient: LoopbackCaptureClient? = null

    // Session management
    private var sessionManager: RootlessSessionManager? = null
    private var sessionLossRetryCount = 0
    @Volatile
    private var notificationSessions: Array<IEffectSession> = emptyArray()

    // Idle detection
    @Volatile
    private var isProcessorIdle = false
    @Volatile
    private var suspendOnIdle = false

    // Exclude restricted apps flag
    private var excludeRestrictedSessions = false

    // Whether the app list names what to process rather than what to skip
    // (port d69429b, report K12)
    private var allowlistMode = false

    // Processing mode (Standard / Low-latency / Direct)
    private var processingMode: ProcessingMode = ProcessingMode.LOW_LATENCY

    // LatencyTracer для телеметрии (Low-latency mode)
    private var latencyTracer: LatencyTracer? = null

    // Active AudioTrack reference for smooth volume control
    @Volatile
    private var activeAudioTrack: AudioTrack? = null
    @Volatile
    private var smoothVolumeEnabled = false
    @Volatile
    private var smoothVolumeDb = 0.0

    // Termination flags
    private var isProcessorDisposing = false
    private var isServiceDisposing = false

    // Shared preferences
    private val preferences: Preferences.App by inject()
    private val preferencesVar: Preferences.Var by inject()
    private val routingObserver: RoutingObserver by inject()
    private val activeProfileManager: ActiveProfileManager by inject()

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    private val blockedAppObserver = Observer<List<BlockedApp>?> {
        Timber.d("blockedAppObserver: Database changed; ignored=${!isRunning || loopbackCapture}")
        if (isRunning && !loopbackCapture)
            recreateRecorderRequested = true
    }

    override fun onCreate() {
        super.onCreate()

        // Get reference to system services
        // Важно: MediaProjectionManager должен использовать applicationContext,
        // иначе MediaProjection удерживает ContextImpl сервиса → утечка через native GC root
        audioManager = applicationContext.getSystemService<AudioManager>()!!
        mediaProjectionManager = applicationContext.getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!

        // Privileged loopback (Shizuku) загружается ДО sessionManager: в этом
        // режиме mute-механика не создаётся вовсе — оригинал не рендерится на
        // устройство, глушить нечего, и mute-эффекты на сессиях только навредили
        // бы (заглушили бы сам loopback-микс)
        loopbackCapture = preferences.get<Boolean>(R.string.key_privileged_loopback)
        Timber.i("Privileged loopback capture: $loopbackCapture")

        // Setup session manager (только для MediaProjection-режима)
        if (!loopbackCapture) {
            sessionManager = RootlessSessionManager(this)
            sessionManager?.sessionDatabase?.setOnSessionLossListener(onSessionLossListener)
            sessionManager?.sessionDatabase?.setOnAppProblemListener(onAppProblemListener)
            sessionManager?.sessionDatabase?.registerOnSessionChangeListener(onSessionChangeListener)
            sessionManager?.sessionPolicyDatabase?.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        }

        // Setup core engine (deferred sync until startRecording() sets the real sample rate
        // so sample-rate-dependent filters & convolver IRs are never built at 0 Hz)
        engine = JamesDspLocalEngine(this, ProcessorMessageHandler())
        audioManager.registerAudioPlaybackCallback(
            sampleRatePlaybackCallback,
            Handler(Looper.getMainLooper()),
        )
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        routingObserver.registerOnRoutingChangeListener(routingChangedCallback)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerPreferredMixerAttributesListener()
        }

        // Setup general-purpose broadcast receiver
        val filter = IntentFilter()
        filter.addAction(ACTION_PREFERENCES_UPDATED)
        filter.addAction(ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(ACTION_SERVICE_SOFT_REBOOT_CORE)
        filter.addAction(Constants.ACTION_PARAMETRIC_EQ_CHANGED)
        filter.addAction(Constants.ACTION_SQUIG_PEQ_CHANGED)
        filter.addAction(Constants.ACTION_PREAMP_UPDATED)
        filter.addAction(Constants.ACTION_ACTIVE_PROFILES_CHANGED)
        filter.addAction(Constants.ACTION_CAPTURE_PERMISSION_DENIED)
        filter.addAction(me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.ACTION_VOLUME_CHANGED)
        registerLocalReceiver(broadcastReceiver, filter)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                userPresentReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            userPresentReceiverRegistered = true
        }.onFailure {
            Timber.w(it, "Failed to register ACTION_USER_PRESENT receiver")
        }

        // Setup shared preferences
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        loadFromPreferences(getString(R.string.key_powersave_suspend))
        loadFromPreferences(getString(R.string.key_session_exclude_restricted))
        loadFromPreferences(getString(R.string.key_blocklist_allowlist_mode))
        loadFromPreferences(getString(R.string.key_processing_mode))

        // Load smooth volume settings at startup
        smoothVolumeEnabled = preferences.get(R.string.key_smooth_volume_enabled)
        smoothVolumeDb = preferences.get<Float>(R.string.key_smooth_volume_db).toDouble()
        Timber.i("Smooth volume on startup: enabled=$smoothVolumeEnabled, vol=${smoothVolumeDb}dB")

        // Setup database observer
        blockedApps.observeForever(blockedAppObserver)

        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)

        // No need to recreate in this stage
        recreateRecorderRequested = false

        // Defer startForeground() to onStartCommand() (which runs immediately after onCreate)
        // so active-profile launches start directly with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // (matching upstream behavior with zero FGS type-promotion transition), while profile-OFF
        // standby starts with FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK and never shows the red pill.
        lastObservedDeviceId = routingObserver.refreshCurrentDevice()?.id
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {

        Timber.d("onStartCommand")

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START -> {
                Timber.d("Starting service")
            }
            ACTION_STOP -> {
                Timber.d("Stopping service")
                if (!isForegroundStarted) {
                    updateForegroundServiceType(
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                        ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
                    )
                }
                // Без сброса ProfileManager считает DSP включённым и показывает overlay
                // «Ask on connection», а повторный старт сервиса молча возобновляет обработку
                preferences.set(R.string.key_powered_on, false)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (isRunning) {
            return START_NOT_STICKY
        }

        // Cancel outdated notifications
        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)
        notificationManager.cancel(Notifications.ID_SERVICE_SESSION_LOSS)
        notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)

        // Direct Mode and privileged loopback must work without projection extras.
        val isDirectMode = processingMode == ProcessingMode.DIRECT
        val needsProjection = !isDirectMode && !loopbackCapture
        val incomingProjectionData: Intent? = if (needsProjection) {
            intent.extras?.getParcelableAs(EXTRA_MEDIA_PROJECTION_DATA)
        } else {
            null
        }

        val currentDevice = routingObserver.refreshCurrentDevice()
        lastObservedDeviceId = currentDevice?.id
        val allowed = shouldCaptureForDevice(currentDevice)

        // Already started in standby: attach a newly granted MediaProjection token when an
        // allowed profile becomes active (or discard if the route already switched back OFF).
        if (isPausedForProfile) {
            if (incomingProjectionData != null) {
                projectionRequestInFlight = false
                projectionDeniedForDeviceId = null
                if (!allowed) {
                    Timber.i("Ignoring MediaProjection token because current profile '${currentDevice?.name}' is OFF")
                    sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
                    pauseCaptureForProfile(currentDevice)
                    return START_NOT_STICKY
                }
                mainHandler.removeCallbacks(pendingProfilePauseStopRetry)
                pendingProfilePauseDevice = null
                if (acquireMediaProjection(incomingProjectionData)) {
                    isPausedForProfile = false
                    isProcessorDisposing = false
                    recreateRecorderRequested = false
                    sessionManager?.setPaused(false)
                    startRecording()
                    return START_REDELIVER_INTENT
                }
                Timber.w("Failed to acquire MediaProjection while resuming from standby")
                pauseCaptureForProfile(currentDevice)
                ServiceNotificationHelper.pushPermissionPromptNotification(this)
                return START_NOT_STICKY
            }

            if (allowed) {
                projectionDeniedForDeviceId = null
                resumeCaptureForProfile()
            }
            return START_NOT_STICKY
        }

        // Active profile is OFF at startup: enter standby with MEDIA_PLAYBACK FGS and NO MediaProjection.
        if (!allowed) {
            if (incomingProjectionData != null) {
                sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            }
            isServiceStarted = true
            preferences.set(R.string.key_powered_on, true)
            pauseCaptureForProfile(currentDevice)
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            return START_NOT_STICKY
        }

        // Active profile is ON and mode does not need MediaProjection (Direct or Shizuku loopback).
        if (!needsProjection) {
            mediaProjectionStartIntent = null
            mediaProjection = null
            updateForegroundServiceType(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceNotificationHelper.createServiceNotification(this, notificationSessions),
            )
            isServiceStarted = true
            preferences.set(R.string.key_powered_on, true)
            startRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            return START_REDELIVER_INTENT
        }

        // Active profile is ON in MediaProjection mode, but service was started without a token
        // (e.g. device connected right between UI check and onStartCommand): enter standby and request token.
        if (incomingProjectionData == null) {
            isServiceStarted = true
            preferences.set(R.string.key_powered_on, true)
            pauseCaptureForProfile(currentDevice)
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            requestMediaProjectionForResume(currentDevice)
            return START_NOT_STICKY
        }

        if (acquireMediaProjection(incomingProjectionData)) {
            isServiceStarted = true
            preferences.set(R.string.key_powered_on, true)
            startRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            return START_REDELIVER_INTENT
        }

        Timber.w("Failed to capture audio")
        if (!isForegroundStarted) {
            updateForegroundServiceType(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
            )
        }
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isServiceDisposing = true
        isServiceStarted = false
        isPausedForProfile = false
        projectionRequestInFlight = false
        isReleasingProjection = true
        mainHandler.removeCallbacks(outputRouteUpdateRunnable)
        mainHandler.removeCallbacks(pendingProfilePauseStopRetry)
        cancelPendingUsbHardwareRateReconfiguration()
        pendingProfilePauseDevice = null

        // Сервис уничтожен — DSP больше не обрабатывает звук
        preferences.set(R.string.key_powered_on, false)

        // Release the projection FIRST (port b387a23, report K12-adjacent
        // teardown order): if anything below fails, the capture must still be
        // handed back or every app on the device stays silent until this
        // process is killed.
        // Native code holds an internal callback that retains MediaProjection → ContextImpl → Service.
        // unregisterCallback removes our callback; stop() releases the native projection.
        // Setting to null allows GC to collect the Service once native releases its reference.
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
        mediaProjectionStartIntent = null

        // Stop recording and release engine
        // Очищаем listener ДО обнуления ссылки: binder может продержать Stub
        // (native GC root) неопределённое время после unbind, и пока client жив,
        // его listener анонимно захватывает сервис → утечка (LeakCanary #3119e6b)
        loopbackClient?.listener = null
        loopbackClient?.stop()
        loopbackClient = null
        stopRecording()
        releaseCaptureWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearPreferredUsbMixer()
        }
        engine.close()

        // BUG-02: после onDestroy не должно остаться callbacks/coroutines,
        // способных перезапустить capture loop (usbRouteRestart, отложенные
        // определения ставок, detector-корутины)
        mainHandler.removeCallbacksAndMessages(null)
        applicationScope.cancel()

        // Stop foreground service
        stopForeground(STOP_FOREGROUND_REMOVE)

        // Notify app about service termination
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        // Unregister database observer
        blockedApps.removeObserver(blockedAppObserver)
        audioManager.unregisterAudioPlaybackCallback(sampleRatePlaybackCallback)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        routingObserver.unregisterOnRoutingChangeListener(routingChangedCallback)
        mainHandler.removeCallbacks(outputRouteUpdateRunnable)
        mainHandler.removeCallbacks(pendingProfilePauseStopRetry)
        cancelPendingUsbHardwareRateReconfiguration()
        pendingProfilePauseDevice = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            unregisterPreferredMixerAttributesListener()
        }

        // Unregister receivers and release resources
        unregisterLocalReceiver(broadcastReceiver)
        if (userPresentReceiverRegistered) {
            runCatching { unregisterReceiver(userPresentReceiver) }
            userPresentReceiverRegistered = false
        }

        sessionManager?.sessionPolicyDatabase?.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager?.sessionDatabase?.unregisterOnSessionChangeListener(onSessionChangeListener)
        sessionManager?.destroy()

        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        // Уведомление состояния висит всегда: после остановки остаётся постоянное
        // «выключенное» уведомление с кнопкой запуска DSP
        ServiceNotificationHelper.pushDisabledNotification(this)

        stopSelf()
        super.onDestroy()
    }

    // Preferences listener
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener {
            _, key ->
        loadFromPreferences(key)
    }

    // Projection termination callback
    // WeakReference предотвращает утечку сервиса через native GC root в MediaProjection callback.
    // См. LeakCanary: GC Root: Global variable in native code → MediaProjectionCallback → this$0 → Service
    private val projectionCallback = object: MediaProjection.Callback() {
        private val serviceRef = WeakReference(this@RootlessAudioProcessorService)
        private val prefsVar = preferencesVar
        override fun onStop() {
            val service = serviceRef.get() ?: return
            if(service.isServiceDisposing || service.isPausedForProfile || service.isReleasingProjection) {
                // Planned shutdown or profile standby release
                return
            }

            if(prefsVar.get<Boolean>(R.string.key_is_activity_active)) {
                // Activity in foreground, toast too disruptive
                return
            }

            Timber.w("Capture permission revoked. Stopping service.")

            service.sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))

            service.toast(service.getString(R.string.capture_permission_revoked_toast))

            service.notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
            service.stopSelf()
        }
    }

    // General purpose broadcast receiver
    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // Fs-зависимые ViPER extras (attack/release компрессора, полка
                // Clarity, постоянные времени AGC, LPF Cure, задержка tape)
                // пересчитываются в C только в root-режиме (jamesdsp.c при смене
                // fs); rootless-обёртка хранит коэффициенты, поэтому на смену fs
                // их нужно пересинхронизировать.
                // Каждая карточка, а не только этот список: большинство эффектов
                // выводит задержки/фильтры/постоянные времени из частоты в момент
                // прихода настроек и не имеет собственного rate-refresh, а sync
                // пересылает только изменившиеся карточки. clearCache делает
                // изменёнными все namespace, как при soft reboot (port fd2c634,
                // report K8). forceRefresh в JamesDspWrapper.setSamplingRate
                // намеренно остаётся false (K8.2): ветка forceRefresh в
                // JamesDSPSetSampleRate ничего не знает про peq_loudness/
                // dynamicEq/fetcomp и прочие JNI-эффекты форка — их пересобирает
                // только полный resync, который и делает эта строка.
                ACTION_SAMPLE_RATE_UPDATED -> { engine.clearCache(); engine.syncWithPreferences() }
                ACTION_PREFERENCES_UPDATED -> engine.syncWithPreferences()
                Constants.ACTION_PARAMETRIC_EQ_CHANGED -> engine.syncWithPreferences(arrayOf(Constants.PREF_PEQ, Constants.PREF_OUTPUT))
                Constants.ACTION_SQUIG_PEQ_CHANGED -> engine.syncWithPreferences(arrayOf(Constants.PREF_SQUIG, Constants.PREF_PEQ))
                Constants.ACTION_PREAMP_UPDATED -> engine.setPreamp(UnifiedPreampManager.getPreampDb(this@RootlessAudioProcessorService))
                ACTION_SERVICE_RELOAD_LIVEPROG -> engine.syncWithPreferences(arrayOf(Constants.PREF_LIVEPROG))
                ACTION_SERVICE_HARD_REBOOT_CORE -> restartRecording()
                ACTION_SERVICE_SOFT_REBOOT_CORE -> requestAudioRecordRecreation()
                Constants.ACTION_ACTIVE_PROFILES_CHANGED -> {
                    if (isServiceStarted && !isServiceDisposing) {
                        projectionRequestInFlight = false
                        projectionDeniedForDeviceId = null
                        mainHandler.removeCallbacks(outputRouteUpdateRunnable)
                        handleOutputRouteChanged(usbChanged = false)
                    }
                }
                Constants.ACTION_CAPTURE_PERMISSION_DENIED -> {
                    projectionRequestInFlight = false
                    val keyguardLocked = getSystemService<KeyguardManager>()?.isKeyguardLocked == true
                    if (!keyguardLocked) {
                        projectionDeniedForDeviceId = routingObserver.currentDevice?.id
                    }
                    if (isServiceStarted && isPausedForProfile && !isServiceDisposing) {
                        val dev = routingObserver.refreshCurrentDevice()
                        if (shouldCaptureForDevice(dev)) {
                            ServiceNotificationHelper.pushPermissionPromptNotification(this@RootlessAudioProcessorService)
                        }
                    }
                }
                me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.ACTION_VOLUME_CHANGED -> {
                    smoothVolumeDb = intent.getDoubleExtra(
                        me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.EXTRA_VOLUME_DB, 0.0
                    )
                    smoothVolumeEnabled = true
                    applySmoothVolume()
                    Timber.i("Smooth volume applied: ${smoothVolumeDb}dB")
                }
            }
        }
    }

    // Session loss listener
    private val onSessionLossListener = object: RootlessSessionDatabase.OnSessionLossListener {
        override fun onSessionLost(sid: Int) {
            if (isPausedForProfile || isServiceDisposing) return
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_loss_ignore)) {
                // Check if retry count exceeded
                if(sessionLossRetryCount < SESSION_LOSS_MAX_RETRIES) {
                    // Retry
                    sessionLossRetryCount++
                    Timber.d("Session lost. Retry count: $sessionLossRetryCount/$SESSION_LOSS_MAX_RETRIES")
                    sessionManager?.pollOnce(false)
                    restartRecording()
                    return
                }
                else {
                    sessionLossRetryCount = 0
                    Timber.d("Giving up on saving session. User interaction required.")
                }

                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
                ServiceNotificationHelper.pushSessionLossNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent)
                this@RootlessAudioProcessorService.toast(getString(R.string.session_control_loss_toast), false)
                Timber.w("Terminating service due to session loss")
                stopSelf()
            }
        }
    }

    // Session change listener
    private val onSessionChangeListener = object : OnRootlessSessionChangeListener {
        override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
            isProcessorIdle = sessionList.size == 0
            Timber.d("onSessionChanged: isProcessorIdle=$isProcessorIdle")

            notificationSessions = sessionList.values.toTypedArray()

            if (!isPausedForProfile) {
                ServiceNotificationHelper.pushServiceNotification(
                    this@RootlessAudioProcessorService,
                    notificationSessions
                )
            }
        }
    }

    // App problem listener
    private val onAppProblemListener = object : RootlessSessionDatabase.OnAppProblemListener {
        override fun onAppProblemDetected(uid: Int) {
            if (isPausedForProfile || isServiceDisposing) return
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_app_problem_ignore)) {
                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

                // Determine if we should redirect instantly, or push a non-intrusive notification
                if(preferencesVar.get<Boolean>(R.string.key_is_activity_active) ||
                    preferencesVar.get<Boolean>(R.string.key_is_app_compat_activity_active)) {
                    startActivity(
                        ServiceNotificationHelper.createAppTroubleshootIntent(
                            this@RootlessAudioProcessorService,
                            mediaProjectionStartIntent,
                            uid,
                            directLaunch = true
                        )
                    )
                    notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
                }
                else
                    ServiceNotificationHelper.pushAppIssueNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent, uid)

                this@RootlessAudioProcessorService.toast(getString(R.string.session_app_compat_toast), false)
                Timber.w("Terminating service due to app incompatibility; redirect user to troubleshooting options")
                stopSelf()
            }
        }
    }

    // Session policy change listener
    private val onSessionPolicyChangeListener = object : SessionRecordingPolicyManager.OnSessionRecordingPolicyChangeListener {
        override fun onSessionRecordingPolicyChanged(sessionList: HashMap<String, SessionRecordingPolicyEntry>, isMinorUpdate: Boolean) {
            if(!this@RootlessAudioProcessorService.excludeRestrictedSessions) {
                Timber.d("onRestrictedSessionChanged: blocked; excludeRestrictedSessions disabled")
                return
            }

            if(!isMinorUpdate) {
                Timber.d("onRestrictedSessionChanged: major update detected; requesting soft-reboot")
                requestAudioRecordRecreation()
            }
            else {
                Timber.d("onRestrictedSessionChanged: minor update detected")
            }
        }
    }

    private fun loadFromPreferences(key: String?){
        when (key) {
            getString(R.string.key_powersave_suspend) -> {
                suspendOnIdle = preferences.get<Boolean>(R.string.key_powersave_suspend)
                Timber.d("Suspend on idle set to $suspendOnIdle")
            }
            getString(R.string.key_session_exclude_restricted) -> {
                excludeRestrictedSessions = preferences.get<Boolean>(R.string.key_session_exclude_restricted)
                Timber.d("Exclude restricted set to $excludeRestrictedSessions")

                if (excludeRestrictedSessions) {
                    sessionManager?.pollOnce(false)
                }
                requestAudioRecordRecreation()
            }
            getString(R.string.key_privileged_loopback) -> {
                val newMode = preferences.get<Boolean>(R.string.key_privileged_loopback)
                if (newMode != loopbackCapture) {
                    Timber.i("Privileged loopback mode switched to $newMode; restarting capture")
                    loopbackCapture = newMode
                    if (isRunning) restartRecording()
                }
            }
            getString(R.string.key_blocklist_allowlist_mode) -> {
                allowlistMode = preferences.get<Boolean>(R.string.key_blocklist_allowlist_mode)
                Timber.d("App list allowlist mode set to $allowlistMode")

                // Android bakes the matching rules into the AudioRecord when
                // it is built, so flipping this changes nothing until the
                // recorder is rebuilt.
                requestAudioRecordRecreation()
            }
            getString(R.string.key_processing_mode) -> {
                        val modeInt = preferences.get<String>(R.string.key_processing_mode).toIntOrNull() ?: 1
                        val newMode = ProcessingMode.fromInt(modeInt)
                        Timber.i("Processing mode set to $newMode")
                        processingMode = newMode
                        // Всегда перенастраиваем AndroidEq и перезапускаем capture loop.
                        // При смене режима меняется supportsParametricEqCascade() (Direct→false, остальные→true),
                        // поэтому engine.syncWithPreferences() обязателен для перенастройки PEQ/GEQ.
                        AndroidEq.configure(androidEqSettings(newMode))
                        if (isRunning || isPausedForProfile) {
                            restartRecording()
                            // Перенастраиваем engine: PEQ переключается между native cascade и GraphicEQ fallback
                            engine.syncWithPreferences()
                        }
                    }
            getString(R.string.key_android_eq_limiter) -> {
                if (AndroidEq.configure(androidEqSettings(processingMode))) {
                    if (isRunning) restartRecording()
                }
            }
            getString(R.string.key_android_eq_latency) -> {
                if (AndroidEq.configure(androidEqSettings(processingMode))) {
                    if (isRunning) restartRecording()
                }
            }
            getString(R.string.key_smooth_volume_enabled) -> {
                val enabled = preferences.get<Boolean>(R.string.key_smooth_volume_enabled)
                smoothVolumeEnabled = enabled
                if (!enabled) {
                    smoothVolumeDb = 0.0
                }
                Timber.i("Smooth volume enabled set to $enabled")
                applySmoothVolume()
            }
        }
    }

    /** Создаёт настройки AndroidEq из текущих preferences для заданного режима. */
    private fun androidEqSettings(mode: ProcessingMode = processingMode) = AndroidEq.Settings(
        enabled = mode == ProcessingMode.DIRECT,
        blockSize = preferences.get<String>(R.string.key_android_eq_latency).toIntOrNull() ?: AndroidEq.DEFAULT_BLOCK_SIZE,
        limiter = preferences.get<Boolean>(R.string.key_android_eq_limiter),
        sampleRate = determineSamplingRate(),
    )

    // Request recreation of the AudioRecord object to update AudioPlaybackRecordingConfiguration
    fun requestAudioRecordRecreation() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("recreateAudioRecorder: service or processor already disposing")
            return
        }

        recreateRecorderRequested = true
    }

    // Start recording thread
    @SuppressLint("BinaryOperationInTimber")
    private fun startRecording() {
        synchronized(captureLock) {
            if (recorderThread?.isAlive == true || captureInputThread?.isAlive == true) {
                // BUG-02: два живых capture loop не должны существовать одновременно
                Timber.e("startRecording: capture thread already running; ignoring start request")
                return
            }
        }
        // Sanity check (only for capture-loop modes; loopback & Direct Mode do not require RECORD_AUDIO)
        if (!AndroidEq.isEnabled && !loopbackCapture && !hasRecordPermission()) {
            Timber.e("Record audio permission missing. Can't record")
            stopSelf()
            return
        }

        // Only run audio processing when the active output device matches a user-selected profile.
        val currentDevice = routingObserver.refreshCurrentDevice()
        if (currentDevice?.id != lastObservedDeviceId) {
            lastObservedDeviceId = currentDevice?.id
            projectionDeniedForDeviceId = null
        }
        if (!shouldCaptureForDevice(currentDevice)) {
            pauseCaptureForProfile(currentDevice)
            return
        }
        if (!AndroidEq.isEnabled && !loopbackCapture && mediaProjection == null) {
            Timber.i("startRecording: MediaProjection not active yet; staying in standby and requesting authorization")
            isPausedForProfile = true
            sessionManager?.setPaused(true)
            updateForegroundServiceType(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceNotificationHelper.createProfilePausedNotification(this, currentDevice?.name),
            )
            requestMediaProjectionForResume(currentDevice)
            return
        }
        isPausedForProfile = false
        sessionManager?.setPaused(false)

        // Direct Mode: capture loop не запускается.
        // AndroidEq создаёт DynamicsProcessing для каждой сессии приложения.
        // RECORD_AUDIO permission не требуется в Direct Mode.
        if (AndroidEq.isEnabled) {
            Timber.i("Direct Mode: skipping capture loop, using Android EQ only")
            // В Direct Mode capture loop не запускается, но engine.sampleRate
            // нужен для корректного расчёта biquad-коэффициентов PEQ (fallback-merge).
            val directSampleRate = determineSamplingRate()
            if(engine.sampleRate.toInt() != directSampleRate) {
                Timber.d("Direct Mode: sample rate set to ${directSampleRate}Hz")
                engine.sampleRate = directSampleRate.toFloat()
            }
            // Синхронизируем настройки: supportsParametricEqCascade() теперь false → PEQ через fallback
            engine.syncWithPreferences()
            sessionManager?.pollOnce(false)
            ServiceNotificationHelper.pushServiceNotification(this, notificationSessions)
            synchronized(captureLock) {
                if (recorderThread?.isAlive == true) {
                    Timber.e("Direct Mode: capture thread already running; ignoring start request")
                    return
                }
                // Токен выделяем до создания потока: stop() инкрементит generation
                // после нас, и только что созданный поток гарантированно его увидит
                val runGeneration = captureGeneration.incrementAndGet()
                recorderThread = Thread {
                    while (captureGeneration.get() == runGeneration) {
                        try {
                            Thread.sleep(1000)
                        } catch (e: InterruptedException) {
                            break
                        }
                    }
                }
                recorderThread!!.start()
            }
            return
        }

        // Privileged loopback (Shizuku): Recording permission не нужна — sink
        // REMOTE_SUBMIX живёт в shell-процессе UserService. Формат фиксирован
        // policy (48 кГц стерео PCM16); смена ставки контента отключена.
        if (loopbackCapture) {
            Timber.i("Privileged loopback capture mode")
            // One client per processor service. Repeated start/stop cycles create
            // new generations inside it, not independent Shizuku bindings.
            val client = loopbackClient ?: LoopbackCaptureClient(applicationContext).also {
                loopbackClient = it
            }
            if (!client.isShizukuReady()) {
                Timber.e("Privileged loopback: Shizuku is not running or not granted")
                toast(getString(R.string.privileged_loopback_start_failed), false)
                ServiceNotificationHelper.pushDisabledNotification(this)
                stopSelf()
                return
            }
            client.listener = object : LoopbackCaptureClient.Listener {
                override fun onStarted(sampleRate: Int, channels: Int) {
                    Timber.i("[Loopback] pipeline source ready: ${sampleRate} Hz / $channels ch")
                }

                override fun onError(code: Int, message: String) {
                    Timber.e("[Loopback] fatal: $code $message")
                    toast(getString(R.string.privileged_loopback_start_failed), false)
                    stopSelf()
                }

                override fun onStopped() {
                    Timber.i("[Loopback] capture stopped")
                }
            }
            loopbackClient = client
        }

        // Load preferences
        val requestedEncoding = if (loopbackCapture) AudioEncoding.PcmShort else AudioEncoding.fromInt(
            preferences.get<String>(R.string.key_audioformat_encoding).toIntOrNull() ?: 1
        )
        val sampleRate = if (loopbackCapture) LoopbackCaptureUserService.SAMPLE_RATE else determineSamplingRate()
        val requestedEncodingFormat = when (requestedEncoding) {
            AudioEncoding.PcmShort -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_FLOAT
        }
        val outputFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            configurePreferredUsbMixer(sampleRate, requestedEncodingFormat)
        } else {
            null
        } ?: buildOutputAudioFormat(requestedEncodingFormat, sampleRate)
        val encodingFormat = requestedEncodingFormat
        val encoding = requestedEncoding
        val bufferSize = preferences.get<Float>(R.string.key_audioformat_buffersize).toInt()

        // Low-latency tuning (PEQHUB approach: persistence + debug override)
        val tuning = LatencyTuning.load(this, processingMode.isLowLatency())
        // Privileged capture already arrives in exact 20 ms blocks. Preserve that cadence
        // so the shell pipe never starves. In MediaProjection modes, keep read blocks bounded
        // safely inside the r_submix AudioRecord FIFO (<= 2048 frames) to avoid input overruns.
        val initialReadFrames = if (loopbackCapture) {
            LoopbackCaptureUserService.PCM_BLOCK_FRAMES
        } else {
            val desiredFrames = if (tuning.readFrames > 0) {
                maxOf(tuning.readFrames, bufferSize)
            } else {
                bufferSize
            }
            desiredFrames.coerceIn(MIN_CAPTURE_READ_FRAMES, MAX_CAPTURE_READ_FRAMES)
        }
        val requestedFrames = maxOf(bufferSize, initialReadFrames)
        val recordFrameSizeBytes = 2 * bytesPerSample(encodingFormat)
        val outputFrameSizeBytes = outputFormat.channelCount * bytesPerSample(outputFormat.encoding)
        val bufferSizeBytes = requestedFrames * recordFrameSizeBytes
        val outputBufferSizeBytes = requestedFrames * outputFrameSizeBytes

        // Anti-stutter priority: QueueController frame dropping is disabled so audio
        // blocks are never discarded during CPU load or app switching.
        // Voice Isolation may grow the playback buffer in normal capture modes.
        val voiceIsolationBuffer = PlaybackBufferAdapter(sampleRate)

        // Create recorder and track
        var recorder: AudioRecord? = null
        val track: AudioTrack
        try {
            if (loopbackCapture) {
                // UserService (shell UID) поднимет policy и начнёт качать PCM в
                // pcmSource; read() ниже блокируется до первого блока
                loopbackClient?.start()
            } else {
                recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
            }
            track = buildAudioTrack(
                outputFormat,
                outputBufferSizeBytes,
            )
            activeAudioTrack = track
            activeAudioRecord = recorder
            // Apply current smooth volume (or reset to 0 dB / 1.0f if disabled)
            applySmoothVolume()
        }
        catch(ex: Exception) {
            Timber.e("Failed to create initial audio record/track")
            Timber.e(ex)
            toast(getString(R.string.privileged_loopback_start_failed), false)
            loopbackClient?.stop()
            loopbackClient = null
            stopSelf()
            return
        }

        // Clamp readFrames below the actual AudioRecord FIFO (e.g. 3072 frames on r_submix)
        // leaving at least one 1024-frame HAL block of margin so input reads never overrun.
        val readFrames = if (!loopbackCapture && recorder != null && recorder.bufferSizeInFrames > MIN_CAPTURE_READ_FRAMES) {
            val safeMaxFrames = (recorder.bufferSizeInFrames - 1024).coerceAtLeast(MIN_CAPTURE_READ_FRAMES)
            minOf(initialReadFrames, safeMaxFrames)
        } else {
            initialReadFrames
        }
        val readSamples = readFrames * 2 // 2 канала

        // LatencyTracer (PEQHUB approach: AudioTimestamp-based, marker detection)
        val tracer = LatencyTracer(sampleRate, tuning.trace)
        latencyTracer = tracer
        if (tuning.trace) {
            tracer.logConfig(org.json.JSONObject()
                .put("sample_rate", sampleRate)
                .put("buffer_size", bufferSize)
                .put("read_frames", readFrames)
                .put("track_buffer_frames", track.bufferSizeInFrames)
                .put("low_latency_track", false)
                .put("urgent_priority", true)
                .put("max_queue_frames", 0)
                .put("processing_mode", processingMode.name))
        }

        Timber.i("Sample rate: $sampleRate; Encoding: ${encoding.name}; " +
                "Buffer size: $bufferSize; Buffer size (bytes): $bufferSizeBytes; " +
                "HAL buffer size (bytes): ${determineBufferSize()}; " +
                "Mode: $processingMode; Read frames: $readFrames; " +
                "Record frames: ${recorder?.bufferSizeInFrames ?: -1}; " +
                "Track frames: ${track.bufferSizeInFrames}; Queue drop: disabled")

        val activeDevice = routingObserver.refreshCurrentDevice()
        lastCaptureDeviceId = activeDevice?.id
        lastCaptureDeviceGroup = activeDevice?.group
        lastCaptureSampleRate = sampleRate
        dspBlowupRecoveryCount = 0

        // Reset native DSP handle cleanly on pipeline start/route restart so no stale
        // or destabilized IIR/convolver delay lines carry over across routes or sample rates.
        engine.resetForPipelineStart(sampleRate.toFloat(), readFrames)

        // TODO Move all audio-related code to C++
        val pcmSource: LoopbackPcmSource? = loopbackClient?.pcmSource
        // Клиент своего поколения: finally не должен остановить чужой (новый)
        // клиент после restart (BUG-02)
        val ownLoopbackClient = loopbackClient
        // Уникальный токен поколения выделяем до создания потока: stopRecording()
        // инкрементит generation после нас, и поток гарантированно увидит остановку.
        // Цикл завершается даже если interrupt() не достигнут блокирующим вызовом.
        val runGeneration = captureGeneration.incrementAndGet()
        if (!loopbackCapture && encoding == AudioEncoding.PcmFloat && recorder != null) {
            startDecoupledDirectFloatPipeline(
                initialRecorder = recorder,
                track = track,
                outputFormat = outputFormat,
                encodingFormat = encodingFormat,
                sampleRate = sampleRate,
                bufferSizeBytes = bufferSizeBytes,
                readFrames = readFrames,
                recordFrameSizeBytes = recordFrameSizeBytes,
                runGeneration = runGeneration,
                tracer = tracer,
                voiceIsolationBuffer = voiceIsolationBuffer,
            )
            return
        }
        val captureThread = Thread {
            var performanceHintSession: PerformanceHintManager.Session? = null
            try {
                // Always run the audio capture/DSP thread at urgent audio priority
                // regardless of loopbackCapture mode to prevent glitches during app switches.
                try {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_URGENT_AUDIO,
                    )
                } catch (ex: Exception) {
                    Timber.w("Failed to set URGENT_AUDIO priority: ${ex.message}")
                }
                val adpfTargetWorkNanos = (readFrames * 500_000_000L / sampleRate)
                    .coerceIn(5_000_000L, 40_000_000L)
                performanceHintSession =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        runCatching {
                            getSystemService(PerformanceHintManager::class.java)
                                ?.createHintSession(intArrayOf(Process.myTid()), adpfTargetWorkNanos)
                        }.onFailure {
                            Timber.w(it, "Failed to create ADPF PerformanceHintSession")
                        }.getOrNull()
                    } else {
                        null
                    }
                if (performanceHintSession != null) {
                    Timber.i("ADPF PerformanceHintSession active (tid=${Process.myTid()}, target=${adpfTargetWorkNanos / 1_000_000L}ms)")
                }
                // Rebuilding the processing pipeline must not overwrite the current
                // session-aware notification with a false "idle" state.
                if (loopbackCapture) {
                    // В loopback-режиме список сессий пуст — показываем статус захвата
                    ServiceNotificationHelper.pushLoopbackNotification(applicationContext)
                } else {
                    ServiceNotificationHelper.pushServiceNotification(
                        applicationContext,
                        notificationSessions,
                    )
                }

                // Буферы аллоцируются под readSamples, а не bufferSize
                val floatBuffer = FloatArray(readSamples)
                val floatOutBuffer = FloatArray(readSamples)
                val shortBuffer = ShortArray(readSamples)
                val shortOutBuffer = ShortArray(readSamples)
                val packedOutputBuffer = ByteBuffer
                    .allocateDirect(readSamples * Int.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())

                // Pre-allocated silence chunks for ~150ms AudioTrack pre-fill before play(),
                // giving real buffered headroom against app-switch CPU/GC spikes with zero
                // heap allocations inside the audio loop.
                val prefillFrames = minOf(
                    (sampleRate * 3) / 20,
                    (track.bufferSizeInFrames / 2).coerceAtLeast(0),
                )
                val prefillShortChunk = ShortArray(PREFILL_CHUNK_FRAMES * 2)
                val prefillFloatChunk = FloatArray(PREFILL_CHUNK_FRAMES * 2)
                val prefillPackedChunk = ByteBuffer
                    .allocateDirect(PREFILL_CHUNK_FRAMES * 2 * Int.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())

                // [SPL] Диагностика удара при переключении трека: capture снимает сигнал
                // до mute-эффекта, поэтому onset = момент физического старта трека.
                // Сравнение с логом "[SPL] attach" даёт окно немыленного звука
                var consecutiveSilentBlocks = 0
                var gapStartAt = 0L

                // Тишина в capture = трек рвётся: сейчас открывается окно
                // смерти сессии (release -> create), которое короче обычного
                // интервала опроса. Сообщаем sessionManager'у — он учащает
                // refs-опрос audioflinger, пока capture молчит
                var captureGapNotified = false
                fun notifyCaptureGap(active: Boolean) {
                    if (captureGapNotified == active) return
                    captureGapNotified = active
                    applicationScope.launch {
                        sessionManager?.onCaptureSilenceChanged(active)
                    }
                }

                fun isSilentBlock(buf: FloatArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i]
                        if (v > 5e-4f || v < -5e-4f) return false
                    }
                    return true
                }
                fun isSilentBlockShort(buf: ShortArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        if (v > 16 || v < -16) return false
                    }
                    return true
                }

                // Silence gate (port b980c22, report K12): session-based idle
                // never fires while an app sits paused holding its audio
                // session, so the pipeline used to process pure silence
                // indefinitely. After 20 s of digital silence (longer than
                // the longest reverb tail) the DSP chain and output track are
                // skipped; capture keeps running so the first non-silent
                // buffer resumes instantly and loses nothing. The gate counts
                // only true digital silence, and only under the existing
                // suspend-on-idle opt-in.
                var silenceGateSecs = 0.0
                var bufferGated = false
                var idleSuspended = false
                var externalRecordingPaused = false
                fun updateSilenceGate(silentBuffer: Boolean, bufferSecs: Double): Boolean {
                    silenceGateSecs = if (silentBuffer) silenceGateSecs + bufferSecs else 0.0
                    return silenceGateSecs >= 20.0
                }
                fun isDigitallySilentShort(buf: ShortArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        if (v > 1 || v < -1) return false
                    }
                    return true
                }
                fun isDigitallySilentFloat(buf: FloatArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i]
                        if (v > 1e-7f || v < -1e-7f) return false
                    }
                    return true
                }

                // Ensure full DSP preference sync at the settled sample rate finishes
                // before processing sample 0 so filters never run with uninitialized state.
                engine.awaitPendingSync()
                applySmoothVolume()

                val fadeTotalFrames = (sampleRate * STARTUP_FADE_IN_MS / 1000).coerceAtLeast(1)
                var fadePositionFrames = 0
                var consecutiveReadErrors = 0
                var consecutiveWriteErrors = 0

                while (captureGeneration.get() == runGeneration) {
                    if(recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("Recreating recorder without stopping thread...")

                        if (loopbackCapture) {
                            // Пересоздание = перезапуск UserService-захвата
                            // (policy перерегистрируется с тем же форматом)
                            pcmSource?.clear()
                            loopbackClient?.let { client ->
                                runCatching {
                                    client.stop()
                                    client.start()
                                }.onFailure {
                                    Timber.e(it, "[Loopback] capture restart failed")
                                    stopSelf()
                                    return@Thread
                                }
                            }
                            Timber.d("Loopback capture restarted")
                        } else {
                            // Suspend track, release recorder
                            recorder?.stop()
                            track.stop()
                            recorder?.release()

                            if (mediaProjection == null) {
                                Timber.e("Media projection handle is null, stopping service")
                                stopSelf()
                                return@Thread
                            }

                            // Recreate recorder with new AudioPlaybackRecordingConfiguration
                            recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
                            activeAudioRecord = recorder
                            Timber.d("Recorder recreated")
                        }
                    }

                    // Suspend core while idle
                    // Loopback: recorder живёт в shell-процессе — только пропускаем
                    // обработку (очередь PCM переполняется и дропает старые блоки)
                    if(!loopbackCapture && isProcessorIdle && suspendOnIdle)
                    {
                        if(recorder?.state == AudioRecord.STATE_INITIALIZED &&
                            recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            recorder?.stop()
                        if(track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED)
                            track.stop()
                        if (!idleSuspended) {
                            idleSuspended = true
                            releaseCaptureWakeLock()
                            Timber.i("Idle suspend: capture paused and WakeLock released while no audio sessions are active")
                        }

                        try {
                            Thread.sleep(50)
                        }
                        catch(e: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (idleSuspended) {
                        idleSuspended = false
                        if (!bufferGated) {
                            acquireCaptureWakeLockForGeneration(runGeneration)
                            Timber.i("Idle suspend: audio session resumed, WakeLock re-acquired")
                        }
                    }

                    // Resume recorder if suspended (capture keeps running even
                    // while the silence gate holds the output stopped)
                    if(!loopbackCapture &&
                        recorder?.recordingState == AudioRecord.RECORDSTATE_STOPPED) {
                        recorder?.startRecording()
                        tracer.onRecorderStarted()
                    }

                    // Чтение маленькими блоками (Low-latency) или полный буфер (Standard)
                    tracer.beginBlock()
                    if(encoding == AudioEncoding.PcmShort) {
                        val samples = if (loopbackCapture)
                            pcmSource!!.read(shortBuffer, 0, shortBuffer.size)
                        else
                            recorder!!.read(shortBuffer, 0, shortBuffer.size, AudioRecord.READ_BLOCKING)
                        if (samples < 0) {
                            if (loopbackCapture) {
                                Timber.i("[Loopback] PCM source closed ($samples); exiting capture loop")
                                break
                            }
                            if (hasExternalAudioRecording()) {
                                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    track.stop()
                                }
                                if (!externalRecordingPaused) {
                                    externalRecordingPaused = true
                                    releaseCaptureWakeLock()
                                    Timber.i("External recording active: paused output and released WakeLock")
                                }
                                fadePositionFrames = 0
                                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                                continue
                            }
                            consecutiveReadErrors++
                            Timber.w("AudioRecord.read(short) failed: $samples (streak=$consecutiveReadErrors)")
                            if (samples == AudioRecord.ERROR_DEAD_OBJECT || consecutiveReadErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                                schedulePipelineErrorRestart(runGeneration, "AudioRecord read error $samples")
                                break
                            }
                            try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                            continue
                        }
                        if (samples == 0) {
                            try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (externalRecordingPaused) {
                            externalRecordingPaused = false
                            if (!bufferGated && !idleSuspended) {
                                acquireCaptureWakeLockForGeneration(runGeneration)
                                Timber.i("External recording ended: WakeLock re-acquired")
                            }
                        }
                        val validSamples = AudioOutputGuard.alignEvenSampleCount(samples)
                        if (validSamples > 0) {
                            tracer.onRead(recorder, shortBuffer, validSamples)
                            if (isSilentBlockShort(shortBuffer, validSamples)) {
                                if (consecutiveSilentBlocks == 0)
                                    gapStartAt = android.os.SystemClock.elapsedRealtime()
                                consecutiveSilentBlocks++
                                if (consecutiveSilentBlocks >= 5)
                                    notifyCaptureGap(true)
                            }
                            else {
                                if (consecutiveSilentBlocks >= 5)
                                    Timber.i("[SPL] audio onset after ${android.os.SystemClock.elapsedRealtime() - gapStartAt}ms silence")
                                consecutiveSilentBlocks = 0
                                notifyCaptureGap(false)
                            }
                            // Silence gate (port b980c22, report K12): 20 s of
                            // digital silence (suspend-on-idle opt-in only)
                            // stops the output track and skips the DSP chain;
                            // capture keeps running, so the first non-silent
                            // block below resumes playback without losing it.
                            val bufferSecs = validSamples / 2.0 / sampleRate
                            if (updateSilenceGate(suspendOnIdle && isDigitallySilentShort(shortBuffer, validSamples), bufferSecs)) {
                                if (!bufferGated) {
                                    bufferGated = true
                                    if (track.playState != AudioTrack.PLAYSTATE_STOPPED)
                                        track.stop()
                                    releaseCaptureWakeLock()
                                    Timber.i("Silence gate: DSP chain, output, and WakeLock stopped after 20 s of digital silence")
                                }
                                continue
                            }
                            if (bufferGated) {
                                bufferGated = false
                                acquireCaptureWakeLockForGeneration(runGeneration)
                                Timber.i("Silence gate: audio resumed, output and WakeLock restarted instantly")
                            }
                            // Resume track if suspended (with ~100ms pre-fill headroom)
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                fadePositionFrames = 0
                                prefillTrackSilence(
                                    track,
                                    outputFormat.encoding,
                                    prefillFrames,
                                    prefillShortChunk,
                                    prefillFloatChunk,
                                    prefillPackedChunk,
                                )
                                track.play()
                                tracer.onTrackStarted()
                            }
                            // Process only the actually read stereo samples (never stale buffer tails)
                            val workStartNs = if (performanceHintSession != null) System.nanoTime() else 0L
                            val nonFiniteCount = engine.processInt16(shortBuffer, shortBuffer, 0, validSamples)
                            if (nonFiniteCount > 0) {
                                Timber.e("DSP (PCM16) produced $nonFiniteCount non-finite sample(s); muting block and resetting engine")
                                shortBuffer.fill(0, 0, validSamples)
                                fadePositionFrames = 0
                                if (dspBlowupRecoveryCount < MAX_DSP_BLOWUP_RECOVERIES) {
                                    dspBlowupRecoveryCount++
                                    engine.resetForPipelineStart(sampleRate.toFloat(), readFrames)
                                    engine.awaitPendingSync()
                                    applySmoothVolume()
                                }
                            } else if (dspBlowupRecoveryCount > 0 && !isSilentBlockShort(shortBuffer, validSamples)) {
                                dspBlowupRecoveryCount = 0
                            }
                            fadePositionFrames = AudioOutputGuard.applyFadeInShort(
                                shortBuffer,
                                validSamples,
                                fadePositionFrames,
                                fadeTotalFrames,
                            )
                            tracer.onProcessed()
                            if (performanceHintSession != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                val workDurNs = (System.nanoTime() - workStartNs).coerceAtLeast(1L)
                                try {
                                    performanceHintSession.reportActualWorkDuration(workDurNs)
                                } catch (_: Throwable) {
                                }
                            }
                            val written = writeShortOutput(
                                track,
                                outputFormat.encoding,
                                shortBuffer,
                                validSamples,
                                floatOutBuffer,
                                packedOutputBuffer,
                            )
                            if (written < 0) {
                                consecutiveWriteErrors++
                                Timber.w("AudioTrack.write(short) failed: $written (streak=$consecutiveWriteErrors)")
                                if (written == AudioTrack.ERROR_DEAD_OBJECT || consecutiveWriteErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                                    schedulePipelineErrorRestart(runGeneration, "AudioTrack write error $written")
                                    break
                                }
                                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                                continue
                            }
                            consecutiveWriteErrors = 0
                            ioErrorRestartCount = 0
                            tracer.onWritten(track, shortBuffer, written)
                            if (voiceIsolationBuffer.onBlock(track, engine.isVoiceIsolationActive(), engine.voiceIsolationHopMs(), allowResize = !loopbackCapture))
                                Timber.d("${engine.voiceIsolationStats()} buffer=${voiceIsolationBuffer.status}")
                        }
                    }
                    else {
                        val samples = if (loopbackCapture)
                            throw IllegalStateException("Float encoding is not available in loopback mode")
                        else
                            recorder!!.read(floatBuffer, 0, floatBuffer.size, AudioRecord.READ_BLOCKING)
                        if (samples < 0) {
                            if (hasExternalAudioRecording()) {
                                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    track.stop()
                                }
                                if (!externalRecordingPaused) {
                                    externalRecordingPaused = true
                                    releaseCaptureWakeLock()
                                    Timber.i("External recording active: paused output and released WakeLock")
                                }
                                fadePositionFrames = 0
                                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                                continue
                            }
                            consecutiveReadErrors++
                            Timber.w("AudioRecord.read(float) failed: $samples (streak=$consecutiveReadErrors)")
                            if (samples == AudioRecord.ERROR_DEAD_OBJECT || consecutiveReadErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                                schedulePipelineErrorRestart(runGeneration, "AudioRecord read error $samples")
                                break
                            }
                            try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                            continue
                        }
                        if (samples == 0) {
                            try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (externalRecordingPaused) {
                            externalRecordingPaused = false
                            if (!bufferGated && !idleSuspended) {
                                acquireCaptureWakeLockForGeneration(runGeneration)
                                Timber.i("External recording ended: WakeLock re-acquired")
                            }
                        }
                        val validSamples = AudioOutputGuard.alignEvenSampleCount(samples)
                        if (validSamples > 0) {
                            tracer.onRead(recorder, floatBuffer, validSamples)
                            if (isSilentBlock(floatBuffer, validSamples)) {
                                if (consecutiveSilentBlocks == 0)
                                    gapStartAt = android.os.SystemClock.elapsedRealtime()
                                consecutiveSilentBlocks++
                                if (consecutiveSilentBlocks >= 5)
                                    notifyCaptureGap(true)
                            }
                            else {
                                if (consecutiveSilentBlocks >= 5)
                                    Timber.i("[SPL] audio onset after ${android.os.SystemClock.elapsedRealtime() - gapStartAt}ms silence")
                                consecutiveSilentBlocks = 0
                                notifyCaptureGap(false)
                            }
                            // Silence gate (port b980c22, report K12): 20 s of
                            // digital silence (suspend-on-idle opt-in only)
                            // stops the output track and skips the DSP chain;
                            // capture keeps running, so the first non-silent
                            // block below resumes playback without losing it.
                            val bufferSecs = validSamples / 2.0 / sampleRate
                            if (updateSilenceGate(suspendOnIdle && isDigitallySilentFloat(floatBuffer, validSamples), bufferSecs)) {
                                if (!bufferGated) {
                                    bufferGated = true
                                    if (track.playState != AudioTrack.PLAYSTATE_STOPPED)
                                        track.stop()
                                    releaseCaptureWakeLock()
                                    Timber.i("Silence gate: DSP chain, output, and WakeLock stopped after 20 s of digital silence")
                                }
                                continue
                            }
                            if (bufferGated) {
                                bufferGated = false
                                acquireCaptureWakeLockForGeneration(runGeneration)
                                Timber.i("Silence gate: audio resumed, output and WakeLock restarted instantly")
                            }
                            // Resume track if suspended (with ~100ms pre-fill headroom)
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                fadePositionFrames = 0
                                prefillTrackSilence(
                                    track,
                                    outputFormat.encoding,
                                    prefillFrames,
                                    prefillShortChunk,
                                    prefillFloatChunk,
                                    prefillPackedChunk,
                                )
                                track.play()
                                tracer.onTrackStarted()
                            }
                            // Process only the actually read stereo samples (never stale buffer tails)
                            val workStartNs = if (performanceHintSession != null) System.nanoTime() else 0L
                            engine.processFloat(floatBuffer, floatBuffer, 0, validSamples)
                            val nonFiniteCount = AudioOutputGuard.sanitizeFloatBlock(floatBuffer, validSamples)
                            if (nonFiniteCount > 0) {
                                Timber.e("DSP produced $nonFiniteCount non-finite sample(s); muting block and resetting engine")
                                floatBuffer.fill(0f, 0, validSamples)
                                fadePositionFrames = 0
                                if (dspBlowupRecoveryCount < MAX_DSP_BLOWUP_RECOVERIES) {
                                    dspBlowupRecoveryCount++
                                    engine.resetForPipelineStart(sampleRate.toFloat(), readFrames)
                                    engine.awaitPendingSync()
                                    applySmoothVolume()
                                }
                            } else if (dspBlowupRecoveryCount > 0 && !isSilentBlock(floatBuffer, validSamples)) {
                                dspBlowupRecoveryCount = 0
                            }
                            fadePositionFrames = AudioOutputGuard.applyFadeInFloat(
                                floatBuffer,
                                validSamples,
                                fadePositionFrames,
                                fadeTotalFrames,
                            )
                            tracer.onProcessed()
                            if (performanceHintSession != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                val workDurNs = (System.nanoTime() - workStartNs).coerceAtLeast(1L)
                                try {
                                    performanceHintSession.reportActualWorkDuration(workDurNs)
                                } catch (_: Throwable) {
                                }
                            }
                            val written = writeFloatOutput(
                                track,
                                outputFormat.encoding,
                                floatBuffer,
                                validSamples,
                                shortOutBuffer,
                                packedOutputBuffer,
                            )
                            if (written < 0) {
                                consecutiveWriteErrors++
                                Timber.w("AudioTrack.write(float) failed: $written (streak=$consecutiveWriteErrors)")
                                if (written == AudioTrack.ERROR_DEAD_OBJECT || consecutiveWriteErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                                    schedulePipelineErrorRestart(runGeneration, "AudioTrack write error $written")
                                    break
                                }
                                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                                continue
                            }
                            consecutiveWriteErrors = 0
                            ioErrorRestartCount = 0
                            tracer.onWritten(track, floatBuffer, written)
                            if (voiceIsolationBuffer.onBlock(track, engine.isVoiceIsolationActive(), engine.voiceIsolationHopMs(), allowResize = !loopbackCapture))
                                Timber.d("${engine.voiceIsolationStats()} buffer=${voiceIsolationBuffer.status}")
                        }
                    }
                }
                tracer.logLoopStop()
            } catch (e: IOException) {
                Timber.w(e)
                // ignore
            } catch (e: Exception) {
                if (captureGeneration.get() != runGeneration || isServiceDisposing) {
                    // Ожидаемая остановка: ресурсы снимал stopRecording() (BUG-02).
                    // Не считаем ошибкой — иначе каждый restart убивал бы сервис.
                    Timber.d("Capture thread interrupted during planned shutdown: ${e.message}")
                } else {
                    Timber.e("Exception in recorderThread raised")
                    Timber.e(e)
                    stopSelf()
                }
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { performanceHintSession?.close() }
                }
                // Clean up recorder and track — только ресурсы этого поколения (BUG-02)
                if(!loopbackCapture && recorder?.state != AudioRecord.STATE_UNINITIALIZED) {
                    runCatching { recorder?.stop() }
                }
                if(track.state != AudioTrack.STATE_UNINITIALIZED) {
                    runCatching { track.stop() }
                }

                runCatching { recorder?.release() }
                runCatching { track.release() }
                if (activeAudioRecord === recorder) activeAudioRecord = null
                if (activeAudioTrack === track) activeAudioTrack = null
                ownLoopbackClient?.stop()
                if (captureGeneration.get() == runGeneration) {
                    releaseCaptureWakeLock()
                }
            }
        }
        acquireCaptureWakeLock()
        synchronized(captureLock) {
            recorderThread = captureThread
            captureThread.start()
        }
    }

    /**
     * 2-thread decoupled zero-copy pipeline for MediaProjection PCM_FLOAT capture:
     * - [captureInputThread] drains AudioRecord in small 512/1024-frame DirectByteBuffer chunks
     *   into an off-heap [DirectAudioRingBuffer] without ever waiting on DSP or AudioTrack.write(),
     *   preventing r_submix FIFO overruns under Bluetooth backpressure or app-switch load.
     * - [recorderThread] pops steady [readFrames] blocks from the ring buffer, runs zero-copy
     *   native [JamesDspLocalEngine.processFloatDirect] directly on the off-heap buffer, and
     *   writes directly to AudioTrack (0 Java-heap float array copies / 0 JNI heap pinning).
     */
    private fun startDecoupledDirectFloatPipeline(
        initialRecorder: AudioRecord,
        track: AudioTrack,
        outputFormat: AudioFormat,
        encodingFormat: Int,
        sampleRate: Int,
        bufferSizeBytes: Int,
        readFrames: Int,
        recordFrameSizeBytes: Int,
        runGeneration: Long,
        tracer: LatencyTracer,
        voiceIsolationBuffer: PlaybackBufferAdapter,
    ) {
        val readSamples = readFrames * 2
        val workBytes = readFrames * recordFrameSizeBytes
        val captureChunkFrames = if (sampleRate >= 88_200) 1024 else 512
        val captureChunkBytes = captureChunkFrames * recordFrameSizeBytes

        // >= 600 ms power-of-two off-heap ring buffer with ~120 ms priming cushion
        val ringCapacityFrames = nextPowerOfTwo((sampleRate * 3) / 5).coerceAtLeast(16_384)
        val ringCushionFrames = minOf((sampleRate * 3) / 25, ringCapacityFrames / 4)
        val ringBuffer = DirectAudioRingBuffer(ringCapacityFrames, recordFrameSizeBytes, ringCushionFrames)
        activeRingBuffer = ringBuffer

        Timber.i(
            "Starting 2-thread direct float pipeline: captureChunk=$captureChunkFrames, " +
                "dspBlock=$readFrames, ringCapacity=$ringCapacityFrames (${ringCapacityFrames * 1000 / sampleRate}ms), " +
                "ringCushion=$ringCushionFrames (${ringCushionFrames * 1000 / sampleRate}ms)"
        )

        val captureTid = AtomicInteger(-1)
        val captureTidReady = CountDownLatch(1)
        val externalRecordingPausedFlag = AtomicBoolean(false)
        val trackResetRequested = AtomicBoolean(false)

        val inputThread = Thread({
            var recorder: AudioRecord? = initialRecorder
            try {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (ex: Exception) {
                    Timber.w("CaptureThread: failed to set URGENT_AUDIO priority: ${ex.message}")
                }
                captureTid.set(Process.myTid())
                captureTidReady.countDown()

                val captureDirectBuf = ByteBuffer
                    .allocateDirect(captureChunkBytes)
                    .order(ByteOrder.nativeOrder())
                var consecutiveReadErrors = 0

                while (captureGeneration.get() == runGeneration) {
                    if (recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("CaptureThread: recreating AudioRecord without stopping pipeline...")
                        runCatching { recorder?.stop() }
                        runCatching { recorder?.release() }
                        recorder = null
                        trackResetRequested.set(true)
                        ringBuffer.clear()

                        if (mediaProjection == null) {
                            Timber.e("Media projection handle is null, stopping service")
                            stopSelf()
                            break
                        }
                        recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
                        activeAudioRecord = recorder
                        Timber.d("CaptureThread: AudioRecord recreated")
                    }

                    if (isProcessorIdle && suspendOnIdle) {
                        val idleRec = recorder
                        if (idleRec != null &&
                            idleRec.state == AudioRecord.STATE_INITIALIZED &&
                            idleRec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        ) {
                            runCatching { idleRec.stop() }
                        }
                        ringBuffer.clear()
                        try {
                            Thread.sleep(50)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    val activeRec = recorder ?: break
                    if (activeRec.recordingState == AudioRecord.RECORDSTATE_STOPPED) {
                        activeRec.startRecording()
                        tracer.onRecorderStarted()
                    }

                    captureDirectBuf.clear()
                    val bytesRead = activeRec.read(
                        captureDirectBuf,
                        captureChunkBytes,
                        AudioRecord.READ_BLOCKING,
                    )
                    if (bytesRead < 0) {
                        if (hasExternalAudioRecording()) {
                            externalRecordingPausedFlag.set(true)
                            ringBuffer.clear()
                            try {
                                Thread.sleep(200)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        consecutiveReadErrors++
                        Timber.w("AudioRecord.read(direct) failed: $bytesRead (streak=$consecutiveReadErrors)")
                        if (bytesRead == AudioRecord.ERROR_DEAD_OBJECT || consecutiveReadErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                            schedulePipelineErrorRestart(runGeneration, "AudioRecord read error $bytesRead")
                            break
                        }
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (bytesRead == 0) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    consecutiveReadErrors = 0
                    externalRecordingPausedFlag.set(false)
                    if (ringBuffer.write(captureDirectBuf, bytesRead) < 0) {
                        break
                    }
                }
            } catch (e: IOException) {
                Timber.w(e)
            } catch (e: Exception) {
                if (captureGeneration.get() != runGeneration || isServiceDisposing) {
                    Timber.d("CaptureThread interrupted during planned shutdown: ${e.message}")
                } else {
                    Timber.e(e, "Exception in captureInputThread raised")
                    stopSelf()
                }
            } finally {
                captureTidReady.countDown()
                ringBuffer.close()
                if (recorder?.state != AudioRecord.STATE_UNINITIALIZED) {
                    runCatching { recorder?.stop() }
                }
                runCatching { recorder?.release() }
                if (activeAudioRecord === recorder) activeAudioRecord = null
                synchronized(captureLock) {
                    if (captureInputThread === Thread.currentThread()) {
                        captureInputThread = null
                    }
                }
            }
        }, "JamesDSP-Capture")

        val dspThread = Thread({
            var performanceHintSession: PerformanceHintManager.Session? = null
            try {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (ex: Exception) {
                    Timber.w("DspThread: failed to set URGENT_AUDIO priority: ${ex.message}")
                }
                runCatching { captureTidReady.await(200L, TimeUnit.MILLISECONDS) }
                val cTid = captureTid.get()
                val selfTid = Process.myTid()
                val adpfTids = if (cTid > 0 && cTid != selfTid) intArrayOf(cTid, selfTid) else intArrayOf(selfTid)
                val adpfTargetWorkNanos = (readFrames * 500_000_000L / sampleRate)
                    .coerceIn(5_000_000L, 40_000_000L)
                performanceHintSession =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        runCatching {
                            getSystemService(PerformanceHintManager::class.java)
                                ?.createHintSession(adpfTids, adpfTargetWorkNanos)
                        }.onFailure {
                            Timber.w(it, "Failed to create ADPF PerformanceHintSession")
                        }.getOrNull()
                    } else {
                        null
                    }
                if (performanceHintSession != null) {
                    Timber.i("ADPF PerformanceHintSession active (tids=${adpfTids.joinToString()}, target=${adpfTargetWorkNanos / 1_000_000L}ms)")
                }

                ServiceNotificationHelper.pushServiceNotification(
                    applicationContext,
                    notificationSessions,
                )

                val workDirectBuf = ByteBuffer
                    .allocateDirect(workBytes)
                    .order(ByteOrder.nativeOrder())
                val workFloatView = workDirectBuf.asFloatBuffer()
                val voiceIsoScratch = FloatArray(readSamples)
                val shortOutBuffer = ShortArray(readSamples)
                val packedOutputBuffer = ByteBuffer
                    .allocateDirect(readSamples * Int.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())

                val prefillFrames = minOf(
                    (sampleRate * 3) / 20,
                    (track.bufferSizeInFrames / 2).coerceAtLeast(0),
                )
                val prefillShortChunk = ShortArray(PREFILL_CHUNK_FRAMES * 2)
                val prefillFloatChunk = FloatArray(PREFILL_CHUNK_FRAMES * 2)
                val prefillPackedChunk = ByteBuffer
                    .allocateDirect(PREFILL_CHUNK_FRAMES * 2 * Int.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())

                var consecutiveSilentBlocks = 0
                var gapStartAt = 0L
                var captureGapNotified = false
                fun notifyCaptureGap(active: Boolean) {
                    if (captureGapNotified == active) return
                    captureGapNotified = active
                    applicationScope.launch {
                        sessionManager?.onCaptureSilenceChanged(active)
                    }
                }

                fun isSilentDirectFloat(buf: FloatBuffer, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf.get(i)
                        if (v > 5e-4f || v < -5e-4f) return false
                    }
                    return true
                }
                fun isDigitallySilentDirectFloat(buf: FloatBuffer, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf.get(i)
                        if (v > 1e-7f || v < -1e-7f) return false
                    }
                    return true
                }

                var silenceGateSecs = 0.0
                var bufferGated = false
                var idleSuspended = false
                var externalRecordingPaused = false
                fun updateSilenceGate(silentBuffer: Boolean, bufferSecs: Double): Boolean {
                    silenceGateSecs = if (silentBuffer) silenceGateSecs + bufferSecs else 0.0
                    return silenceGateSecs >= 20.0
                }

                engine.awaitPendingSync()
                applySmoothVolume()

                val fadeTotalFrames = (sampleRate * STARTUP_FADE_IN_MS / 1000).coerceAtLeast(1)
                var fadePositionFrames = 0
                var consecutiveWriteErrors = 0

                while (captureGeneration.get() == runGeneration) {
                    if (isProcessorIdle && suspendOnIdle) {
                        if (track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED
                        ) {
                            track.stop()
                        }
                        if (!idleSuspended) {
                            idleSuspended = true
                            releaseCaptureWakeLock()
                            Timber.i("Idle suspend: playback paused and WakeLock released while no audio sessions are active")
                        }
                        try {
                            Thread.sleep(50)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (idleSuspended) {
                        idleSuspended = false
                        if (!bufferGated && !externalRecordingPaused) {
                            acquireCaptureWakeLockForGeneration(runGeneration)
                            Timber.i("Idle suspend: audio session resumed, WakeLock re-acquired")
                        }
                    }

                    if (externalRecordingPausedFlag.get()) {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.stop()
                        }
                        if (!externalRecordingPaused) {
                            externalRecordingPaused = true
                            releaseCaptureWakeLock()
                            Timber.i("External recording active: paused output and released WakeLock")
                        }
                        fadePositionFrames = 0
                        try {
                            Thread.sleep(100)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (externalRecordingPaused) {
                        externalRecordingPaused = false
                        if (!bufferGated && !idleSuspended) {
                            acquireCaptureWakeLockForGeneration(runGeneration)
                            Timber.i("External recording ended: WakeLock re-acquired")
                        }
                    }

                    if (trackResetRequested.getAndSet(false)) {
                        if (track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED
                        ) {
                            runCatching { track.stop() }
                        }
                        fadePositionFrames = 0
                    }

                    val bytesPopped = ringBuffer.readBlocking(workDirectBuf, workBytes, 200L)
                    if (bytesPopped < 0) break
                    if (bytesPopped == 0) continue

                    val validSamples = AudioOutputGuard.alignEvenSampleCount(bytesPopped / Float.SIZE_BYTES)
                    if (validSamples <= 0) continue
                    val validFrames = validSamples / 2
                    val validBytes = validSamples * Float.SIZE_BYTES

                    tracer.beginBlock()
                    if (isSilentDirectFloat(workFloatView, validSamples)) {
                        if (consecutiveSilentBlocks == 0) {
                            gapStartAt = SystemClock.elapsedRealtime()
                        }
                        consecutiveSilentBlocks++
                        if (consecutiveSilentBlocks >= 5) {
                            notifyCaptureGap(true)
                        }
                    } else {
                        if (consecutiveSilentBlocks >= 5) {
                            Timber.i("[SPL] audio onset after ${SystemClock.elapsedRealtime() - gapStartAt}ms silence")
                        }
                        consecutiveSilentBlocks = 0
                        notifyCaptureGap(false)
                    }

                    val bufferSecs = validFrames.toDouble() / sampleRate.toDouble()
                    if (updateSilenceGate(suspendOnIdle && isDigitallySilentDirectFloat(workFloatView, validSamples), bufferSecs)) {
                        if (!bufferGated) {
                            bufferGated = true
                            if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                                track.stop()
                            }
                            releaseCaptureWakeLock()
                            Timber.i("Silence gate: DSP chain, output, and WakeLock stopped after 20 s of digital silence")
                        }
                        continue
                    }
                    if (bufferGated) {
                        bufferGated = false
                        acquireCaptureWakeLockForGeneration(runGeneration)
                        Timber.i("Silence gate: audio resumed, output and WakeLock restarted instantly")
                    }

                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        fadePositionFrames = 0
                        prefillTrackSilence(
                            track,
                            outputFormat.encoding,
                            prefillFrames,
                            prefillShortChunk,
                            prefillFloatChunk,
                            prefillPackedChunk,
                        )
                        track.play()
                        tracer.onTrackStarted()
                    }

                    val workStartNs = if (performanceHintSession != null) System.nanoTime() else 0L
                    val nonFiniteCount = engine.processFloatDirect(workDirectBuf, 0, validFrames)
                    if (nonFiniteCount > 0) {
                        Timber.e("DSP (direct) produced $nonFiniteCount non-finite sample(s); muting block and resetting engine")
                        for (i in 0 until validSamples) {
                            workFloatView.put(i, 0f)
                        }
                        fadePositionFrames = 0
                        if (dspBlowupRecoveryCount < MAX_DSP_BLOWUP_RECOVERIES) {
                            dspBlowupRecoveryCount++
                            engine.resetForPipelineStart(sampleRate.toFloat(), readFrames)
                            engine.awaitPendingSync()
                            applySmoothVolume()
                        }
                    } else {
                        if (dspBlowupRecoveryCount > 0 && !isSilentDirectFloat(workFloatView, validSamples)) {
                            dspBlowupRecoveryCount = 0
                        }
                        if (engine.isVoiceIsolationActive()) {
                            workFloatView.position(0)
                            workFloatView.get(voiceIsoScratch, 0, validSamples)
                            engine.processVoiceIsolationFloat(voiceIsoScratch, 0, validSamples)
                            workFloatView.position(0)
                            workFloatView.put(voiceIsoScratch, 0, validSamples)
                        }
                    }

                    fadePositionFrames = AudioOutputGuard.applyFadeInFloatBuffer(
                        workFloatView,
                        validSamples,
                        fadePositionFrames,
                        fadeTotalFrames,
                    )
                    tracer.onProcessed()
                    if (performanceHintSession != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val workDurNs = (System.nanoTime() - workStartNs).coerceAtLeast(1L)
                        try {
                            performanceHintSession.reportActualWorkDuration(workDurNs)
                        } catch (_: Throwable) {
                        }
                    }

                    val written = writeDirectFloatOutput(
                        track,
                        outputFormat.encoding,
                        workDirectBuf,
                        workFloatView,
                        validSamples,
                        validBytes,
                        shortOutBuffer,
                        packedOutputBuffer,
                    )
                    if (written < 0) {
                        consecutiveWriteErrors++
                        Timber.w("AudioTrack.write(direct) failed: $written (streak=$consecutiveWriteErrors)")
                        if (written == AudioTrack.ERROR_DEAD_OBJECT || consecutiveWriteErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                            schedulePipelineErrorRestart(runGeneration, "AudioTrack write error $written")
                            break
                        }
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    consecutiveWriteErrors = 0
                    ioErrorRestartCount = 0
                    if (voiceIsolationBuffer.onBlock(track, engine.isVoiceIsolationActive(), engine.voiceIsolationHopMs(), allowResize = true)) {
                        Timber.d("${engine.voiceIsolationStats()} buffer=${voiceIsolationBuffer.status}")
                    }
                }
                tracer.logLoopStop()
            } catch (e: IOException) {
                Timber.w(e)
            } catch (e: Exception) {
                if (captureGeneration.get() != runGeneration || isServiceDisposing) {
                    Timber.d("DspThread interrupted during planned shutdown: ${e.message}")
                } else {
                    Timber.e(e, "Exception in decoupled dspThread raised")
                    stopSelf()
                }
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { performanceHintSession?.close() }
                }
                ringBuffer.close()
                if (captureGeneration.get() == runGeneration) {
                    runCatching { activeAudioRecord?.stop() }
                }
                if (track.state != AudioTrack.STATE_UNINITIALIZED) {
                    runCatching { track.stop() }
                }
                runCatching { track.release() }
                if (activeAudioTrack === track) activeAudioTrack = null
                if (activeRingBuffer === ringBuffer) activeRingBuffer = null
                if (captureGeneration.get() == runGeneration) {
                    releaseCaptureWakeLock()
                }
                synchronized(captureLock) {
                    if (recorderThread === Thread.currentThread()) {
                        recorderThread = null
                    }
                }
            }
        }, "JamesDSP-Process")

        acquireCaptureWakeLock()
        synchronized(captureLock) {
            captureInputThread = inputThread
            recorderThread = dspThread
            inputThread.start()
            dspThread.start()
        }
    }

    private fun nextPowerOfTwo(minimum: Int): Int {
        var candidate = 1
        while (candidate < minimum && candidate < (1 shl 30)) {
            candidate = candidate shl 1
        }
        return candidate
    }

    // Terminate recording thread. Детерминированная остановка (BUG-02):
    // сначала снимаем блокировки ввода-вывода (recorder/track/PCM source),
    // затем дожидаемся завершения потока. Возвращает false, если поток не
    // завершился за timeout — вызывающий код обязан НЕ сбрасывать флаги и
    // НЕ запускать новый поток, пока старый жив.
    fun stopRecording(): Boolean {
        val dspThread: Thread?
        val inputThread: Thread?
        synchronized(captureLock) {
            dspThread = recorderThread
            inputThread = captureInputThread
            if (dspThread == null && inputThread == null) {
                releaseCaptureWakeLock()
                return true
            }
            recorderThread = null
            captureInputThread = null
        }
        isProcessorDisposing = true
        captureGeneration.incrementAndGet()
        releaseCaptureWakeLock()

        // read()/write()/Future.get() непрерываемы: interrupt() из них не выводит.
        // Остановка источников разблокирует поток, и он увидит смену generation.
        runCatching { activeAudioRecord?.stop() }
        activeRingBuffer?.close()
        activeAudioTrack?.let {
            runCatching { if (it.state != AudioTrack.STATE_UNINITIALIZED) it.stop() }
        }
        loopbackClient?.pcmSource?.close()

        inputThread?.interrupt()
        dspThread?.interrupt()

        val deadline = SystemClock.elapsedRealtime() + 500L
        fun joinRemaining(t: Thread?) {
            if (t == null || !t.isAlive) return
            val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            t.join(left)
        }
        joinRemaining(inputThread)
        joinRemaining(dspThread)

        val dspAlive = dspThread?.isAlive == true
        val inputAlive = inputThread?.isAlive == true
        if (dspAlive || inputAlive) {
            Timber.e("stopRecording: audio thread(s) did not terminate within 500 ms (dspAlive=$dspAlive, inputAlive=$inputAlive)")
            synchronized(captureLock) {
                if (dspAlive && recorderThread == null) recorderThread = dspThread
                if (inputAlive && captureInputThread == null) captureInputThread = inputThread
            }
            return false
        }
        return true
    }

    // Hard restart recording thread
    fun restartRecording() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("restartRecording: service or processor already disposing")
            return
        }

        if (!stopRecording()) {
            // Старый поток жив: не сбрасываем флаги и не стартуем новый —
            // иначе два capture loop работают параллельно (BUG-02)
            Timber.e("restartRecording: previous capture thread did not stop; aborting restart")
            return
        }
        isProcessorDisposing = false
        recreateRecorderRequested = false

        // Сессии НЕ очищаем: mute-эффекты живут в сессиях плееров и не зависят
        // от нашего recorder. Очистка снимала mute с играющих приложений на всё
        // время рестарта (~0.5-0.8с) — при агрессивном автопреампе это SPL-удар

        startRecording()
    }

    private fun applySmoothVolume() {
        // Direct Mode: no AudioTrack, apply via DynamicsProcessing input gain
        if (processingMode == ProcessingMode.DIRECT) {
            AndroidEq.setSmoothVolumeDb(smoothVolumeDb)
            return
        }
        // Capture modes: apply smooth volume inside the native float chain (before final clamping/quantization)
        // and keep AudioTrack volume at unity so boosted signals are scaled cleanly pre-clipping.
        val effectiveDb = if (smoothVolumeEnabled) smoothVolumeDb else 0.0
        engine.setSmoothVolumeDb(effectiveDb)
        val track = activeAudioTrack ?: return
        try {
            track.setVolume(1.0f)
        } catch (e: Exception) {
            Timber.w(e, "Failed to keep track volume at unity for float smooth volume")
        }
    }

    private fun restartForSampleRateChange(sampleRate: Int) {
        if (!isRunning || engine.sampleRate.toInt() == sampleRate) return

        Timber.i(
            "Output sample rate changed from ${engine.sampleRate.toInt()}Hz to ${sampleRate}Hz"
        )
        restartRecording()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerPreferredMixerAttributesListener() {
        preferredMixerAttributesListener =
            AudioManager.OnPreferredMixerAttributesChangedListener {
                    _: AudioAttributes,
                    _: AudioDeviceInfo,
                    _: AudioMixerAttributes? ->
                restartForSampleRateChange(determineSamplingRate())
            }
        audioManager.addOnPreferredMixerAttributesChangedListener(
            mainExecutor,
            preferredMixerAttributesListener!!,
        )
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterPreferredMixerAttributesListener() {
        preferredMixerAttributesListener?.let {
            audioManager.removeOnPreferredMixerAttributesChangedListener(it)
        }
        preferredMixerAttributesListener = null
    }

    private fun buildMediaAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            // Наш выходной трек неперехвачаем: в loopback-режиме иначе он
            // попадает в собственный capture (петля → тишина на устройстве)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()
    }

    private fun shouldCaptureForDevice(device: RoutingObserver.Device?): Boolean {
        val allowed = activeProfileManager.shouldBeActiveForDevice(device)
        Timber.d(
            "ActiveProfile check: device=${device?.id} (${device?.name}), " +
                "filterEnabled=${activeProfileManager.isFilterEnabled()}, allowed=$allowed"
        )
        return allowed
    }

    private fun updateForegroundServiceType(fgsType: Int, notification: Notification): Boolean {
        return try {
            startForeground(Notifications.ID_SERVICE_STATUS, notification, fgsType)
            isForegroundStarted = true
            currentFgsType = fgsType
            true
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to update foreground service type to $fgsType")
            notificationManager.notify(Notifications.ID_SERVICE_STATUS, notification)
            false
        }
    }

    private fun acquireMediaProjection(projectionData: Intent): Boolean {
        val activeNotification = ServiceNotificationHelper.createServiceNotification(this, notificationSessions)
        if (!updateForegroundServiceType(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, activeNotification)) {
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            return false
        }

        val projection = try {
            mediaProjectionManager.getMediaProjection(Activity.RESULT_OK, projectionData)
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to acquire media projection")
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            null
        }

        if (projection == null) {
            mediaProjectionStartIntent = null
            mediaProjection = null
            return false
        }

        mediaProjectionStartIntent = projectionData
        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)
        return true
    }

    private fun releaseMediaProjectionForStandby() {
        val existingProjection = mediaProjection
        if (existingProjection == null && mediaProjectionStartIntent == null) {
            return
        }
        Timber.i("Releasing MediaProjection for profile standby (clears capture indicator)")
        isReleasingProjection = true
        try {
            existingProjection?.unregisterCallback(projectionCallback)
            existingProjection?.stop()
        } catch (ex: Exception) {
            Timber.w(ex, "Error while stopping MediaProjection for standby")
        } finally {
            mediaProjection = null
            mediaProjectionStartIntent = null
            isReleasingProjection = false
        }
        sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
    }

    private fun isAppInForeground(): Boolean {
        if (preferencesVar.get<Boolean>(R.string.key_is_activity_active)) {
            return true
        }
        val processInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(processInfo)
        return processInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun requestMediaProjectionForResume(device: RoutingObserver.Device?) {
        if (isServiceDisposing || !isServiceStarted) return

        val now = SystemClock.elapsedRealtime()
        if (projectionRequestInFlight && (now - projectionRequestStartedAtMs) < PROJECTION_REQUEST_TIMEOUT_MS) {
            Timber.d("MediaProjection resume request already in flight")
            return
        }
        val deviceId = device?.id
        if (deviceId != null && deviceId == projectionDeniedForDeviceId) {
            Timber.d("Skipping automatic MediaProjection re-prompt for '$deviceId' after user cancellation")
            return
        }

        val keyguardLocked = getSystemService<KeyguardManager>()?.isKeyguardLocked == true
        if (keyguardLocked) {
            Timber.i("Keyguard is locked; deferring MediaProjection resume until unlock")
            ServiceNotificationHelper.pushPermissionPromptNotification(this)
            return
        }

        val canLaunchLauncher = Settings.canDrawOverlays(this) || isAppInForeground()
        if (!canLaunchLauncher) {
            Timber.i("App is in background without overlay permission; posting tap-to-resume notification")
            ServiceNotificationHelper.pushPermissionPromptNotification(this)
            return
        }

        projectionRequestInFlight = true
        projectionRequestStartedAtMs = now
        Timber.i("Launching EngineLauncherActivity to acquire MediaProjection for '${device?.name}'")
        try {
            startActivity(
                Intent(this, EngineLauncherActivity::class.java).apply {
                    putExtra(EngineLauncherActivity.EXTRA_FORCE_CAPTURE_REQUEST, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                }
            )
        } catch (ex: Exception) {
            projectionRequestInFlight = false
            Timber.w(ex, "Failed to launch EngineLauncherActivity; falling back to notification")
            ServiceNotificationHelper.pushPermissionPromptNotification(this)
        }
    }

    private fun hasExternalAudioRecording(): Boolean {
        return runCatching {
            val ownSessionId = activeAudioRecord?.audioSessionId ?: -1
            audioManager.activeRecordingConfigurations.any { cfg ->
                cfg.clientAudioSessionId != ownSessionId &&
                    cfg.clientAudioSource != AUDIO_SOURCE_REMOTE_SUBMIX
            }
        }.getOrDefault(false)
    }

    private fun schedulePipelineErrorRestart(failedGeneration: Long, reason: String) {
        mainHandler.post {
            if (isServiceDisposing || isPausedForProfile) return@post
            if (captureGeneration.get() != failedGeneration) return@post
            // Another app (camera, voice recorder, call) is holding the mic: stay alive
            // and wait silently until it releases rather than terminating the DSP service.
            if (hasExternalAudioRecording()) {
                Timber.i("External mic/camera recording active ($reason); deferring pipeline recovery")
                mainHandler.postDelayed({
                    schedulePipelineErrorRestart(failedGeneration, reason)
                }, MIC_CONFLICT_RETRY_DELAY_MS)
                return@post
            }
            if (ioErrorRestartCount >= MAX_IO_ERROR_RESTARTS) {
                Timber.e("Audio pipeline failed repeatedly ($reason); stopping service after $ioErrorRestartCount retries")
                stopSelf()
                return@post
            }
            ioErrorRestartCount++
            val backoffMs = 500L * ioErrorRestartCount
            Timber.w("Recovering audio pipeline after $reason (attempt $ioErrorRestartCount/$MAX_IO_ERROR_RESTARTS in ${backoffMs}ms)")
            mainHandler.postDelayed({
                if (isServiceDisposing || isPausedForProfile) return@postDelayed
                if (captureGeneration.get() != failedGeneration) return@postDelayed
                restartRecording()
            }, backoffMs)
        }
    }

    private fun handleOutputRouteChanged(usbChanged: Boolean) {
        if (!isServiceStarted || isServiceDisposing) return

        val currentDevice = routingObserver.refreshCurrentDevice()
        if (currentDevice?.id != lastObservedDeviceId) {
            lastObservedDeviceId = currentDevice?.id
            projectionDeniedForDeviceId = null
        }

        val allowed = shouldCaptureForDevice(currentDevice)
        if (!allowed) {
            pauseCaptureForProfile(currentDevice)
            return
        }
        if (isPausedForProfile) {
            resumeCaptureForProfile()
            return
        }

        if (!AndroidEq.isEnabled && isRunning && !isProcessorDisposing) {
            if (usbChanged) {
                if (isUsbOutputConnected() && followUsbHardwareRate()) {
                    Timber.i("USB audio route changed; detecting physical hardware rate")
                    scheduleUsbHardwareRateReconfiguration()
                } else {
                    Timber.i("USB audio route removed; rebuilding normal output")
                    restartRecording()
                }
                return
            }

            // Rebuild AudioRecord, AudioTrack, and DSP handle cleanly when routing switches
            // to/from Bluetooth (or between BT devices) or when the resolved HAL sample rate
            // changes. Prevents Samsung/Android A2DP codec/rate desync screeching.
            val currentGroup = currentDevice?.group
            val btRouteChanged = (currentGroup == RoutingObserver.DeviceGroup.BLUETOOTH ||
                lastCaptureDeviceGroup == RoutingObserver.DeviceGroup.BLUETOOTH) &&
                (currentDevice?.id != lastCaptureDeviceId || currentGroup != lastCaptureDeviceGroup)
            val resolvedRate = if (loopbackCapture) LoopbackCaptureUserService.SAMPLE_RATE else determineSamplingRate()
            val rateChanged = lastCaptureSampleRate > 0 && resolvedRate != lastCaptureSampleRate
            if (btRouteChanged || rateChanged) {
                Timber.i(
                    "Audio route/rate changed while running (btChanged=$btRouteChanged, " +
                        "device=${lastCaptureDeviceId}->${currentDevice?.id}, " +
                        "rate=${lastCaptureSampleRate}->${resolvedRate}Hz); restarting pipeline cleanly"
                )
                restartRecording()
            }
        }
    }

    private fun finalizeProfileStandby(device: RoutingObserver.Device?) {
        // Completely stop & release MediaProjection and downgrade FGS type to MEDIA_PLAYBACK
        // so Android removes the red status-bar screen-capture indicator while in standby.
        releaseCaptureWakeLock()
        releaseMediaProjectionForStandby()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearPreferredUsbMixer()
        }
        sessionManager?.setPaused(true)
        notificationSessions = emptyArray()
        val pausedNotification = ServiceNotificationHelper.createProfilePausedNotification(this, device?.name)
        if (!isForegroundStarted || currentFgsType != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) {
            updateForegroundServiceType(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, pausedNotification)
        } else {
            notificationManager.notify(Notifications.ID_SERVICE_STATUS, pausedNotification)
        }
    }

    private fun pauseCaptureForProfile(device: RoutingObserver.Device?) {
        if (isServiceDisposing) return
        val wasRunning = isRunning
        val alreadyPaused = isPausedForProfile
        isPausedForProfile = true
        projectionRequestInFlight = false
        mainHandler.removeCallbacks(pendingProfilePauseStopRetry)
        cancelPendingUsbHardwareRateReconfiguration()
        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)

        val stopCompleted = if (wasRunning) {
            Timber.i("Active output profile '${device?.id}' (${device?.name}) is not selected; stopping audio processing")
            if (stopRecording()) {
                isProcessorDisposing = false
                true
            } else {
                pendingProfilePauseDevice = device
                Timber.w("Profile pause: capture thread did not stop in 500ms; deferring MediaProjection release and scheduling retry")
                mainHandler.postDelayed(pendingProfilePauseStopRetry, PROFILE_PAUSE_STOP_RETRY_MS)
                false
            }
        } else {
            if (!alreadyPaused) {
                Timber.i("Active output profile '${device?.id}' (${device?.name}) is not selected; standby without capture")
            }
            true
        }

        if (stopCompleted) {
            pendingProfilePauseDevice = null
            finalizeProfileStandby(device)
        } else {
            // Keep MediaProjection and FGS type alive until the capture thread exits cleanly,
            // while immediately unmuting active playback sessions.
            sessionManager?.setPaused(true)
            notificationSessions = emptyArray()
        }
    }

    private fun resumeCaptureForProfile() {
        if (isServiceDisposing || !isServiceStarted) return
        if (!isPausedForProfile) return

        val currentDevice = routingObserver.refreshCurrentDevice()
        if (currentDevice?.id != lastObservedDeviceId) {
            lastObservedDeviceId = currentDevice?.id
            projectionDeniedForDeviceId = null
        }
        if (!shouldCaptureForDevice(currentDevice)) {
            pauseCaptureForProfile(currentDevice)
            return
        }

        mainHandler.removeCallbacks(pendingProfilePauseStopRetry)
        pendingProfilePauseDevice = null
        // Guard against duplicate capture threads (BUG-02) if previous thread is still exiting
        if (isRunning) {
            if (!stopRecording()) {
                Timber.w("Selected output profile active while previous capture thread is still stopping; retrying resume")
                mainHandler.removeCallbacks(outputRouteUpdateRunnable)
                mainHandler.postDelayed(outputRouteUpdateRunnable, OUTPUT_ROUTE_SETTLE_DELAY_MS)
                return
            }
        }

        val needsProjection = processingMode != ProcessingMode.DIRECT && !loopbackCapture
        if (needsProjection && mediaProjection == null) {
            Timber.i("Selected output profile '${currentDevice?.name}' active; requesting MediaProjection to resume")
            requestMediaProjectionForResume(currentDevice)
            return
        }

        Timber.i("Selected output profile active; resuming audio processing")
        isPausedForProfile = false
        isProcessorDisposing = false
        recreateRecorderRequested = false
        sessionManager?.setPaused(false)
        startRecording()
    }

    private fun acquireCaptureWakeLock() {
        synchronized(wakeLockGuard) {
            acquireCaptureWakeLockLocked()
        }
    }

    private fun acquireCaptureWakeLockForGeneration(runGeneration: Long) {
        synchronized(wakeLockGuard) {
            if (captureGeneration.get() != runGeneration || isServiceDisposing || isPausedForProfile) {
                return
            }
            acquireCaptureWakeLockLocked()
        }
    }

    private fun acquireCaptureWakeLockLocked() {
        try {
            val existing = captureWakeLock
            if (existing?.isHeld == true) return
            val pm = applicationContext.getSystemService<PowerManager>() ?: return
            val wl = existing ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "${BuildConfig.APPLICATION_ID}:AudioCapture",
            ).apply {
                setReferenceCounted(false)
            }
            wl.acquire()
            captureWakeLock = wl
            Timber.d("Acquired PARTIAL_WAKE_LOCK for active audio capture")
        } catch (ex: Exception) {
            Timber.w(ex, "Failed to acquire capture WakeLock")
        }
    }

    private fun releaseCaptureWakeLock() {
        synchronized(wakeLockGuard) {
            try {
                val wl = captureWakeLock
                if (wl?.isHeld == true) {
                    wl.release()
                    Timber.d("Released PARTIAL_WAKE_LOCK")
                }
            } catch (ex: Exception) {
                Timber.w(ex, "Failed to release capture WakeLock")
            }
        }
    }

    private fun isBluetoothOutputActive(): Boolean {
        return routingObserver.currentDevice?.group == RoutingObserver.DeviceGroup.BLUETOOTH
    }

    private fun prefillTrackSilence(
        track: AudioTrack,
        outputEncoding: Int,
        targetFrames: Int,
        shortSilence: ShortArray,
        floatSilence: FloatArray,
        packedSilence: ByteBuffer,
    ) {
        if (targetFrames <= 0 || track.state != AudioTrack.STATE_INITIALIZED) return
        if (track.playState == AudioTrack.PLAYSTATE_STOPPED) {
            runCatching { track.flush() }
        }
        var remainingFrames = targetFrames
        while (remainingFrames > 0) {
            val chunkFrames = minOf(remainingFrames, PREFILL_CHUNK_FRAMES)
            val writtenFrames = when (outputEncoding) {
                AudioFormat.ENCODING_PCM_16BIT -> {
                    val res = track.write(shortSilence, 0, chunkFrames * 2, AudioTrack.WRITE_NON_BLOCKING)
                    if (res > 0) res / 2 else res
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val res = track.write(floatSilence, 0, chunkFrames * 2, AudioTrack.WRITE_NON_BLOCKING)
                    if (res > 0) res / 2 else res
                }
                AudioFormat.ENCODING_PCM_24BIT_PACKED,
                AudioFormat.ENCODING_PCM_32BIT -> {
                    val frameBytes = 2 * bytesPerSample(outputEncoding)
                    val byteCount = chunkFrames * frameBytes
                    packedSilence.position(0)
                    packedSilence.limit(byteCount)
                    val res = track.write(packedSilence, byteCount, AudioTrack.WRITE_NON_BLOCKING)
                    if (res > 0) res / frameBytes else res
                }
                else -> 0
            }
            if (writtenFrames <= 0) break
            remainingFrames -= writtenFrames
        }
    }

    private fun alignToFrameSize(sizeBytes: Int, frameSizeInBytes: Int): Int {
        val safeSize = sizeBytes.coerceAtLeast(frameSizeInBytes)
        val remainder = safeSize % frameSizeInBytes
        return if (remainder == 0) safeSize else safeSize + frameSizeInBytes - remainder
    }

    private fun isUsbAudioDevice(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    private fun isBluetoothAudioDevice(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            device.type == AudioDeviceInfo.TYPE_HEARING_AID ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                )) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
    }

    private fun isUsbOutputConnected(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any(::isUsbAudioDevice)
    }

    private fun followUsbHardwareRate(): Boolean {
        return preferences.get<String>(R.string.key_audioformat_rootless_usb_rate_mode) != "0"
    }

    private fun cancelPendingUsbHardwareRateReconfiguration() {
        usbReconfigRunnable?.let { mainHandler.removeCallbacks(it) }
        usbReconfigRunnable = null
        usbReconfigJob?.cancel()
        usbReconfigJob = null
        usbHardwareRateReconfigurationPending = false
    }

    private fun scheduleUsbHardwareRateReconfiguration() {
        if (usbHardwareRateReconfigurationPending || !isRunning || !isUsbOutputConnected()) return
        cancelPendingUsbHardwareRateReconfiguration()
        usbHardwareRateReconfigurationPending = true

        // Release our own USB stream so AudioFlinger exposes the rate selected by the
        // captured source application's remaining (silenced) hardware stream.
        var captureStopped = stopRecording()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearPreferredUsbMixer()
        }

        val runnable = Runnable {
            usbReconfigRunnable = null
            if (isServiceDisposing || isPausedForProfile || !isUsbOutputConnected()) {
                usbHardwareRateReconfigurationPending = false
                if (captureStopped) isProcessorDisposing = false
                return@Runnable
            }
            usbReconfigJob = applicationScope.launch(Dispatchers.IO) {
                val hardwareRate = try {
                    withTimeoutOrNull(3000L) {
                        UsbHardwareSampleRateDetector.detect(
                            this@RootlessAudioProcessorService
                        )
                    } ?: run {
                        Timber.w("USB hardware sample rate detection timed out")
                        0
                    }
                } catch (t: Throwable) {
                    if (t !is kotlinx.coroutines.CancellationException) {
                        Timber.w(t, "USB hardware sample rate detection failed")
                    }
                    0
                }
                mainHandler.post {
                    usbReconfigJob = null
                    usbHardwareRateReconfigurationPending = false
                    if (isServiceDisposing || isPausedForProfile) {
                        if (captureStopped) isProcessorDisposing = false
                        return@post
                    }
                    if (!captureStopped && isRunning) {
                        captureStopped = stopRecording()
                    }
                    if (!captureStopped && isRunning) {
                        Timber.w("USB rate reconfig: previous capture thread still stopping; deferring")
                        mainHandler.postDelayed(outputRouteUpdateRunnable, USB_ROUTE_SETTLE_DELAY_MS)
                        return@post
                    }
                    isProcessorDisposing = false
                    if (hardwareRate > 0) {
                        activeUsbHardwareSampleRate = hardwareRate
                    }
                    startRecording()
                }
            }
        }
        usbReconfigRunnable = runnable
        mainHandler.postDelayed(runnable, USB_HARDWARE_RATE_SETTLE_DELAY_MS)
    }

    private fun buildOutputAudioFormat(encoding: Int, sampleRate: Int): AudioFormat {
        return AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun configurePreferredUsbMixer(
        sampleRate: Int,
        requestedEncoding: Int,
    ): AudioFormat? {
        clearPreferredUsbMixer()

        val attributes = buildMediaAudioAttributes()
        return try {
            audioManager.getAudioDevicesForAttributes(attributes)
                .filter(::isUsbAudioDevice)
                .firstNotNullOfOrNull { device ->
                    val mixer = audioManager.getSupportedMixerAttributes(device)
                        .asSequence()
                        .filter {
                            it.format.sampleRate == sampleRate &&
                                it.format.channelCount == 2 &&
                                it.format.encoding in SUPPORTED_USB_OUTPUT_ENCODINGS
                        }
                        .sortedWith(
                            compareByDescending<AudioMixerAttributes> {
                                it.mixerBehavior ==
                                    AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                            }.thenByDescending {
                                it.format.encoding == requestedEncoding
                            }.thenBy {
                                usbEncodingPreference(it.format.encoding)
                            }
                        )
                        .firstOrNull()
                        ?: return@firstNotNullOfOrNull null

                    if (!audioManager.setPreferredMixerAttributes(attributes, device, mixer)) {
                        Timber.w("USB mixer rejected ${sampleRate}Hz")
                        return@firstNotNullOfOrNull null
                    }

                    preferredUsbMixerDevice = device
                    preferredUsbMixerAudioAttributes = attributes
                    Timber.i(
                        "Configured USB mixer at ${mixer.format.sampleRate}Hz, " +
                            "encoding=${mixer.format.encoding}, " +
                            "behavior=${mixer.mixerBehavior}"
                    )
                    mixer.format
                }
        } catch (exception: RuntimeException) {
            Timber.w(exception, "Failed to configure preferred USB mixer")
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun clearPreferredUsbMixer() {
        val device = preferredUsbMixerDevice
        val attributes = preferredUsbMixerAudioAttributes
        preferredUsbMixerDevice = null
        preferredUsbMixerAudioAttributes = null
        if (device == null || attributes == null) return

        try {
            audioManager.clearPreferredMixerAttributes(attributes, device)
        } catch (exception: RuntimeException) {
            Timber.w(exception, "Failed to clear preferred USB mixer")
        }
    }

    private fun writeDirectFloatOutput(
        track: AudioTrack,
        outputEncoding: Int,
        directBuffer: ByteBuffer,
        floatView: FloatBuffer,
        sampleCount: Int,
        byteCount: Int,
        shortBuffer: ShortArray,
        packedBuffer: ByteBuffer,
    ): Int {
        return when (outputEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                directBuffer.position(0)
                directBuffer.limit(byteCount)
                val bytesWritten = track.write(directBuffer, byteCount, AudioTrack.WRITE_BLOCKING)
                if (bytesWritten >= 0) bytesWritten / Float.SIZE_BYTES else bytesWritten
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                for (index in 0 until sampleCount) {
                    shortBuffer[index] = floatToPcm16(floatView.get(index))
                }
                track.write(shortBuffer, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT -> {
                packedBuffer.clear()
                for (index in 0 until sampleCount) {
                    putPcmSample(packedBuffer, outputEncoding, floatView.get(index))
                }
                packedBuffer.flip()
                writePackedAndCountSamples(track, packedBuffer, outputEncoding)
            }
            else -> error("Unsupported USB output encoding $outputEncoding")
        }
    }

    private fun writeFloatOutput(
        track: AudioTrack,
        outputEncoding: Int,
        samples: FloatArray,
        sampleCount: Int,
        shortBuffer: ShortArray,
        packedBuffer: ByteBuffer,
    ): Int {
        return when (outputEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT ->
                track.write(samples, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            AudioFormat.ENCODING_PCM_16BIT -> {
                for (index in 0 until sampleCount) {
                    shortBuffer[index] = floatToPcm16(samples[index])
                }
                track.write(shortBuffer, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT -> {
                packedBuffer.clear()
                for (index in 0 until sampleCount) {
                    putPcmSample(packedBuffer, outputEncoding, samples[index])
                }
                packedBuffer.flip()
                writePackedAndCountSamples(track, packedBuffer, outputEncoding)
            }
            else -> error("Unsupported USB output encoding $outputEncoding")
        }
    }

    private fun writeShortOutput(
        track: AudioTrack,
        outputEncoding: Int,
        samples: ShortArray,
        sampleCount: Int,
        floatBuffer: FloatArray,
        packedBuffer: ByteBuffer,
    ): Int {
        return when (outputEncoding) {
            AudioFormat.ENCODING_PCM_16BIT ->
                track.write(samples, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            AudioFormat.ENCODING_PCM_FLOAT -> {
                for (index in 0 until sampleCount) {
                    floatBuffer[index] = samples[index] / 32768f
                }
                track.write(floatBuffer, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT -> {
                packedBuffer.clear()
                for (index in 0 until sampleCount) {
                    putPcmSample(packedBuffer, outputEncoding, samples[index] / 32768f)
                }
                packedBuffer.flip()
                writePackedAndCountSamples(track, packedBuffer, outputEncoding)
            }
            else -> error("Unsupported USB output encoding $outputEncoding")
        }
    }

    /**
     * Writes a packed [ByteBuffer] and converts the byte count returned by
     * `AudioTrack.write(ByteBuffer, …)` into interleaved samples so all
     * output paths share one unit system (see [PcmWriteUnits]).
     */
    private fun writePackedAndCountSamples(track: AudioTrack, buffer: ByteBuffer, encoding: Int): Int {
        val bytesWritten = track.write(buffer, buffer.remaining(), AudioTrack.WRITE_BLOCKING)
        return PcmWriteUnits.bytesToSamples(bytesWritten, bytesPerSample(encoding))
    }

    private fun putPcmSample(buffer: ByteBuffer, encoding: Int, value: Float) {
        val normalized = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        when (encoding) {
            AudioFormat.ENCODING_PCM_32BIT -> {
                val pcm = if (normalized <= -1f) Int.MIN_VALUE
                else (normalized * Int.MAX_VALUE).toInt()
                buffer.putInt(pcm)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val pcm = if (normalized <= -1f) -0x800000
                else (normalized * 0x7fffff).toInt()
                if (buffer.order() == ByteOrder.LITTLE_ENDIAN) {
                    buffer.put(pcm.toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put((pcm shr 16).toByte())
                } else {
                    buffer.put((pcm shr 16).toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put(pcm.toByte())
                }
            }
        }
    }

    private fun floatToPcm16(value: Float): Short {
        val normalized = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        return if (normalized <= -1f) Short.MIN_VALUE
        else (normalized * Short.MAX_VALUE).toInt().toShort()
    }

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> Short.SIZE_BYTES
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT,
        AudioFormat.ENCODING_PCM_32BIT -> Int.SIZE_BYTES
        else -> error("Unsupported USB output encoding $encoding")
    }

    private fun usbEncodingPreference(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> 0
        AudioFormat.ENCODING_PCM_32BIT -> 1
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
        AudioFormat.ENCODING_PCM_16BIT -> 3
        else -> Int.MAX_VALUE
    }

    private fun buildAudioTrack(
        format: AudioFormat,
        bufferSizeBytes: Int,
    ): AudioTrack {
        val encoding = format.encoding
        val frameSizeInBytes = format.channelCount * bytesPerSample(encoding)

        val requestedBufferSize = if (((bufferSizeBytes % frameSizeInBytes) != 0 || bufferSizeBytes < 1)) {
            Timber.e("Invalid audio buffer size $bufferSizeBytes")
            128 * (bufferSizeBytes / 128)
        }
        else bufferSizeBytes
        val minimumBufferSize = AudioTrack.getMinBufferSize(
            format.sampleRate,
            format.channelMask,
            encoding,
        ).coerceAtLeast(0)
        // Prioritize glitch-free playback over minimum latency: allocate generous output
        // buffer headroom (>= 320ms floor, capped safely at 500ms unless min*4 is larger),
        // keep frame-size alignment, keep PERFORMANCE_MODE_NONE, and never shrink via setBufferSizeInFrames().
        val minDurationBytes = (format.sampleRate * 8 / 25) * frameSizeInBytes // >= 320ms
        val maxDurationBytes = maxOf((format.sampleRate / 2) * frameSizeInBytes, minimumBufferSize * 4) // <= 500ms
        val capacityBufferSize = maxOf(
            requestedBufferSize * 3,
            minimumBufferSize * 4,
            minDurationBytes,
        ).coerceAtMost(maxDurationBytes)
        val bufferSize = alignToFrameSize(capacityBufferSize, frameSizeInBytes)

        Timber.d("Using AudioTrack buffer size $bufferSize bytes (requested=$requestedBufferSize, min=$minimumBufferSize, frame=$frameSizeInBytes)")

        val trackBuilder = AudioTrack.Builder()
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(buildMediaAudioAttributes())
            .setBufferSizeInBytes(bufferSize)
            .setSessionId(allocateOutputSessionId())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)

        return trackBuilder.build()
    }

    /**
     * Счётчик sid глобальный: выданный «как обычно» id может попасть в окно
     * пула упреждающих mute (RootlessSessionDatabase) — тогдаmute пула, уже
     * висящий на этой сессии, заглушает наш собственный выходной трек в момент
     * его пересоздания (рестарт на смене частоты и т.п.) до перезапуска DSP.
     * Пропускаем занятые прогнозом id — пул достроится выше счётчика.
     */
    private fun allocateOutputSessionId(): Int {
        val database = sessionManager?.sessionDatabase ?: return audioManager.generateAudioSessionId()
        var sid = audioManager.generateAudioSessionId()
        var attempts = 0
        while (sid != android.media.audiofx.AudioEffect.ERROR_BAD_VALUE &&
            database.isPoolSid(sid) && attempts < 8
        ) {
            attempts++
            Timber.i("Output session id $sid hits the mute pool window; skipping")
            sid = audioManager.generateAudioSessionId()
        }
        return sid
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        if (!hasRecordPermission()) {
            Timber.e("buildAudioRecord: RECORD_AUDIO not granted")
            throw RuntimeException("RECORD_AUDIO not granted")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minimumBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            encoding,
        ).coerceAtLeast(0)
        val frameSizeInBytes = 2 * bytesPerSample(encoding)
        val minRecordDurationBytes = (sampleRate * 4 / 25) * frameSizeInBytes // >= 160 ms
        val maxRecordDurationBytes = maxOf((sampleRate * 3 / 10) * frameSizeInBytes, minimumBufferSize * 3) // <= 300 ms
        val fallbackRecordBufferSize = alignToFrameSize(
            maxOf(bufferSizeBytes, minimumBufferSize),
            frameSizeInBytes,
        )
        val generousRecordBufferSize = alignToFrameSize(
            maxOf(bufferSizeBytes * 2, minimumBufferSize * 3, minRecordDurationBytes)
                .coerceAtMost(maxRecordDurationBytes),
            frameSizeInBytes,
        )

        // Переход DIRECT → capture-режим без повторной авторизации: projection нет,
        // и тихий NPE здесь ронял сервис без объяснений. Останавливаемся штатно
        // и просим перезапуск с главного экрана (там повторно запрашивается permission)
        val projection = mediaProjection
        if (projection == null) {
            Timber.e("buildAudioRecord: no active MediaProjection. Restart the service from the main screen to re-request capture permission")
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            toast(getString(R.string.capture_permission_revoked_toast))
            throw IllegalStateException("MediaProjection is not active")
        }

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

        // Read the app list the other way round when asked to: capture only
        // the apps on it rather than everything except them. Android refuses
        // a configuration that both matches and excludes uids, so this is one
        // branch or the other, never a mix (port d69429b/8ff9e05, K12).
        //
        // An empty list in this mode is treated as "not configured yet"
        // rather than "capture nothing": someone who has just turned the
        // mode on and picked no apps would otherwise get silence everywhere
        // and reasonably conclude the app was broken.
        //
        // In this mode there is no exclusion list to put anything on, so
        // everything that has to be kept out is filtered out of the allowlist
        // itself: our own uid (capturing ourselves is a loop) and restricted
        // uids (capturing one does not fail, it returns silence, and because
        // this effect re-routes the audio the user hears nothing at all).
        val restricted = if (excludeRestrictedSessions)
            sessionManager?.sessionPolicyDatabase?.getRestrictedUids()!!.toSet()
        else emptySet()
        val requested = if (allowlistMode) blockedApps.value?.map { it.uid }.orEmpty() else emptyList()
        val allowed = requested.filter { it != Process.myUid() && !restricted.contains(it) }
        if (allowlistMode && requested.size != allowed.size)
            Timber.w("buildAudioRecord: ${requested.size - allowed.size} allowlisted app(s) " +
                    "cannot be captured and were skipped; processing them would silence them")

        val applySessionFilter = { allowedUids: Array<Int>?, excludedUids: Array<Int> ->
            sessionManager?.sessionDatabase?.setAllowedUids(allowedUids)
            sessionManager?.sessionDatabase?.setExcludedUids(excludedUids)
            sessionManager?.pollOnce(false)
            Unit
        }

        if (allowed.isNotEmpty()) {
            allowed.forEach { configBuilder.addMatchingUid(it) }
            val allowedArray = allowed.toTypedArray()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applySessionFilter(allowedArray, emptyArray())
            } else {
                mainHandler.post { applySessionFilter(allowedArray, emptyArray()) }
            }

            Timber.d("buildAudioRecord: Allowed UIDs only: ${allowed.joinToString("; ")}")
        }
        else {
            val excluded = (if(excludeRestrictedSessions)
                sessionManager?.sessionPolicyDatabase?.getRestrictedUids()!!.toList()
            else {
                emptyList()
            }).toMutableList()

            if (!allowlistMode)
                blockedApps.value?.map { it.uid }?.let {
                    excluded += it
                }
            excluded += Process.myUid()

            excluded.forEach { configBuilder.excludeUid(it) }
            val excludedArray = excluded.toTypedArray()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applySessionFilter(null, excludedArray)
            } else {
                mainHandler.post { applySessionFilter(null, excludedArray) }
            }

            Timber.d("buildAudioRecord: Excluded UIDs: ${excluded.joinToString("; ")}")
        }

        val captureConfig = configBuilder.build()
        fun tryBuildRecord(sizeBytes: Int): AudioRecord? {
            var candidate: AudioRecord? = null
            return try {
                candidate = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(sizeBytes)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    candidate
                } else {
                    runCatching { candidate.release() }
                    null
                }
            } catch (ex: Exception) {
                runCatching { candidate?.release() }
                Timber.w(ex, "Failed to build AudioRecord with bufferSize=$sizeBytes")
                null
            }
        }

        val generousCandidate = tryBuildRecord(generousRecordBufferSize)
        val requestedBytes: Int
        val record = if (generousCandidate != null) {
            requestedBytes = generousRecordBufferSize
            generousCandidate
        } else {
            requestedBytes = fallbackRecordBufferSize
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(fallbackRecordBufferSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        }
        Timber.i(
            "Built AudioRecord: requestedBytes=$requestedBytes, minBytes=$minimumBufferSize, " +
                "actualFrames=${record.bufferSizeInFrames}, frameBytes=$frameSizeInBytes"
        )
        return record
    }

    // Determine HAL sampling rate
    private fun determineSamplingRate(): Int {
        if (isUsbOutputConnected() && followUsbHardwareRate()) {
            activeUsbHardwareSampleRate
                .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
                ?.let { hardwareRate ->
                    Timber.i("Using physical USB sampling rate $hardwareRate")
                    return hardwareRate
                }

            UsbHardwareSampleRateDetector.detect(this)
                .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
                ?.let { hardwareRate ->
                    activeUsbHardwareSampleRate = hardwareRate
                    Timber.i("Using detected physical USB sampling rate $hardwareRate")
                    return hardwareRate
                }
        }

        if (isBluetoothOutputActive()) {
            val btRate = AudioSampleRateDetector.getActiveOutputSampleRate(audioManager)
            Timber.i("Using HAL sampling rate $btRate for Bluetooth output")
            return btRate
        }

        activeContentSampleRate
            .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
            ?.let { contentRate ->
                Timber.i("Using active content sampling rate $contentRate")
                return contentRate
            }

        val srate = AudioSampleRateDetector.getActiveOutputSampleRate(audioManager)
        Timber.i("Real HAL sampling rate is $srate")
        return srate
    }

    private fun detectActiveContentSampleRate(
        configs: Collection<AudioPlaybackConfiguration>?,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0

        return configs.orEmpty().mapNotNull { config ->
            try {
                val hidden = Refine.unsafeCast<AudioPlaybackConfigurationHidden>(config)
                val usage = config.audioAttributes.usage
                val capturedUsage = usage == AudioAttributes.USAGE_MEDIA ||
                    usage == AudioAttributes.USAGE_GAME ||
                    usage == AudioAttributes.USAGE_UNKNOWN
                hidden.getSampleRate().takeIf { rate ->
                    hidden.isActive() &&
                        hidden.getClientUid() != Process.myUid() &&
                        capturedUsage &&
                        AudioSampleRateDetector.isSupportedProcessingRate(rate)
                }
            } catch (exception: Throwable) {
                Timber.w(exception, "Failed to read active playback sample rate")
                null
            }
        }.maxOrNull() ?: 0
    }

    private fun applyActiveContentSampleRate(detectedRate: Int) {
        // Пауза обнуляет «активный» контент: сброс в 0 перезапускал пайплайн на
        // HAL-ставку, а возврат play — обратно на ставку контента (окно ~0.7s
        // после нажатия) — слышимый провал звука после каждого resume. Ставка
        // контента не может измениться, пока ничего не играет: держим последнюю
        // известную до появления реально другого рейтинга
        if (detectedRate == 0 || isBluetoothOutputActive()) return

        if (activeContentSampleRate != detectedRate) {
            Timber.i(
                "Active content sample rate changed from " +
                    "${activeContentSampleRate}Hz to ${detectedRate}Hz"
            )
            activeContentSampleRate = detectedRate
        }
        restartForSampleRateChange(determineSamplingRate())
    }

    // Determine HAL buffer size
    private fun determineBufferSize(): Int {
        val framesPerBuffer: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return framesPerBuffer?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 256
    }

    companion object {
        private val SUPPORTED_USB_OUTPUT_ENCODINGS = setOf(
            AudioFormat.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        private const val OUTPUT_ROUTE_SETTLE_DELAY_MS = 250L
        private const val BT_ROUTE_SETTLE_DELAY_MS = 650L
        private const val PROFILE_PAUSE_STOP_RETRY_MS = 200L
        private const val PROJECTION_REQUEST_TIMEOUT_MS = 15_000L
        private const val USB_ROUTE_SETTLE_DELAY_MS = 750L
        private const val USB_HARDWARE_RATE_SETTLE_DELAY_MS = 500L
        private const val CONTENT_RATE_SETTLE_DELAY_MS = 700L
        private const val STARTUP_FADE_IN_MS = 15
        private const val MAX_CONSECUTIVE_IO_ERRORS = 3
        private const val MAX_IO_ERROR_RESTARTS = 3
        private const val MAX_DSP_BLOWUP_RECOVERIES = 2
        private const val MIC_CONFLICT_RETRY_DELAY_MS = 1000L
        private const val AUDIO_SOURCE_REMOTE_SUBMIX = 8
        private const val PREFILL_CHUNK_FRAMES = 480
        private const val MIN_CAPTURE_READ_FRAMES = 960
        private const val MAX_CAPTURE_READ_FRAMES = 2048

        const val SESSION_LOSS_MAX_RETRIES = 1

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP"
        const val EXTRA_MEDIA_PROJECTION_DATA = "mediaProjectionData"
        const val EXTRA_APP_UID = "uid"
        const val EXTRA_APP_COMPAT_INTERNAL_CALL = "appCompatInternalCall"

        fun start(context: Context, data: Intent?) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, data))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }

        fun stop(context: Context) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStopIntent(context))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }
    }
}
