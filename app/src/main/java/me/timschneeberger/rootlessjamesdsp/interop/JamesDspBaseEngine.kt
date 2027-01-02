package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.DynamicEqBand
import me.timschneeberger.rootlessjamesdsp.model.DynamicEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.UnifiedPreampManager
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.FileReader
import java.util.concurrent.atomic.AtomicBoolean

abstract class JamesDspBaseEngine(val context: Context, val callbacks: JamesDspWrapper.JamesDspCallbacks? = null) : AutoCloseable {
    abstract var enabled: Boolean
    open var sampleRate: Float = 0.0f
        set(value) {
            field = value
            reportSampleRate(value)
        }

    private val syncScope = CoroutineScope(Dispatchers.IO)
    private val syncMutex = Mutex()
    private val pendingCacheReset = AtomicBoolean(false)
    private val pendingEffectStateReset = AtomicBoolean(false)
    private val appliedEffectEnabled = HashMap<String, Boolean>()
    @Volatile
    private var lastConvolverSourceKey: ConvolverSourceKey? = null
    @Volatile
    private var lastSyncJob: Job? = null
    protected val cache = PreferenceCache(context)

    private data class ConvolverSourceKey(
        val enable: Boolean,
        val path: String,
        val lastModified: Long,
        val length: Long,
        val targetSampleRate: Int,
        val optimizationMode: Int,
        val waveEditStr: String,
    )

    /**
     * Subclasses that own a fresh native DSP handle (e.g. [JamesDspLocalEngine])
     * can return true to skip redundant disable JNI calls & write-locks for
     * effects that have never been enabled on the current handle.
     */
    protected open fun canSkipAlreadyDisabledEffects(): Boolean = false

    protected fun resetAppliedEffectState() {
        pendingEffectStateReset.set(true)
        lastConvolverSourceKey = null
    }

    override fun close() {
        Timber.d("Closing engine")
        reportSampleRate(0f)
        syncScope.cancel()
    }

    open fun syncWithPreferences(forceUpdateNamespaces: Array<String>? = null) {
        lastSyncJob = syncScope.launch {
            syncWithPreferencesAsync(forceUpdateNamespaces)
        }
    }

    /**
     * Waits up to [timeoutMs] for any in-flight [syncWithPreferences] job to finish.
     * Called from the capture thread before processing its first audio block so
     * DSP filters are never fed samples with zero-rate or partially updated state.
     */
    fun awaitPendingSync(timeoutMs: Long = 2000L) {
        val job = lastSyncJob ?: return
        if (job.isCompleted) return
        runBlocking {
            val completed = withTimeoutOrNull(timeoutMs) {
                job.join()
                true
            }
            if (completed == null) {
                Timber.w("Timed out waiting ${timeoutMs}ms for DSP preference sync")
            }
        }
    }

    fun clearCache() {
        pendingCacheReset.set(true)
    }

    private fun reportSampleRate(value: Float) {
        context.sendLocalBroadcast(Intent(Constants.ACTION_REPORT_SAMPLE_RATE).apply {
            putExtra(Constants.EXTRA_SAMPLE_RATE, value)
        })
    }

    private suspend fun syncWithPreferencesAsync(forceUpdateNamespaces: Array<String>? = null) {
        Timber.d("Synchronizing with preferences... (forced: %s)", forceUpdateNamespaces?.joinToString(";") { it })

        syncMutex.withLock {
            if (pendingEffectStateReset.getAndSet(false)) {
                appliedEffectEnabled.clear()
                lastConvolverSourceKey = null
            }
            if (pendingCacheReset.getAndSet(false)) {
                cache.clear()
                cache.markChangesAsCommitted()
            }

            UnifiedPreampManager.ensureMigrated(context)
            cache.select(Constants.PREF_OUTPUT)
            val outputPostGain = cache.get(R.string.key_output_postgain, 0f)

            cache.select(Constants.PREF_COMPANDER)
            val compEnabled = cache.get(R.string.key_compander_enable, false)
            val compTimeConst = cache.get(R.string.key_compander_timeconstant, 0.22f)
            val compGranularity = cache.get(R.string.key_compander_granularity, 2f).toInt()
            val compTfTransforms = cache.get(R.string.key_compander_tftransforms, "0").toInt()
            val compResponse = cache.get(R.string.key_compander_response, "95.0;200.0;400.0;800.0;1600.0;3400.0;7500.0;0;0;0;0;0;0;0")

            cache.select(Constants.PREF_BASS)
            val bassEnabled = cache.get(R.string.key_bass_enable, false)
            val bassMaxGain = cache.get(R.string.key_bass_max_gain, 5f)

            cache.select(Constants.PREF_EQ)
            val eqEnabled = cache.get(R.string.key_eq_enable, false)
            val eqFilterType = cache.get(R.string.key_eq_filter_type, "0").toInt()
            val eqInterpolationMode = cache.get(R.string.key_eq_interpolation, "0").toInt()
            val eqBands = cache.get(R.string.key_eq_bands, Constants.DEFAULT_EQ)

            cache.select(Constants.PREF_GEQ)
            val geqEnabled = cache.get(R.string.key_geq_enable, false)
            val geqLinearPhase = cache.get(R.string.key_geq_linear_phase, false)
            val geqBands = cache.get(R.string.key_geq_nodes, Constants.DEFAULT_GEQ_INTERNAL)

            cache.select(Constants.PREF_PEQ)
            val peqEnabled = cache.get(R.string.key_peq_enable, false)
            val peqBandsStr = cache.get(R.string.key_peq_bands, Constants.DEFAULT_PEQ)

            cache.select(Constants.PREF_DYNAMICEQ)
            val dynEqEnabled = cache.get(R.string.key_dynamiceq_enable, false)
            val dynEqBandsStr = cache.get(R.string.key_dynamiceq_bands, Constants.DEFAULT_DYNAMICEQ)
            val dynEqMix = cache.get(R.string.key_dynamiceq_mix, 100f)
            val dynEqMsMode = cache.get(R.string.key_dynamiceq_msmode, "0").toInt()

            // Squig Live plugin PEQ (independent namespace; merged with main PEQ)
            cache.select(Constants.PREF_SQUIG)
            val squigEnabled = cache.get(R.string.key_squig_peq_enable, false)
            val squigBandsStr = cache.get(R.string.key_squig_peq_bands, Constants.DEFAULT_PEQ)

            cache.select(Constants.PREF_REVERB)
            val reverbEnabled = cache.get(R.string.key_reverb_enable, false)
            val reverbPreset = cache.get(R.string.key_reverb_preset, "0").toInt()

            cache.select(Constants.PREF_STEREOWIDE)
            val swEnabled = cache.get(R.string.key_stereowide_enable, false)
            val swMode = cache.get(R.string.key_stereowide_mode, 60f)

            cache.select(Constants.PREF_CROSSFEED)
            val crossfeedEnabled = cache.get(R.string.key_crossfeed_enable, false)
            val crossfeedMode = cache.get(R.string.key_crossfeed_mode, "0").toInt()

            cache.select(Constants.PREF_TUBE)
            val tubeEnabled = cache.get(R.string.key_tube_enable, false)
            val tubeDrive = cache.get(R.string.key_tube_drive, 2f)

            // Harmonic Expander
            cache.select(Constants.PREF_HARMONIC_EXPANDER)
            val harmExpEnabled = cache.get(R.string.key_harmonic_expander_enable, false)
            val harmExpGainIds = intArrayOf(
                R.string.key_harmonic_expander_gain_2, R.string.key_harmonic_expander_gain_3,
                R.string.key_harmonic_expander_gain_4, R.string.key_harmonic_expander_gain_5,
                R.string.key_harmonic_expander_gain_6, R.string.key_harmonic_expander_gain_7,
                R.string.key_harmonic_expander_gain_8, R.string.key_harmonic_expander_gain_9,
                R.string.key_harmonic_expander_gain_10
            )
            val harmExpGains = FloatArray(9) { idx -> cache.get(harmExpGainIds[idx], 0.001f) }
            val harmExpCrossover = cache.get(R.string.key_harmonic_expander_crossover, 2000f)
            val harmExpMix = cache.get(R.string.key_harmonic_expander_mix, 50f)

            // Sub-Harmonic Expander
            cache.select(Constants.PREF_SUBHARMONIC_EXPANDER)
            val subHarmExpEnabled = cache.get(R.string.key_subharmonic_expander_enable, false)
            val subHarmExpGainIds = intArrayOf(
                R.string.key_subharmonic_expander_gain_1, R.string.key_subharmonic_expander_gain_2,
                R.string.key_subharmonic_expander_gain_3, R.string.key_subharmonic_expander_gain_4,
                R.string.key_subharmonic_expander_gain_5, R.string.key_subharmonic_expander_gain_6,
                R.string.key_subharmonic_expander_gain_7, R.string.key_subharmonic_expander_gain_8,
                R.string.key_subharmonic_expander_gain_9
            )
            val subHarmExpGains = FloatArray(9) { idx -> cache.get(subHarmExpGainIds[idx], 0.001f) }
            val subHarmExpCrossover = cache.get(R.string.key_subharmonic_expander_crossover, 120f)
            val subHarmExpMix = cache.get(R.string.key_subharmonic_expander_mix, 50f)

            // NOS R2R Simulator
            cache.select(Constants.PREF_NOSR2R)
            val nosR2REnabled = cache.get(R.string.key_nosr2r_enable, false)
            val nosR2RTargetRate = cache.get(R.string.key_nosr2r_target_rate, "44100").toDouble()
            val nosR2RBitDepth = cache.get(R.string.key_nosr2r_bit_depth, 24f).toInt()
            val nosR2RTolerance = cache.get(R.string.key_nosr2r_tolerance, 0f) / 100.0
            val nosR2RDeviationGrowth = cache.get(R.string.key_nosr2r_deviation_growth, 1f).toInt()
            val nosR2RHarmony = cache.get(R.string.key_nosr2r_harmony, "0").toInt()
            val nosR2RSerial = cache.get(R.string.key_nosr2r_serial, "11").toLongOrNull() ?: 11L
            val nosR2RJitter = cache.get(R.string.key_nosr2r_jitter, 0f) / 100.0
            val nosR2RAddHarmonics = cache.get(R.string.key_nosr2r_add_harmonics, 0f) / 100.0
            val nosR2RInvertPhase = cache.get(R.string.key_nosr2r_invert_phase, false)

            cache.select(Constants.PREF_DDC)
            val ddcEnabled = cache.get(R.string.key_ddc_enable, false)
            val ddcFile = cache.get(R.string.key_ddc_file, "")

            cache.select(Constants.PREF_LIVEPROG)
            val liveProgEnabled = cache.get(R.string.key_liveprog_enable, false)
            val liveprogFile = cache.get(R.string.key_liveprog_file, "")
            val liveprogBeforeConvolver = cache.get(R.string.key_liveprog_before_convolver, false)

            cache.select(Constants.PREF_LOUDNESS)
            val loudnessEnabled = cache.get(R.string.key_loudness_enable, false)
            val loudnessRefLevel = cache.get(R.string.key_loudness_reference_level, 0f)
            val loudnessRefOffset = cache.get(R.string.key_loudness_reference_offset, 0f)
            val loudnessAttenuation = cache.get(R.string.key_loudness_attenuation, 100f) / 100f
            val loudnessVolume = cache.get(R.string.key_loudness_volume, 0f)
            val loudnessAutoVolume = cache.get(R.string.key_loudness_auto_volume, false)
            val loudnessMode = cache.get(R.string.key_loudness_mode, "0").toInt()
            // Tunable shelf/contour parameters (defaults match original hardcoded values)
            val lsFreq = cache.get(R.string.key_loudness_ls_freq, 75f).toDouble()
            val lsSlope = cache.get(R.string.key_loudness_ls_slope, 52f).toDouble() / 100.0
            val lsRatio = cache.get(R.string.key_loudness_ls_ratio, 55f).toDouble() / 100.0
            val hsFreq = cache.get(R.string.key_loudness_hs_freq, 10000f).toDouble()
            val hsSlope = cache.get(R.string.key_loudness_hs_slope, 90f).toDouble() / 100.0
            val hsRatio = cache.get(R.string.key_loudness_hs_ratio, 225f).toDouble() / 1000.0
            val isoBasePhon = cache.get(R.string.key_loudness_iso_base_phon, 80f).toDouble()
            val isoQ = cache.get(R.string.key_loudness_iso_q, 432f).toDouble() / 100.0
            val subsonicEnabled = cache.get(R.string.key_loudness_subsonic_enable, false)
            val subsonicFreq = cache.get(R.string.key_loudness_subsonic_freq, 20f).toDouble()
            val subsonicOrder = cache.get(R.string.key_loudness_subsonic_order, 4f).toInt()
            val subsonicQ = cache.get(R.string.key_loudness_subsonic_q, 707f).toDouble() / 1000.0

            // LUFS normalizer (BS.1770 targeting); stored in the loudness
            // namespace because it lives on the loudness settings screen.
            val lufsEnabled = cache.get(R.string.key_lufs_enable, false)
            val lufsTarget = cache.get(R.string.key_lufs_target, -140f) / 10.0
            val lufsMaxGain = cache.get(R.string.key_lufs_max_gain, 6f).toDouble()
            val lufsMode = cache.get(R.string.key_lufs_mode, "1").toInt()

            // ViPER extras; each effect has its own dsp_* namespace so presets
            // (whole shared_prefs XML files) carry them individually.
            cache.select(Constants.PREF_FETCOMP)
            val fetCompEnabled = cache.get(R.string.key_fetcomp_enable, false)
            val fetCompThreshold = cache.get(R.string.key_fetcomp_threshold, -180f) / 10.0
            val fetCompRatio = cache.get(R.string.key_fetcomp_ratio, 40f) / 10.0
            val fetCompAttack = cache.get(R.string.key_fetcomp_attack, 50f) / 10.0
            val fetCompRelease = cache.get(R.string.key_fetcomp_release, 1200f) / 10.0
            val fetCompMakeup = cache.get(R.string.key_fetcomp_makeup, 0f).toDouble()

            cache.select(Constants.PREF_CLARITY)
            val clarityEnabled = cache.get(R.string.key_clarity_enable, false)
            val clarityMode = cache.get(R.string.key_clarity_mode, "0").toInt()
            val clarityGain = cache.get(R.string.key_clarity_gain, 40f) / 10.0

            cache.select(Constants.PREF_FIELDSURROUND)
            val fieldSurroundEnabled = cache.get(R.string.key_fieldsurround_enable, false)
            val fieldSurroundStrength = cache.get(R.string.key_fieldsurround_strength, 30f).toDouble()
            val fieldSurroundMid = cache.get(R.string.key_fieldsurround_mid, 50f).toDouble()

            cache.select(Constants.PREF_AGC)
            val agcEnabled = cache.get(R.string.key_agc_enable, false)
            val agcTarget = cache.get(R.string.key_agc_target, 30f).toDouble()
            val agcMaxBoost = cache.get(R.string.key_agc_maxboost, 120f) / 10.0

            cache.select(Constants.PREF_CURE)
            val cureEnabled = cache.get(R.string.key_cure_enable, false)
            val cureLevel = cache.get(R.string.key_cure_level, "0").toInt()

            cache.select(Constants.PREF_TAPE)
            val tapeEnabled = cache.get(R.string.key_tape_enable, false)
            val tapeWow = cache.get(R.string.key_tape_wow, 25f).toDouble()
            val tapeFlutter = cache.get(R.string.key_tape_flutter, 30f).toDouble()
            val tapeSaturation = cache.get(R.string.key_tape_saturation, 35f).toDouble()
            val tapeBias = cache.get(R.string.key_tape_bias, -20f).toDouble()
            val tapeHeadBump = cache.get(R.string.key_tape_headbump, 30f) / 10.0
            val tapeMix = cache.get(R.string.key_tape_mix, 100f).toDouble()

            cache.select(Constants.PREF_VOICE_ISOLATION)
            val voiceIsolationEnabled = cache.get(R.string.key_voice_isolation_enable, false)
            val voiceIsolationModel = cache.get(R.string.key_voice_isolation_model, "gtcrn")
            val voiceIsolationReduction = cache.get(R.string.key_voice_isolation_reduction, 65f).toDouble()
            val voiceIsolationVoiceReduction = cache.get(R.string.key_voice_isolation_voice_reduction, 0f).toDouble()
            val voiceIsolationBoost = cache.get(R.string.key_voice_isolation_boost, 0f).toDouble()
            val voiceIsolationAuto = cache.get(R.string.key_voice_isolation_auto, false)

            cache.select(Constants.PREF_CONVOLVER)
            val convolverEnabled = cache.get(R.string.key_convolver_enable, false)
            val convolverFile = cache.get(R.string.key_convolver_file, "")
            val convolverSampleRateFiles = cache.get(R.string.key_convolver_sample_rate_files, "")
            val convolverAdvImp = cache.get(R.string.key_convolver_adv_imp, Constants.DEFAULT_CONVOLVER_ADVIMP)
            val convolverMode = cache.get(R.string.key_convolver_mode, "0").toInt()

            val targets = (cache.changedNamespaces + (forceUpdateNamespaces ?: arrayOf())).toMutableList()
            // Deduplicate: a namespace appearing in both changed + forced would
            // otherwise be applied twice; for PEQ/SQUIG that means the second
            // pass overwrites the merged cascade from the first pass with
            // main-PEQ-only bands, silently dropping Squig Live EQ.
            val seen = HashSet<String>()
            targets.retainAll { seen.add(it) }
            // Run PREF_OUTPUT after Convolver/PEQ/Squig so headroom auto-preamp settles first
            if (targets.remove(Constants.PREF_OUTPUT)) {
                targets.add(Constants.PREF_OUTPUT)
            }
            val needsHeadroomRecalc = targets.any {
                it == Constants.PREF_CONVOLVER ||
                    it == Constants.PREF_PEQ ||
                    it == Constants.PREF_SQUIG ||
                    it == Constants.PREF_LIVEPROG
            }
            var headroomRecalculated = false
            var mergedPeqResult: Boolean? = null
            fun applyMergedPeqAndSquig(): Boolean {
                mergedPeqResult?.let { return it }
                val mergedBands = ParametricEqBandList()
                if (peqEnabled) {
                    mergedBands.deserialize(peqBandsStr)
                }
                if (squigEnabled) {
                    val squigBandList = ParametricEqBandList()
                    squigBandList.deserialize(squigBandsStr)
                    mergedBands.addAll(squigBandList.toList())
                }
                val anyEnabled = peqEnabled || squigEnabled
                val res = if (supportsParametricEqCascade()) {
                    // Global preamp runs at the front of the float chain; pass 0.0 here
                    setParametricEqCascade(anyEnabled, sampleRate.toDouble(), 0.0, mergedBands.toList())
                } else {
                    setEqPhaseMode(geqLinearPhase)
                    val effectivePreamp = if (!headroomRecalculated) {
                        headroomRecalculated = true
                        UnifiedPreampManager.recalculateAndMaybeApply(
                            context = context,
                            peqEnabled = peqEnabled,
                            peqBandsStr = peqBandsStr,
                            squigEnabled = squigEnabled,
                            squigBandsStr = squigBandsStr,
                            convolverEnabled = convolverEnabled,
                            sampleRate = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0,
                        )
                    } else {
                        UnifiedPreampManager.getPreampDb(context)
                    }
                    setGraphicEqCombined(geqEnabled, geqBands, anyEnabled, mergedBands.serialize(), effectivePreamp)
                }
                mergedPeqResult = res
                return res
            }

            fun applyEffect(key: String, enable: Boolean, block: () -> Boolean): Boolean {
                if (!enable && canSkipAlreadyDisabledEffects() && appliedEffectEnabled[key] != true) {
                    appliedEffectEnabled[key] = false
                    return true
                }
                val ok = block()
                if (ok) {
                    appliedEffectEnabled[key] = enable
                }
                return ok
            }

            val succeededNamespaces = ArrayList<String>(targets.size)
            targets.forEach {
                Timber.i("Committing new changes in namespace '$it'")

                val result = when (it) {
                    Constants.PREF_OUTPUT -> {
                        if (needsHeadroomRecalc && !headroomRecalculated) {
                            headroomRecalculated = true
                            val effectivePreamp = UnifiedPreampManager.recalculateAndMaybeApply(
                                context = context,
                                peqEnabled = peqEnabled,
                                peqBandsStr = peqBandsStr,
                                squigEnabled = squigEnabled,
                                squigBandsStr = squigBandsStr,
                                convolverEnabled = convolverEnabled,
                                sampleRate = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0,
                            )
                            setPreamp(effectivePreamp)
                        } else {
                            setPreamp(UnifiedPreampManager.getPreampDb(context))
                        }
                    }
                    Constants.PREF_COMPANDER -> applyEffect(it, compEnabled) {
                        setCompander(compEnabled, compTimeConst, compGranularity, compTfTransforms, compResponse)
                    }
                    Constants.PREF_BASS -> applyEffect(it, bassEnabled) {
                        setBassBoost(bassEnabled, bassMaxGain)
                    }
                    Constants.PREF_EQ -> applyEffect(it, eqEnabled) {
                        setMultiEqualizer(eqEnabled, eqFilterType, eqInterpolationMode, eqBands)
                    }
                    Constants.PREF_GEQ -> {
                        if (supportsParametricEqCascade()) {
                            applyEffect(it, geqEnabled) {
                                setEqPhaseMode(geqLinearPhase)
                                setGraphicEq(geqEnabled, geqBands)
                            }
                        } else {
                            applyMergedPeqAndSquig()
                        }
                    }
                    Constants.PREF_PEQ -> applyMergedPeqAndSquig()
                    Constants.PREF_DYNAMICEQ -> {
                        val bands = if (dynEqEnabled) {
                            DynamicEqBandList().apply { deserialize(dynEqBandsStr) }
                        } else {
                            DynamicEqBandList()
                        }
                        val active = dynEqEnabled && bands.isNotEmpty()
                        applyEffect(it, active) {
                            setDynamicEq(
                                active,
                                sampleRate.toDouble(),
                                bands.toList(),
                                dynEqMix,
                                dynEqMsMode
                            )
                        }
                    }
                    Constants.PREF_REVERB -> applyEffect(it, reverbEnabled) {
                        setReverb(reverbEnabled, reverbPreset)
                    }
                    Constants.PREF_STEREOWIDE -> applyEffect(it, swEnabled) {
                        setStereoEnhancement(swEnabled, swMode)
                    }
                    Constants.PREF_CROSSFEED -> applyEffect(it, crossfeedEnabled) {
                        setCrossfeed(crossfeedEnabled, crossfeedMode)
                    }
                    Constants.PREF_TUBE -> applyEffect(it, tubeEnabled) {
                        setVacuumTube(tubeEnabled, tubeDrive)
                    }
                    Constants.PREF_HARMONIC_EXPANDER -> applyEffect(it, harmExpEnabled) {
                        setHarmonicExpander(harmExpEnabled, harmExpGains, harmExpCrossover, harmExpMix)
                    }
                    Constants.PREF_SUBHARMONIC_EXPANDER -> applyEffect(it, subHarmExpEnabled) {
                        setSubHarmonicExpander(subHarmExpEnabled, subHarmExpGains, subHarmExpCrossover, subHarmExpMix)
                    }
                    Constants.PREF_NOSR2R -> applyEffect(it, nosR2REnabled) {
                        setNosR2R(nosR2REnabled, nosR2RTargetRate, nosR2RBitDepth,
                            nosR2RTolerance, nosR2RDeviationGrowth, nosR2RHarmony, nosR2RSerial,
                            nosR2RJitter, nosR2RAddHarmonics, nosR2RInvertPhase)
                    }
                    Constants.PREF_DDC -> applyEffect(it, ddcEnabled) {
                        setVdc(ddcEnabled, ddcFile)
                    }
                    Constants.PREF_LIVEPROG -> {
                        val orderOk = applyEffect("liveprog_before_convolver", liveprogBeforeConvolver) {
                            setLiveprogBeforeConvolver(liveprogBeforeConvolver)
                        }
                        val scriptOk = applyEffect(it, liveProgEnabled) {
                            setLiveprog(liveProgEnabled, liveprogFile)
                        }
                        orderOk && scriptOk
                    }
                    Constants.PREF_SQUIG -> applyMergedPeqAndSquig()
                    Constants.PREF_LOUDNESS -> {
                        if (supportsLoudnessCorrection()) {
                            val loudnessOk = applyEffect("loudness", loudnessEnabled) {
                                if (loudnessEnabled) {
                                    // Apply user-tunable shelf/contour parameters
                                    setLoudnessTuning(
                                        lsFreq, lsSlope, lsRatio,
                                        hsFreq, hsSlope, hsRatio,
                                        isoBasePhon, isoQ
                                    )
                                    // Apply subsonic filter parameters
                                    setLoudnessSubsonic(
                                        subsonicEnabled, subsonicFreq, subsonicOrder, subsonicQ
                                    )
                                }
                                // Enable/disable system volume tracking
                                setLoudnessAutoVolume(loudnessEnabled && loudnessAutoVolume)
                                // Determine the effective volume: auto-tracked or manual
                                val effectiveVolume = if (loudnessEnabled && loudnessAutoVolume)
                                    getCurrentMediaVolumeDb() else loudnessVolume.toDouble()
                                setLoudnessCorrection(
                                    loudnessEnabled, sampleRate.toDouble(),
                                    loudnessRefLevel.toDouble(), loudnessRefOffset.toDouble(),
                                    loudnessAttenuation.toDouble(), effectiveVolume,
                                    loudnessMode
                                )
                            }
                            // LUFS targeting runs after loudness correction
                            val lufsOk = applyEffect("lufs", lufsEnabled) {
                                setLufsNormalizer(
                                    lufsEnabled, sampleRate.toDouble(),
                                    lufsTarget, lufsMaxGain, lufsMode
                                )
                            }
                            loudnessOk && lufsOk
                        } else {
                            true
                        }
                    }
                    Constants.PREF_FETCOMP -> applyEffect(it, fetCompEnabled) {
                        setFetCompressor(
                            fetCompEnabled, sampleRate.toDouble(),
                            fetCompThreshold, fetCompRatio,
                            fetCompAttack, fetCompRelease, fetCompMakeup
                        )
                    }
                    Constants.PREF_CLARITY -> applyEffect(it, clarityEnabled) {
                        setViperClarity(
                            clarityEnabled, sampleRate.toDouble(),
                            clarityMode, clarityGain
                        )
                    }
                    Constants.PREF_FIELDSURROUND -> applyEffect(it, fieldSurroundEnabled) {
                        setFieldSurround(
                            fieldSurroundEnabled,
                            fieldSurroundStrength, fieldSurroundMid
                        )
                    }
                    Constants.PREF_AGC -> applyEffect(it, agcEnabled) {
                        setViperAgc(
                            agcEnabled, sampleRate.toDouble(),
                            agcTarget, agcMaxBoost
                        )
                    }
                    Constants.PREF_CURE -> applyEffect(it, cureEnabled) {
                        setCure(cureEnabled, sampleRate.toDouble(), cureLevel)
                    }
                    Constants.PREF_TAPE -> applyEffect(it, tapeEnabled) {
                        setTape(
                            tapeEnabled, sampleRate.toDouble(),
                            tapeWow, tapeFlutter, tapeSaturation,
                            tapeBias, tapeHeadBump, tapeMix
                        )
                    }
                    Constants.PREF_VOICE_ISOLATION -> applyEffect(it, voiceIsolationEnabled) {
                        setVoiceIsolation(
                            voiceIsolationEnabled, sampleRate.toDouble(),
                            voiceIsolationReduction, voiceIsolationVoiceReduction,
                            voiceIsolationBoost, voiceIsolationAuto, voiceIsolationModel
                        )
                    }
                    Constants.PREF_CONVOLVER -> {
                        val mappedFile = ConvolverSampleRateFiles.resolve(
                            convolverSampleRateFiles,
                            sampleRate.toInt(),
                            convolverFile,
                        )
                        val selectedFile = mappedFile.takeIf {
                            File(FileLibraryPreference.createFullPathCompat(context, it)).isFile
                        } ?: convolverFile
                        setConvolver(convolverEnabled, selectedFile, convolverMode, convolverAdvImp)
                    }
                    else -> true
                }

                if (result) {
                    succeededNamespaces.add(it)
                } else {
                    Timber.e("Failed to apply $it")
                }
            }

            if (needsHeadroomRecalc && !headroomRecalculated) {
                val effectivePreamp = UnifiedPreampManager.recalculateAndMaybeApply(
                    context = context,
                    peqEnabled = peqEnabled,
                    peqBandsStr = peqBandsStr,
                    squigEnabled = squigEnabled,
                    squigBandsStr = squigBandsStr,
                    convolverEnabled = convolverEnabled,
                    sampleRate = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0,
                )
                setPreamp(effectivePreamp)
            }
            if (needsHeadroomRecalc) {
                cache.select(Constants.PREF_OUTPUT)
                cache.get(R.string.key_output_postgain, 0f)
                cache.markNamespacesCommitted(succeededNamespaces + Constants.PREF_OUTPUT)
            } else {
                cache.markNamespacesCommitted(succeededNamespaces)
            }
            Timber.i("Preferences synchronized (committed=${succeededNamespaces.size}/${targets.size})")
        }
    }

    fun setMultiEqualizer(enable: Boolean, filterType: Int, interpolationMode: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(30)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setFirEqualizer: malformed EQ string")
                return false
            }
            doubleArray[i] = number
        }

        return setMultiEqualizerInternal(enable, filterType, interpolationMode, doubleArray)
    }

    fun setCompander(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(14)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setCompander: malformed string")
                return false
            }
            doubleArray[i] = number
        }

        return setCompanderInternal(enable, timeConstant, granularity, tfTransforms, doubleArray)
    }

    fun setVdc(enable: Boolean, vdcPath: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, vdcPath)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setVdc: file does not exist")
            setVdcInternal(false, "")
            return true /* non-critical */
        }

        return safeFileReader(fullPath)?.use {
            setVdcInternal(enable, it.readText())
        } ?: false
    }

    fun setConvolver(enable: Boolean, impulseResponsePath: String, optimizationMode: Int, waveEditStr: String): Boolean
    {
        val path = FileLibraryPreference.createFullPathCompat(context, impulseResponsePath)
        val file = File(path)
        val targetSampleRate = sampleRate.toInt()
        val disabledKey = ConvolverSourceKey(false, "", 0L, 0L, 0, 0, "")

        // Handle disabled state before everything else
        if (!enable || !file.exists() || file.isDirectory) {
            UnifiedPreampManager.clearIrSpectrum(context)
            if (canSkipAlreadyDisabledEffects() && lastConvolverSourceKey?.enable != true) {
                lastConvolverSourceKey = disabledKey
                return true
            }
            val ok = setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            if (ok) {
                lastConvolverSourceKey = disabledKey
            }
            return true
        }

        // Resampling an IR with targetSampleRate <= 0 yields a zero-length / corrupt IR buffer
        if (targetSampleRate <= 0) {
            Timber.w("setConvolver: skipping, sample rate not yet known ($targetSampleRate)")
            return false
        }

        val sourceKey = ConvolverSourceKey(
            enable = true,
            path = path,
            lastModified = file.lastModified(),
            length = file.length(),
            targetSampleRate = targetSampleRate,
            optimizationMode = optimizationMode,
            waveEditStr = waveEditStr,
        )
        if (lastConvolverSourceKey == sourceKey) {
            Timber.d("setConvolver: IR unchanged ($path @ ${targetSampleRate}Hz); skipping reload")
            return true
        }

        val advConv = waveEditStr.split(";")
        val advSetting = IntArray(6)
        advSetting.fill(0)
        advSetting[0] = -80
        advSetting[1] = -100
        try
        {
            if (advConv.size == 6)
            {
                for (i in advConv.indices) advSetting[i] = Integer.valueOf(advConv[i])
            }
            else {
                Timber.w("setConvolver: AdvImp setting has the wrong size (${advConv.size})")
                callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
            }
        }
        catch(ex: NumberFormatException) {
            Timber.e("setConvolver: NumberFormatException while parsing AdvImp setting. Using defaults.")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        val info = IntArray(4)
        val imp = JdspImpResToolbox.ReadImpulseResponseToFloat(
            path,
            targetSampleRate,
            info,
            optimizationMode,
            advSetting
        )

        if(imp == null) {
            Timber.e("setConvolver: Failed to read IR")
            UnifiedPreampManager.clearIrSpectrum(context)
            lastConvolverSourceKey = null
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.Corrupted)
            return false
        }

        // check frame count
        if(info[1] == 0) {
            Timber.e("setConvolver: IR has no frames")
            UnifiedPreampManager.clearIrSpectrum(context)
            lastConvolverSourceKey = null
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.NoFrames)
            return false
        }

        if (optimizationMode == 2 && info[0] == 4) {
            Timber.w("setConvolver: 4-channel True Stereo IR detected; minimum-phase conversion bypassed to preserve spatial phase/ITD")
        }
        if (info[0] == 8 && optimizationMode != 0) {
            Timber.i("setConvolver: 8-channel Dual-Bus PAE IR detected; trimming and minimum-phase conversion bypassed")
        }

        // check if advSetting was invalid
        if(info[3] == 0) {
            Timber.w("setConvolver: advSetting was invalid")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        val applied = setConvolverInternal(true, imp, info[0], info[1], info[2], targetSampleRate)
        if (applied) {
            val irFingerprint = UnifiedPreampManager.buildConvolverFingerprint(
                file = file,
                convMode = optimizationMode,
                advImp = waveEditStr,
                sampleRateInt = targetSampleRate,
            )
            UnifiedPreampManager.updateIrSpectrum(context, imp, info[0], info[1], targetSampleRate, irFingerprint)
        }
        lastConvolverSourceKey = if (applied) sourceKey else null
        return applied
    }

    fun setGraphicEq(enable: Boolean, bands: String): Boolean
    {
        // Sanity check
        if(!bands.contains("GraphicEQ:", true)) {
            Timber.e("setGraphicEq: malformed string")
            setGraphicEqInternal(false, "")
            return false
        }

        return setGraphicEqInternal(enable, bands)
    }

    fun setGraphicEqCombined(
        geqEnabled: Boolean, geqBands: String,
        peqEnabled: Boolean, peqBandsStr: String,
        peqPreamp: Float = 0f
    ): Boolean {
        val peqBands = ParametricEqBandList()
        peqBands.deserialize(peqBandsStr)
        val hasPeqBands = peqEnabled && peqBands.isNotEmpty()
        // Per-channel PEQ responses: LEFT → L+L+R bands, RIGHT → R+L+R bands
        val leftPeqResponse = if (hasPeqBands) {
            val sr = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512, sampleRate = sr, channel = ParametricEqChannel.LEFT)
        } else {
            emptyList()
        }
        val rightPeqResponse = if (hasPeqBands) {
            val sr = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512, sampleRate = sr, channel = ParametricEqChannel.RIGHT)
        } else {
            emptyList()
        }

        val hasGeq = geqEnabled && geqBands.contains("GraphicEQ:", true)
        val anyEnabled = hasGeq || leftPeqResponse.isNotEmpty() || rightPeqResponse.isNotEmpty()
        if (!anyEnabled) {
            return setGraphicEqInternal(false, "")
        }

        val preampOffset = if (hasPeqBands) peqPreamp.toDouble() else 0.0
        val geqNodes = if (hasGeq) parseGeqNodes(geqBands) else emptyList()

        val leftString = buildChannelGraphicEqString(
            peqResponse = leftPeqResponse,
            otherPeqResponse = rightPeqResponse,
            geqBands = geqBands,
            geqNodes = geqNodes,
            hasGeq = hasGeq,
            preampOffset = preampOffset
        )
        val rightString = buildChannelGraphicEqString(
            peqResponse = rightPeqResponse,
            otherPeqResponse = leftPeqResponse,
            geqBands = geqBands,
            geqNodes = geqNodes,
            hasGeq = hasGeq,
            preampOffset = preampOffset
        )

        // Two different curves go to the engine as one per ear; the native
        // path loads them into the 2x2 convolver it has always had. The
        // joined payload is still built for callers that only understand a
        // single string (Android EQ direct mode splits it again).
        if (leftString != null && rightString != null && leftString != rightString) {
            return setGraphicEqStereoInternal(true, leftString, rightString)
        }
        val graphicEqPayload = leftString ?: rightString ?: ""

        return setGraphicEqInternal(graphicEqPayload.isNotBlank(), graphicEqPayload)
    }

    private fun buildChannelGraphicEqString(
        peqResponse: List<Pair<Double, Double>>,
        otherPeqResponse: List<Pair<Double, Double>>,
        geqBands: String,
        geqNodes: List<Pair<Double, Double>>,
        hasGeq: Boolean,
        preampOffset: Double
    ): String? {
        // A channel without its own PEQ bands still gets the preamp, so both sides stay level-matched
        val flatPeq = otherPeqResponse.map { it.first to 0.0 }
        return when {
            peqResponse.isNotEmpty() && hasGeq -> mergeGeqWithPeq(geqNodes, peqResponse, preampOffset)
            peqResponse.isNotEmpty() -> BiquadUtils.toGraphicEqString(peqResponse, preampOffset)
            flatPeq.isNotEmpty() && hasGeq -> mergeGeqWithPeq(geqNodes, flatPeq, preampOffset)
            hasGeq -> geqBands
            flatPeq.isNotEmpty() -> BiquadUtils.toGraphicEqString(flatPeq, preampOffset)
            else -> null
        }
    }

    private fun parseGeqNodes(geqBands: String): List<Pair<Double, Double>> {
        val geqNodes = mutableListOf<Pair<Double, Double>>()
        val content = geqBands.replace("GraphicEQ:", "").trim()
        content.split(";").map { it.trim() }.filter { it.isNotBlank() }.forEach { s ->
            val parts = s.split(" ").filter { it.isNotBlank() }
            val freq = parts.getOrNull(0)?.toDoubleOrNull()
            val gain = parts.getOrNull(1)?.toDoubleOrNull()
            if (freq != null && gain != null) {
                geqNodes.add(Pair(freq, gain))
            }
        }
        geqNodes.sortBy { it.first }
        return geqNodes
    }

    private fun mergeGeqWithPeq(
        geqNodes: List<Pair<Double, Double>>,
        peqResponse: List<Pair<Double, Double>>,
        preampOffset: Double = 0.0
    ): String {
        val sb = StringBuilder("GraphicEQ: ")
        for ((peqFreq, peqGain) in peqResponse) {
            val geqGain = interpolateGeq(geqNodes, peqFreq)
            sb.append("${dfMergeFreq.format(peqFreq)} ${dfMergeGain.format(peqGain + geqGain + preampOffset)}; ")
        }

        return sb.toString()
    }

    protected fun buildStereoGraphicEqPayload(leftBands: String, rightBands: String): String {
        return leftBands.trim() + STEREO_GRAPHIC_EQ_SPLIT + rightBands.trim()
    }

    private fun interpolateGeq(nodes: List<Pair<Double, Double>>, freq: Double): Double {
        if (nodes.isEmpty()) return 0.0
        if (freq <= nodes.first().first) return nodes.first().second
        if (freq >= nodes.last().first) return nodes.last().second

        // Find surrounding nodes and do log-linear interpolation
        for (i in 0 until nodes.size - 1) {
            val (f0, g0) = nodes[i]
            val (f1, g1) = nodes[i + 1]
            if (freq in f0..f1) {
                if (f1 <= f0) return g0
                val logF = kotlin.math.ln(freq)
                val logF0 = kotlin.math.ln(f0)
                val logF1 = kotlin.math.ln(f1)
                val t = (logF - logF0) / (logF1 - logF0)
                return g0 + t * (g1 - g0)
            }
        }
        return 0.0
    }

    fun setLiveprog(enable: Boolean, path: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, path)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setLiveprog: file does not exist")
            return setLiveprogInternal(false, "", "")
        }

        return safeFileReader(fullPath)?.use {
            val name = File(fullPath).name
            setLiveprogInternal(enable, name, it.readText())
        } ?: false
    }

    private fun safeFileReader(path: String) =
        try { FileReader(path) }
        catch (ex: FileNotFoundException) {
            /* Exception may occur when old presets created with version <1.4.3 are swapped
               between root, rootless, debug, or release builds due to path name differences. */
            Timber.w(ex)
            null
        }

    // Effect config
    abstract fun setPreamp(preampDb: Float): Boolean

    // Smooth volume (root mode): separate output gain stage that stays active
    // even when the user disables the output control card
    open fun setSmoothVolumeDb(db: Double): Boolean = false
    open fun setLiveprogBeforeConvolver(enable: Boolean): Boolean = true
    abstract fun setReverb(enable: Boolean, preset: Int): Boolean
    abstract fun setCrossfeed(enable: Boolean, mode: Int): Boolean
    abstract fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean
    abstract fun setBassBoost(enable: Boolean, maxGain: Float): Boolean
    abstract fun setStereoEnhancement(enable: Boolean, level: Float): Boolean
    abstract fun setVacuumTube(enable: Boolean, level: Float): Boolean
    abstract fun setHarmonicExpander(enable: Boolean, harmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    abstract fun setSubHarmonicExpander(enable: Boolean, subHarmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    abstract fun setNosR2R(enable: Boolean, targetRate: Double, bitDepth: Int,
                           resistorTolerance: Double, deviationGrowth: Int,
                           harmony: Int, serialNumber: Long,
                           jitterAmount: Double, harmonicsAmount: Double, invertPhase: Boolean): Boolean

    protected abstract fun setMultiEqualizerInternal(enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    protected abstract fun setCompanderInternal(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: DoubleArray): Boolean
    protected abstract fun setVdcInternal(enable: Boolean, vdc: String): Boolean
    protected abstract fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean
    protected abstract fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean

    /**
     * FIR equalizer phase mode: false = minimum phase (no added latency),
     * true = linear phase (constant group delay). Rebuilding the coefficient
     * generator invalidates the current filter, so implementations must
     * expect the node string to be re-sent right after this call.
     */
    abstract fun setEqPhaseMode(linearPhase: Boolean): Boolean

    /**
     * One curve per ear. Only called when the combined PEQ/GEQ response
     * actually differs between channels; everything else keeps going through
     * [setGraphicEqInternal], so the ordinary case is untouched.
     *
     * Root mode has no way to send two curves: its buffered payload carries
     * one string and the effect library applies it to both ears, so its
     * override folds them back into one and says so rather than applying a
     * correction meant for one ear to both.
     */
    protected abstract fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean
    protected abstract fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean

    // Time-domain parametric EQ (biquad cascade, all 8 filter types, L+R/L/R per band)
    abstract fun setParametricEqCascade(
        enable: Boolean,
        sampleRate: Double,
        preampDb: Double,
        bands: List<me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand>
    ): Boolean

    // Dynamic EQ: per-band frequency-dependent dynamics.
    // mix is dry/wet in percent (0..100); msMode is 0 = stereo, 1 = mid, 2 = side.
    abstract fun setDynamicEq(
        enable: Boolean,
        sampleRate: Double,
        bands: List<DynamicEqBand>,
        mix: Float,
        msMode: Int
    ): Boolean

    // Loudness correction (Fletcher-Munson compensation, local engine only)
    // mode: 0 = classic (Fletcher-Munson two-shelf), 1 = ISO 226:2023 (29-band)
    abstract fun setLoudnessCorrection(
        enable: Boolean,
        sampleRate: Double,
        referenceLevel: Double,
        referenceOffset: Double,
        attenuation: Double,
        currentVolumeDb: Double,
        mode: Int
    ): Boolean

    // Push a volume-only update without full reconfiguration.
    open fun setLoudnessCorrectionVolume(currentVolumeDb: Double): Boolean = false

    // Set user-tunable loudness shelf/contour parameters.
    open fun setLoudnessTuning(
        lsFreq: Double, lsSlope: Double, lsRatio: Double,
        hsFreq: Double, hsSlope: Double, hsRatio: Double,
        isoBasePhon: Double, isoQ: Double
    ): Boolean = false

    // Set subsonic (infrasonic) high-pass filter for loudness module.
    open fun setLoudnessSubsonic(
        enable: Boolean, freq: Double, order: Int, qFactor: Double
    ): Boolean = false

    // LUFS normalizer: BS.1770 integrated-loudness targeting with K-weighting
    // and gating. mode: 0 = slow, 1 = normal, 2 = fast gain smoothing.
    open fun setLufsNormalizer(
        enable: Boolean,
        sampleRate: Double,
        targetLufs: Double,
        maxGainDb: Double,
        mode: Int
    ): Boolean = false

    // ViPER extras (ported from RootlessViPER4Android).
    // FET compressor: peak-sensing log-domain gain computer.
    open fun setFetCompressor(
        enable: Boolean,
        sampleRate: Double,
        thresholdDb: Double,
        ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        makeupDb: Double
    ): Boolean = false

    // ViPER Clarity: transient sharpening + 4.5 kHz high shelf.
    // mode: 0 = natural, 1 = natural + shelf, 2 = shelf.
    open fun setViperClarity(
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        gainDb: Double
    ): Boolean = false

    // Field Surround: mid/side reshaping.
    open fun setFieldSurround(
        enable: Boolean,
        strengthPct: Double,
        midImagePct: Double
    ): Boolean = false

    // AGC: slow envelope follower driving an even slower gain glide.
    open fun setViperAgc(
        enable: Boolean,
        sampleRate: Double,
        targetPct: Double,
        maxBoostDb: Double
    ): Boolean = false

    // Cure: auditory-protection crossfeed. level: 0 / 1 / 2.
    open fun setCure(
        enable: Boolean,
        sampleRate: Double,
        level: Int
    ): Boolean = false

    // Vintage tape: wow, flutter, saturation, bias, head bump.
    // bias: -100..100 (negative = brighter), headBump: 0..9 dB.
    open fun setTape(
        enable: Boolean,
        sampleRate: Double,
        wowPct: Double,
        flutterPct: Double,
        saturationPct: Double,
        biasPct: Double,
        headBumpDb: Double,
        mixPct: Double
    ): Boolean = false

    // Voice isolation: streaming ML enhancer (rootless engine only).
    // reductionPct/voiceReductionPct: 0..100 background/voice attenuation, boostDb: 0..6 voice gain.
    open fun setVoiceIsolation(
        enable: Boolean,
        sampleRate: Double,
        reductionPct: Double,
        voiceReductionPct: Double,
        boostDb: Double,
        autoMode: Boolean,
        modelKey: String
    ): Boolean = false

    /** Whether this engine can run the ML Voice Isolation stage in its own process. */
    open fun supportsVoiceIsolation(): Boolean = false

    /** True while the Voice Isolation stage is actually processing blocks. */
    open fun isVoiceIsolationActive(): Boolean = false

    /** Duration of one enhancer hop in milliseconds; 0 when the stage is inactive. */
    open fun voiceIsolationHopMs(): Float = 0f

    // Enable/disable automatic system media volume tracking for loudness correction.
    open fun setLoudnessAutoVolume(enable: Boolean) {}

    // Get the current system media volume in dB (for auto-volume mode).
    open fun getCurrentMediaVolumeDb(): Double = 0.0

    // Feature support
    abstract fun supportsEelVmAccess(): Boolean
    abstract fun supportsCustomCrossfeed(): Boolean

    /** Whether this engine supports the time-domain parametric EQ biquad cascade */
    open fun supportsParametricEqCascade(): Boolean = false

    /** Whether this engine supports loudness correction */
    open fun supportsLoudnessCorrection(): Boolean = false

    // EEL VM utilities
    abstract fun enumerateEelVariables(): ArrayList<EelVmVariable>
    abstract fun manipulateEelVariable(name: String, value: Float): Boolean
    abstract fun freezeLiveprogExecution(freeze: Boolean)

    protected inner class DummyCallbacks : JamesDspWrapper.JamesDspCallbacks
    {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode) {}
    }

    companion object {
        /** Separates the left and right curve when a GraphicEQ payload differs per channel. */
        const val STEREO_GRAPHIC_EQ_SPLIT = "\n#CHANNEL_SPLIT#\n"
        private val dfMergeFreq = java.text.DecimalFormat("0.00", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
        private val dfMergeGain = java.text.DecimalFormat("0.000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
    }
}
