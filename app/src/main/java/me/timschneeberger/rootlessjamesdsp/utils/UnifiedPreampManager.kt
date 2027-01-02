package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.JdspImpResToolbox
import me.timschneeberger.rootlessjamesdsp.interop.PreferenceCache
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Single source of truth for the unified preamp (canonical storage in
 * [Constants.PREF_OUTPUT] / `key_output_postgain`), safe headroom baseline
 * computed from active PEQ (+ Squig) + Convolver IR FFT responses across the
 * audible band (20 Hz – 16 kHz), and bidirectional synchronization with the PEQ screen.
 */
object UnifiedPreampManager {
    const val MIN_PREAMP_DB = -30.0f
    const val MAX_PREAMP_DB = 15.0f
    const val KEY_SAFE_BASELINE = "preamp_safe_baseline"
    const val KEY_PEAK_DB = "preamp_peak_db"
    private const val KEY_MIGRATED = "preamp_migrated_v2"
    private const val IR_CACHE_FILENAME = "preamp_ir_spectrum_v4.bin"
    private const val LEGACY_IR_CACHE_V3_FILENAME = "preamp_ir_spectrum_v3.bin"
    private const val LEGACY_IR_CACHE_FILENAME = "preamp_ir_spectrum_v2.bin"
    private const val IR_CACHE_MAGIC = 0x4A445350
    private const val IR_CACHE_VERSION = 4
    private const val PREF_IR_LOUDNESS_CACHE = "ir_loudness_cache"
    private const val MAX_LOUDNESS_CACHE_ENTRIES = 64

    sealed class IrLoudnessState {
        data object NoFile : IrLoudnessState()
        data object Analyzing : IrLoudnessState()
        data object Failed : IrLoudnessState()
        data class Ready(val loudnessDb: Float) : IrLoudnessState()
    }

    private data class ResolvedConvolverConfig(
        val fullPath: String,
        val convMode: Int,
        val advImp: String,
        val baseFingerprint: String,
        val spectrumFingerprint: String,
        val ambientBoostDb: Double,
    )

    private data class BgLoadRequest(
        val config: ResolvedConvolverConfig,
        val sampleRateInt: Int,
        val force: Boolean,
    )

    private val bgComputeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightFingerprint = AtomicReference<String?>(null)

    @Volatile
    private var desiredBgRequest: BgLoadRequest? = null

    @Volatile
    private var cachedIrSpectrum: Pair<DoubleArray, DoubleArray>? = null

    @Volatile
    private var cachedIrLoudnessDb: Float? = null

    @Volatile
    private var cachedIrChannels: Int = 0

    @Volatile
    private var cachedIrSampleRate: Int = 0

    @Volatile
    private var cachedIrFingerprint: String? = null

    @Volatile
    private var failedIrFingerprint: String? = null

    fun ensureMigrated(context: Context) {
        val outputPrefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        if (outputPrefs.getBoolean(KEY_MIGRATED, false)) return

        val postGainKey = context.getString(R.string.key_output_postgain)
        val currentPostGain = outputPrefs.getFloat(postGainKey, 0f)
        val peqPrefs = PreferenceCache.getPreferences(context, Constants.PREF_PEQ)
        val peqPreamp = peqPrefs.getFloat(context.getString(R.string.key_peq_preamp), 0f)

        val editor = outputPrefs.edit().putBoolean(KEY_MIGRATED, true)
        if (currentPostGain == 0f && peqPreamp != 0f) {
            editor.putFloat(postGainKey, peqPreamp.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB))
        }
        editor.apply()
    }

    fun roundTenth(valueDb: Float): Float {
        val clamped = if (valueDb.isFinite()) valueDb.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB) else 0f
        return (clamped * 10f).roundToInt() / 10f
    }

    fun getPreampDb(context: Context): Float {
        ensureMigrated(context)
        val prefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        val raw = prefs.getFloat(context.getString(R.string.key_output_postgain), 0f)
        return if (raw.isFinite()) raw.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB) else 0f
    }

    fun getSafeBaselineDb(context: Context): Float {
        val prefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        val raw = prefs.getFloat(KEY_SAFE_BASELINE, 0f)
        return if (raw.isFinite()) raw.coerceIn(MIN_PREAMP_DB, 0f) else 0f
    }

    fun getPeakDb(context: Context): Float {
        val prefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        val raw = prefs.getFloat(KEY_PEAK_DB, 0f)
        return if (raw.isFinite()) raw else 0f
    }

    fun isExceedingSafeBaseline(currentDb: Float, safeBaselineDb: Float): Boolean =
        currentDb > safeBaselineDb + 0.05f

    fun setPreampDb(context: Context, valueDb: Float, broadcast: Boolean = true) {
        ensureMigrated(context)
        val sanitized = roundTenth(valueDb)
        val outputPrefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        outputPrefs.edit()
            .putFloat(context.getString(R.string.key_output_postgain), sanitized)
            .apply()

        val peqPrefs = PreferenceCache.getPreferences(context, Constants.PREF_PEQ)
        peqPrefs.edit()
            .putFloat(context.getString(R.string.key_peq_preamp), sanitized)
            .apply()

        if (broadcast) {
            // Only broadcast ACTION_PREAMP_UPDATED: Rootless service and UI update post-gain
            // directly without triggering a full DSP preference re-sync.
            context.sendLocalBroadcast(Intent(Constants.ACTION_PREAMP_UPDATED))
        }
    }

    private fun getActivePaeAmbientBoostDb(context: Context): Double {
        val liveprogPrefs = PreferenceCache.getPreferences(context, Constants.PREF_LIVEPROG)
        if (!liveprogPrefs.getBoolean(context.getString(R.string.key_liveprog_enable), false)) {
            return 0.0
        }
        val liveprogFile = liveprogPrefs.getString(context.getString(R.string.key_liveprog_file), "").orEmpty()
        if (liveprogFile.isBlank()) return 0.0
        val file = File(FileLibraryPreference.createFullPathCompat(context, liveprogFile))
        if (!file.isFile) return 0.0
        return runCatching {
            val trimDb = EelParser.extractPaeAmbientTrimDb(file.readText())
            if (trimDb > 0.0) trimDb else 0.0
        }.getOrDefault(0.0)
    }

    private fun withAmbientSuffix(baseFingerprint: String, ambientBoostDb: Double): String {
        val tenths = (ambientBoostDb * 10.0).roundToInt()
        return if (tenths > 0) "$baseFingerprint|amb=$tenths" else baseFingerprint
    }

    private fun resolveConvolverConfig(context: Context, sampleRateInt: Int): ResolvedConvolverConfig? {
        val convPrefs = PreferenceCache.getPreferences(context, Constants.PREF_CONVOLVER)
        val convolverFile = convPrefs.getString(context.getString(R.string.key_convolver_file), "").orEmpty()
        val sampleRateFiles = convPrefs.getString(context.getString(R.string.key_convolver_sample_rate_files), "").orEmpty()
        val convMode = convPrefs.getString(context.getString(R.string.key_convolver_mode), "0")?.toIntOrNull() ?: 0
        val advImp = convPrefs.getString(context.getString(R.string.key_convolver_adv_imp), Constants.DEFAULT_CONVOLVER_ADVIMP)
            ?: Constants.DEFAULT_CONVOLVER_ADVIMP

        val mappedFile = ConvolverSampleRateFiles.resolve(sampleRateFiles, sampleRateInt, convolverFile)
        val mappedFull = FileLibraryPreference.createFullPathCompat(context, mappedFile)
        val fullPath = if (mappedFile.isNotBlank() && File(mappedFull).isFile) {
            mappedFull
        } else {
            FileLibraryPreference.createFullPathCompat(context, convolverFile)
        }
        val file = File(fullPath)
        if (fullPath.isBlank() || !file.isFile) return null
        val baseFingerprint = buildConvolverFingerprint(file, convMode, advImp, sampleRateInt)
        val ambientBoostDb = getActivePaeAmbientBoostDb(context)
        val spectrumFingerprint = withAmbientSuffix(baseFingerprint, ambientBoostDb)
        return ResolvedConvolverConfig(fullPath, convMode, advImp, baseFingerprint, spectrumFingerprint, ambientBoostDb)
    }

    fun buildConvolverFingerprint(
        file: File,
        convMode: Int,
        advImp: String,
        sampleRateInt: Int,
    ): String = "v4|${file.absolutePath}|${file.lastModified()}|${file.length()}|$convMode|$advImp|$sampleRateInt"

    private fun parseAdvImp(waveEditStr: String): IntArray {
        val advSetting = IntArray(6)
        advSetting[0] = -80
        advSetting[1] = -100
        val parts = waveEditStr.split(";")
        if (parts.size == 6) {
            runCatching {
                for (i in parts.indices) {
                    advSetting[i] = parts[i].toInt()
                }
            }
        }
        return advSetting
    }

    private fun loudnessCachePrefs(context: Context) =
        context.getSharedPreferences(PREF_IR_LOUDNESS_CACHE, Context.MODE_PRIVATE)

    private fun saveLoudnessForFingerprint(context: Context, fingerprint: String, loudnessDb: Float) {
        if (fingerprint.isEmpty() || !loudnessDb.isFinite()) return
        runCatching {
            val prefs = loudnessCachePrefs(context)
            val editor = prefs.edit()
            if (!prefs.contains(fingerprint) && prefs.all.size >= MAX_LOUDNESS_CACHE_ENTRIES * 2) {
                editor.clear()
            }
            editor.putFloat(fingerprint, loudnessDb).apply()
        }.onFailure {
            Timber.w(it, "Failed to persist IR loudness cache")
        }
    }

    private fun saveChannelsForFingerprint(context: Context, fingerprint: String, channels: Int) {
        if (fingerprint.isEmpty() || channels <= 0) return
        val key = "ch|$fingerprint"
        runCatching {
            val prefs = loudnessCachePrefs(context)
            val editor = prefs.edit()
            if (!prefs.contains(key) && prefs.all.size >= MAX_LOUDNESS_CACHE_ENTRIES * 2) {
                editor.clear()
            }
            editor.putInt(key, channels).apply()
        }.onFailure {
            Timber.w(it, "Failed to persist IR channel count cache")
        }
    }

    private fun getSavedChannelsForFingerprint(context: Context, fingerprint: String): Int? {
        if (fingerprint.isEmpty()) return null
        val key = "ch|$fingerprint"
        return runCatching {
            val prefs = loudnessCachePrefs(context)
            if (!prefs.contains(key)) return@runCatching null
            prefs.getInt(key, 0).takeIf { it > 0 }
        }.getOrNull()
    }

    private fun getSavedLoudnessForFingerprint(context: Context, fingerprint: String): Float? {
        if (fingerprint.isEmpty()) return null
        return runCatching {
            val prefs = loudnessCachePrefs(context)
            if (!prefs.contains(fingerprint)) return@runCatching null
            val value = prefs.getFloat(fingerprint, Float.NaN)
            if (value.isFinite()) value else null
        }.getOrNull()
    }

    private fun writeDiskCache(
        context: Context,
        spectrum: Pair<DoubleArray, DoubleArray>,
        loudnessDb: Double,
        sampleRate: Int,
        fingerprint: String,
    ) {
        runCatching {
            val cacheFile = File(context.cacheDir, IR_CACHE_FILENAME)
            val tmpFile = File(context.cacheDir, "$IR_CACHE_FILENAME.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { out ->
                out.writeInt(IR_CACHE_MAGIC)
                out.writeInt(IR_CACHE_VERSION)
                out.writeInt(sampleRate)
                out.writeUTF(fingerprint)
                out.writeInt(spectrum.first.size)
                out.writeDouble(loudnessDb)
                for (v in spectrum.first) out.writeDouble(v)
                for (v in spectrum.second) out.writeDouble(v)
            }
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.copyTo(cacheFile, overwrite = true)
                tmpFile.delete()
            }
            runCatching { File(context.cacheDir, LEGACY_IR_CACHE_V3_FILENAME).delete() }
            runCatching { File(context.cacheDir, LEGACY_IR_CACHE_FILENAME).delete() }
        }.onFailure {
            Timber.w(it, "Failed to persist IR spectrum cache")
        }
    }

    private fun loadDiskCacheIfMatching(
        context: Context,
        expectedFingerprint: String,
        expectedSampleRate: Int,
    ): Pair<DoubleArray, DoubleArray>? {
        val cacheFile = File(context.cacheDir, IR_CACHE_FILENAME)
        if (!cacheFile.isFile) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(cacheFile))).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                val sr = input.readInt()
                val fp = input.readUTF()
                val size = input.readInt()
                if (magic != IR_CACHE_MAGIC ||
                    version != IR_CACHE_VERSION ||
                    sr != expectedSampleRate ||
                    fp != expectedFingerprint ||
                    size != PreampHeadroomCalculator.DEFAULT_NUM_POINTS
                ) {
                    return@runCatching null
                }
                val loudnessDb = input.readDouble()
                val left = DoubleArray(size) { input.readDouble() }
                val right = DoubleArray(size) { input.readDouble() }
                val pair = left to right
                cachedIrSpectrum = pair
                cachedIrLoudnessDb = if (loudnessDb.isFinite()) loudnessDb.toFloat() else null
                cachedIrSampleRate = sr
                cachedIrFingerprint = fp
                pair
            }
        }.getOrNull()
    }

    fun getIrLoudnessState(context: Context, sampleRate: Int = 0): IrLoudnessState {
        val srInt = resolveEffectiveSampleRate(context, sampleRate.toDouble()).roundToInt().coerceAtLeast(1)
        val config = resolveConvolverConfig(context, srInt) ?: return IrLoudnessState.NoFile
        val memLoudness = cachedIrLoudnessDb
        if (cachedIrFingerprint == config.spectrumFingerprint && memLoudness != null) {
            return IrLoudnessState.Ready(memLoudness)
        }
        val saved = getSavedLoudnessForFingerprint(context, config.baseFingerprint)
        if (saved != null) {
            return IrLoudnessState.Ready(saved)
        }
        if (inFlightFingerprint.get() == config.spectrumFingerprint) {
            return IrLoudnessState.Analyzing
        }
        if (failedIrFingerprint == config.baseFingerprint) {
            return IrLoudnessState.Failed
        }
        return requestConvolverAnalysis(context, srInt, force = false)
    }

    fun requestConvolverAnalysis(
        context: Context,
        sampleRate: Int = 0,
        force: Boolean = false,
    ): IrLoudnessState {
        val srInt = resolveEffectiveSampleRate(context, sampleRate.toDouble()).roundToInt().coerceAtLeast(1)
        val config = resolveConvolverConfig(context, srInt) ?: return IrLoudnessState.NoFile
        if (!force) {
            val memLoudness = cachedIrLoudnessDb
            if (cachedIrFingerprint == config.spectrumFingerprint && memLoudness != null) {
                return IrLoudnessState.Ready(memLoudness)
            }
            val saved = getSavedLoudnessForFingerprint(context, config.baseFingerprint)
            if (saved != null) {
                return IrLoudnessState.Ready(saved)
            }
        } else {
            if (failedIrFingerprint == config.baseFingerprint) {
                failedIrFingerprint = null
            }
            if (cachedIrFingerprint == config.spectrumFingerprint) {
                cachedIrLoudnessDb = null
            }
            runCatching { loudnessCachePrefs(context).edit().remove(config.baseFingerprint).apply() }
        }
        scheduleBackgroundIrLoad(context.applicationContext, config, srInt, force = force)
        return IrLoudnessState.Analyzing
    }

    private fun scheduleBackgroundIrLoad(
        appContext: Context,
        config: ResolvedConvolverConfig,
        sampleRateInt: Int,
        force: Boolean = false,
    ) {
        desiredBgRequest = BgLoadRequest(config, sampleRateInt, force)
        if (!inFlightFingerprint.compareAndSet(null, config.spectrumFingerprint)) {
            return
        }
        bgComputeScope.launch {
            try {
                val info = IntArray(4)
                val advSetting = parseAdvImp(config.advImp)
                val imp = JdspImpResToolbox.ReadImpulseResponseToFloat(
                    config.fullPath,
                    sampleRateInt,
                    info,
                    config.convMode,
                    advSetting,
                )
                val convPrefs = PreferenceCache.getPreferences(appContext, Constants.PREF_CONVOLVER)
                val convolverEnabled = convPrefs.getBoolean(appContext.getString(R.string.key_convolver_enable), false)
                if (imp != null && info[1] > 0 && (info[0] == 1 || info[0] == 2 || info[0] == 4 || info[0] == 8)) {
                    failedIrFingerprint = null
                    updateIrSpectrum(appContext, imp, info[0], info[1], sampleRateInt, config.baseFingerprint)
                    if (convolverEnabled) {
                        recalculateFromPrefs(appContext, sampleRateInt.toDouble(), broadcast = true)
                    }
                } else {
                    failedIrFingerprint = config.baseFingerprint
                    appContext.sendLocalBroadcast(Intent(Constants.ACTION_CONVOLVER_ANALYSIS_UPDATED))
                    if (convolverEnabled) {
                        recalculateFromPrefs(appContext, sampleRateInt.toDouble(), broadcast = true)
                    }
                }
            } catch (ex: Exception) {
                failedIrFingerprint = config.baseFingerprint
                Timber.w(ex, "Background IR spectrum load failed")
                appContext.sendLocalBroadcast(Intent(Constants.ACTION_CONVOLVER_ANALYSIS_UPDATED))
                val convPrefs = PreferenceCache.getPreferences(appContext, Constants.PREF_CONVOLVER)
                if (convPrefs.getBoolean(appContext.getString(R.string.key_convolver_enable), false)) {
                    recalculateFromPrefs(appContext, sampleRateInt.toDouble(), broadcast = true)
                }
            } finally {
                val next = desiredBgRequest
                inFlightFingerprint.set(null)
                if (next != null && (next.config.spectrumFingerprint != config.spectrumFingerprint || (next.force && !force))) {
                    scheduleBackgroundIrLoad(appContext, next.config, next.sampleRateInt, force = next.force)
                }
            }
        }
    }

    fun getCachedIrChannels(context: Context, sampleRate: Int = 0): Int {
        val srInt = resolveEffectiveSampleRate(context, sampleRate.toDouble()).roundToInt().coerceAtLeast(1)
        val config = resolveConvolverConfig(context, srInt) ?: return 0
        if (cachedIrFingerprint == config.spectrumFingerprint && cachedIrChannels > 0) {
            return cachedIrChannels
        }
        return getSavedChannelsForFingerprint(context, config.baseFingerprint) ?: 0
    }

    fun updateIrSpectrum(
        context: Context,
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
        fingerprint: String? = null,
    ) {
        if (irFrames <= 0 || sampleRate <= 0) {
            clearIrSpectrum(context)
            return
        }
        val ambientBoostDb = if (irChannels == 8) getActivePaeAmbientBoostDb(context) else 0.0
        val ambientGainLinear = if (ambientBoostDb > 0.0) 10.0.pow(ambientBoostDb / 20.0) else 1.0
        val grid = PreampHeadroomCalculator.buildFrequencyGrid(sampleRate.toDouble())
        val analysis = PreampHeadroomCalculator.computeIrAnalysis(
            ir = ir,
            irChannels = irChannels,
            irFrames = irFrames,
            sampleRate = sampleRate,
            gridFreqs = grid,
            ambientGainLinear = ambientGainLinear,
        )
        val spectrum = analysis.spectrumLeftDb to analysis.spectrumRightDb
        val loudnessFloat = analysis.loudnessDb.toFloat()
        val baseFingerprint = fingerprint ?: resolveConvolverConfig(context, sampleRate)?.baseFingerprint.orEmpty()
        val effectiveSpectrumFingerprint = if (baseFingerprint.isNotEmpty()) {
            withAmbientSuffix(baseFingerprint, ambientBoostDb)
        } else {
            ""
        }
        cachedIrSpectrum = spectrum
        cachedIrLoudnessDb = if (loudnessFloat.isFinite()) loudnessFloat else 0f
        cachedIrChannels = irChannels
        cachedIrSampleRate = sampleRate
        cachedIrFingerprint = effectiveSpectrumFingerprint
        failedIrFingerprint = null
        if (baseFingerprint.isNotEmpty()) {
            writeDiskCache(context, spectrum, analysis.loudnessDb, sampleRate, effectiveSpectrumFingerprint)
            saveLoudnessForFingerprint(context, baseFingerprint, loudnessFloat)
            saveChannelsForFingerprint(context, baseFingerprint, irChannels)
        }
        context.sendLocalBroadcast(Intent(Constants.ACTION_CONVOLVER_ANALYSIS_UPDATED))
    }

    fun clearIrSpectrum(context: Context? = null) {
        cachedIrSpectrum = null
        cachedIrLoudnessDb = null
        cachedIrChannels = 0
        cachedIrSampleRate = 0
        cachedIrFingerprint = null
        context?.let { ctx ->
            runCatching { File(ctx.cacheDir, IR_CACHE_FILENAME).delete() }
            runCatching { File(ctx.cacheDir, LEGACY_IR_CACHE_V3_FILENAME).delete() }
            runCatching { File(ctx.cacheDir, LEGACY_IR_CACHE_FILENAME).delete() }
        }
    }

    private fun resolveEffectiveSampleRate(context: Context, sampleRate: Double): Double {
        val engineRate = (context.applicationContext as? MainApplication)?.engineSampleRate?.toDouble()
        return when {
            sampleRate.isFinite() && sampleRate > 0.0 -> sampleRate
            engineRate != null && engineRate.isFinite() && engineRate > 0.0 -> engineRate
            cachedIrSampleRate > 0 -> cachedIrSampleRate.toDouble()
            else -> 48000.0
        }
    }

    private fun getOrScheduleIrSpectrum(
        context: Context,
        convolverEnabled: Boolean,
        srInt: Int,
    ): Pair<Pair<DoubleArray, DoubleArray>?, Boolean> {
        if (!convolverEnabled) return null to false
        val config = resolveConvolverConfig(context, srInt) ?: return null to false
        val expectedFp = if (cachedIrChannels in 1..4 && cachedIrFingerprint == config.baseFingerprint) {
            config.baseFingerprint
        } else {
            config.spectrumFingerprint
        }
        val mem = cachedIrSpectrum
        if (mem != null &&
            cachedIrSampleRate == srInt &&
            cachedIrFingerprint == expectedFp &&
            mem.first.size == PreampHeadroomCalculator.DEFAULT_NUM_POINTS
        ) {
            return mem to false
        }
        val savedChannels = getSavedChannelsForFingerprint(context, config.baseFingerprint) ?: 0
        val diskFp = if (savedChannels in 1..4) config.baseFingerprint else config.spectrumFingerprint
        val fromDisk = loadDiskCacheIfMatching(context, diskFp, srInt)
        if (fromDisk != null) {
            return fromDisk to false
        }
        return if (failedIrFingerprint != config.baseFingerprint) {
            scheduleBackgroundIrLoad(context.applicationContext, config, srInt)
            null to true
        } else {
            null to false
        }
    }

    /**
     * Computes live preview safe preamp (dB) for the PEQ editor / LiveEQ sheet by combining
     * [livePeqBands], active Squig bands, and the active Convolver IR spectrum across the
     * audible band (20 Hz – 16 kHz).
     */
    fun previewSafePreampForPeq(
        context: Context,
        livePeqBands: List<ParametricEqBand>,
        sampleRate: Double = 0.0,
    ): Double {
        val mergedBands = ArrayList<ParametricEqBand>(livePeqBands.size + 16)
        mergedBands.addAll(livePeqBands)
        val squigPrefs = PreferenceCache.getPreferences(context, Constants.PREF_SQUIG)
        if (squigPrefs.getBoolean(context.getString(R.string.key_squig_peq_enable), false)) {
            val squigBands = ParametricEqBandList()
            squigBands.deserialize(
                squigPrefs.getString(context.getString(R.string.key_squig_peq_bands), Constants.DEFAULT_PEQ).orEmpty()
            )
            mergedBands.addAll(squigBands)
        }
        val convPrefs = PreferenceCache.getPreferences(context, Constants.PREF_CONVOLVER)
        val convolverEnabled = convPrefs.getBoolean(context.getString(R.string.key_convolver_enable), false)
        val sr = resolveEffectiveSampleRate(context, sampleRate)
        val srInt = sr.roundToInt().coerceAtLeast(1)
        val (irSpectrum, _) = getOrScheduleIrSpectrum(context, convolverEnabled, srInt)
        val headroom = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = mergedBands,
            irSpectrum = irSpectrum,
            sampleRate = sr,
            irSampleRate = if (irSpectrum != null) srInt.toDouble() else null,
            safetyMarginDb = 0.0,
        )
        return headroom.safePreampDb
    }

    fun recalculateAndMaybeApply(
        context: Context,
        peqEnabled: Boolean,
        peqBandsStr: String,
        squigEnabled: Boolean,
        squigBandsStr: String,
        convolverEnabled: Boolean,
        sampleRate: Double,
        forceAutoApply: Boolean = false,
        broadcast: Boolean = true,
    ): Float {
        ensureMigrated(context)
        val mergedBands = ParametricEqBandList()
        if (peqEnabled) {
            mergedBands.deserialize(peqBandsStr)
        }
        if (squigEnabled) {
            val squigBands = ParametricEqBandList()
            squigBands.deserialize(squigBandsStr)
            mergedBands.addAll(squigBands)
        }

        val sr = resolveEffectiveSampleRate(context, sampleRate)
        val srInt = sr.roundToInt().coerceAtLeast(1)
        val (irSpectrum, pendingBackgroundIr) = getOrScheduleIrSpectrum(context, convolverEnabled, srInt)

        val outputPrefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        if (pendingBackgroundIr && !forceAutoApply && outputPrefs.contains(KEY_SAFE_BASELINE)) {
            return getPreampDb(context)
        }

        val headroom = PreampHeadroomCalculator.computeCombinedHeadroom(
            peqBands = mergedBands,
            irSpectrum = irSpectrum,
            sampleRate = sr,
            irSampleRate = if (irSpectrum != null) srInt.toDouble() else null,
            safetyMarginDb = 0.0,
        )
        val newBaseline = roundTenth(headroom.safePreampDb.toFloat())
        val peakDb = headroom.peakDb.toFloat()

        val hasBaseline = outputPrefs.contains(KEY_SAFE_BASELINE)
        val prevBaseline = outputPrefs.getFloat(KEY_SAFE_BASELINE, 0f)
        val postGainKey = context.getString(R.string.key_output_postgain)
        val currentPreamp = getPreampDb(context)

        outputPrefs.edit()
            .putFloat(KEY_SAFE_BASELINE, newBaseline)
            .putFloat(KEY_PEAK_DB, peakDb)
            .apply()

        val effectivePreamp = PreampHeadroomCalculator.resolveAutoPreampDb(
            currentPreampDb = currentPreamp,
            prevBaselineDb = prevBaseline,
            hasPrevBaseline = hasBaseline,
            newBaselineDb = newBaseline,
            forceAutoApply = forceAutoApply,
        )
        if (abs(effectivePreamp - currentPreamp) >= 0.05f) {
            outputPrefs.edit().putFloat(postGainKey, effectivePreamp).apply()
            val peqPrefs = PreferenceCache.getPreferences(context, Constants.PREF_PEQ)
            peqPrefs.edit().putFloat(context.getString(R.string.key_peq_preamp), effectivePreamp).apply()
        }

        if (broadcast) {
            context.sendLocalBroadcast(Intent(Constants.ACTION_PREAMP_UPDATED))
        }
        return effectivePreamp
    }

    fun recalculateFromPrefs(
        context: Context,
        sampleRate: Double = 0.0,
        forceAutoApply: Boolean = false,
        broadcast: Boolean = true,
    ): Float {
        val peqPrefs = PreferenceCache.getPreferences(context, Constants.PREF_PEQ)
        val squigPrefs = PreferenceCache.getPreferences(context, Constants.PREF_SQUIG)
        val convPrefs = PreferenceCache.getPreferences(context, Constants.PREF_CONVOLVER)

        return recalculateAndMaybeApply(
            context = context,
            peqEnabled = peqPrefs.getBoolean(context.getString(R.string.key_peq_enable), false),
            peqBandsStr = peqPrefs.getString(context.getString(R.string.key_peq_bands), Constants.DEFAULT_PEQ).orEmpty(),
            squigEnabled = squigPrefs.getBoolean(context.getString(R.string.key_squig_peq_enable), false),
            squigBandsStr = squigPrefs.getString(context.getString(R.string.key_squig_peq_bands), Constants.DEFAULT_PEQ).orEmpty(),
            convolverEnabled = convPrefs.getBoolean(context.getString(R.string.key_convolver_enable), false),
            sampleRate = sampleRate,
            forceAutoApply = forceAutoApply,
            broadcast = broadcast,
        )
    }
}
