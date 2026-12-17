package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.PreferenceCache
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Single source of truth for the unified preamp (canonical storage in
 * [Constants.PREF_OUTPUT] / `key_output_postgain`), safe headroom baseline
 * computed from active PEQ (+ Squig) bands plus a fixed safety margin
 * ([PreampHeadroomCalculator.SAFETY_MARGIN_DB]), and bidirectional
 * synchronization with the PEQ screen.
 */
object UnifiedPreampManager {
    const val MIN_PREAMP_DB = -30.0f
    const val MAX_PREAMP_DB = 15.0f
    const val KEY_SAFE_BASELINE = "preamp_safe_baseline"
    const val KEY_PEAK_DB = "preamp_peak_db"
    private const val KEY_MIGRATED = "preamp_migrated_v2"
    private const val LEGACY_IR_CACHE_FILENAME = "preamp_ir_spectrum_v2.bin"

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
            // Only broadcast ACTION_PREAMP_UPDATED: listeners update post-gain and UI directly
            // without triggering a full DSP preference re-sync.
            context.sendLocalBroadcast(Intent(Constants.ACTION_PREAMP_UPDATED))
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun updateIrSpectrum(
        context: Context,
        ir: FloatArray,
        irChannels: Int,
        irFrames: Int,
        sampleRate: Int,
        fingerprint: String? = null,
    ) {
        // Headroom is computed from PEQ (+ Squig) bands plus a fixed safety margin;
        // pre-normalized BRIRs do not require IR FFT analysis or disk caching.
    }

    fun clearIrSpectrum(context: Context? = null) {
        context?.let { ctx ->
            runCatching { File(ctx.cacheDir, LEGACY_IR_CACHE_FILENAME).delete() }
        }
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

        val engineRate = (context.applicationContext as? MainApplication)?.engineSampleRate?.toDouble()
        val sr = when {
            sampleRate.isFinite() && sampleRate > 0.0 -> sampleRate
            engineRate != null && engineRate.isFinite() && engineRate > 0.0 -> engineRate
            else -> 48000.0
        }

        val safetyMarginDb = if (peqEnabled || squigEnabled || convolverEnabled) {
            PreampHeadroomCalculator.SAFETY_MARGIN_DB
        } else {
            0.0
        }

        val headroom = PreampHeadroomCalculator.computePeqHeadroom(
            peqBands = mergedBands,
            sampleRate = sr,
            safetyMarginDb = safetyMarginDb,
        )
        val newBaseline = roundTenth(headroom.safePreampDb.toFloat())
        val peakDb = headroom.peakDb.toFloat()

        val outputPrefs = PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT)
        val hasBaseline = outputPrefs.contains(KEY_SAFE_BASELINE)
        val prevBaseline = outputPrefs.getFloat(KEY_SAFE_BASELINE, 0f)
        val postGainKey = context.getString(R.string.key_output_postgain)
        val currentPreamp = getPreampDb(context)

        outputPrefs.edit()
            .putFloat(KEY_SAFE_BASELINE, newBaseline)
            .putFloat(KEY_PEAK_DB, peakDb)
            .apply()

        val shouldAutoApply = forceAutoApply ||
            if (!hasBaseline) {
                currentPreamp == 0f || newBaseline < currentPreamp - 0.05f
            } else {
                // Auto-apply if the user was tracking the previous baseline, OR if the new
                // baseline became stricter than both the previous baseline and current preamp.
                // Never raise a manually lowered (safer) preamp.
                val trackingPrevBaseline = abs(currentPreamp - prevBaseline) < 0.05f &&
                    abs(newBaseline - prevBaseline) >= 0.05f
                val becameStricterThanCurrent = newBaseline < prevBaseline - 0.05f &&
                    newBaseline < currentPreamp - 0.05f
                trackingPrevBaseline || becameStricterThanCurrent
            }

        val effectivePreamp = if (shouldAutoApply) {
            outputPrefs.edit().putFloat(postGainKey, newBaseline).apply()
            val peqPrefs = PreferenceCache.getPreferences(context, Constants.PREF_PEQ)
            peqPrefs.edit().putFloat(context.getString(R.string.key_peq_preamp), newBaseline).apply()
            newBaseline
        } else {
            currentPreamp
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
