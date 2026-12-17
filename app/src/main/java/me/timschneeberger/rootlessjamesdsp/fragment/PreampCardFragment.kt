package me.timschneeberger.rootlessjamesdsp.fragment

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.google.android.material.slider.Slider
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentPreampCardBinding
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.UnifiedPreampManager
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import java.util.Locale

class PreampCardFragment : Fragment() {
    private var _binding: FragmentPreampCardBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isUpdatingSlider = false
    private var isTrackingTouch = false
    private var pendingPreampDb: Float? = null

    private var defaultThumbTint: ColorStateList? = null
    private var defaultTrackActiveTint: ColorStateList? = null
    private var defaultValueColors: ColorStateList? = null
    private var defaultStatusColors: ColorStateList? = null

    private val writeRunnable = Runnable {
        val ctx = context ?: return@Runnable
        val pending = pendingPreampDb ?: return@Runnable
        pendingPreampDb = null
        UnifiedPreampManager.setPreampDb(ctx, pending, broadcast = true)
    }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (_binding == null || !isAdded) return
            when (intent?.action) {
                Constants.ACTION_PREAMP_UPDATED,
                Constants.ACTION_PARAMETRIC_EQ_CHANGED,
                Constants.ACTION_SQUIG_PEQ_CHANGED,
                Constants.ACTION_PRESET_LOADED,
                Constants.ACTION_PREFERENCES_UPDATED -> refreshFromPrefs()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentPreampCardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        defaultThumbTint = binding.preampSlider.thumbTintList
        defaultTrackActiveTint = binding.preampSlider.trackActiveTintList
        defaultValueColors = binding.preampValue.textColors
        defaultStatusColors = binding.preampStatus.textColors

        binding.preampSlider.setLabelFormatter { value ->
            val snapped = UnifiedPreampManager.roundTenth(value)
            String.format(Locale.US, "%+.1f dB", snapped)
        }

        binding.preampSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isUpdatingSlider) return@addOnChangeListener
            val snapped = UnifiedPreampManager.roundTenth(value)
            updateUiState(snapped, UnifiedPreampManager.getSafeBaselineDb(requireContext()), UnifiedPreampManager.getPeakDb(requireContext()))
            scheduleWrite(snapped)
        }

        binding.preampSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isTrackingTouch = true
            }
            override fun onStopTrackingTouch(slider: Slider) {
                isTrackingTouch = false
                flushPendingWrite()
            }
        })

        binding.preampStatus.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val safe = UnifiedPreampManager.getSafeBaselineDb(ctx)
            val current = UnifiedPreampManager.getPreampDb(ctx)
            if (UnifiedPreampManager.isExceedingSafeBaseline(current, safe)) {
                mainHandler.removeCallbacks(writeRunnable)
                pendingPreampDb = null
                UnifiedPreampManager.setPreampDb(ctx, safe, broadcast = true)
                refreshFromPrefs()
            }
        }

        requireContext().registerLocalReceiver(
            broadcastReceiver,
            IntentFilter().apply {
                addAction(Constants.ACTION_PREAMP_UPDATED)
                addAction(Constants.ACTION_PARAMETRIC_EQ_CHANGED)
                addAction(Constants.ACTION_SQUIG_PEQ_CHANGED)
                addAction(Constants.ACTION_PRESET_LOADED)
                addAction(Constants.ACTION_PREFERENCES_UPDATED)
            },
        )
        refreshFromPrefs()
    }

    override fun onResume() {
        super.onResume()
        refreshFromPrefs()
    }

    override fun onDestroyView() {
        flushPendingWrite()
        context?.unregisterLocalReceiver(broadcastReceiver)
        _binding = null
        super.onDestroyView()
    }

    private fun scheduleWrite(valueDb: Float) {
        pendingPreampDb = valueDb
        mainHandler.removeCallbacks(writeRunnable)
        mainHandler.postDelayed(writeRunnable, WRITE_DEBOUNCE_MS)
    }

    private fun flushPendingWrite() {
        mainHandler.removeCallbacks(writeRunnable)
        val ctx = context ?: return
        val pending = pendingPreampDb ?: return
        pendingPreampDb = null
        UnifiedPreampManager.setPreampDb(ctx, pending, broadcast = true)
    }

    private fun refreshFromPrefs() {
        val ctx = context ?: return
        if (_binding == null) return
        val current = pendingPreampDb ?: UnifiedPreampManager.getPreampDb(ctx)
        val safe = UnifiedPreampManager.getSafeBaselineDb(ctx)
        val peak = UnifiedPreampManager.getPeakDb(ctx)

        if (!isTrackingTouch) {
            isUpdatingSlider = true
            binding.preampSlider.value = current.coerceIn(UnifiedPreampManager.MIN_PREAMP_DB, UnifiedPreampManager.MAX_PREAMP_DB)
            isUpdatingSlider = false
        }
        updateUiState(current, safe, peak)
    }

    private fun updateUiState(currentDb: Float, safeBaselineDb: Float, peakDb: Float) {
        val b = _binding ?: return
        b.preampValue.text = String.format(Locale.US, "%+.1f dB", currentDb)

        val warning = UnifiedPreampManager.isExceedingSafeBaseline(currentDb, safeBaselineDb)
        if (warning) {
            val redTint = ColorStateList.valueOf(WARNING_RED)
            b.preampSlider.thumbTintList = redTint
            b.preampSlider.trackActiveTintList = redTint
            b.preampValue.setTextColor(WARNING_RED)
            b.preampStatus.setTextColor(WARNING_RED)
            b.preampStatus.text = getString(R.string.preamp_clipping_warning, safeBaselineDb)
            b.preampStatus.isClickable = true
        } else {
            defaultThumbTint?.let { b.preampSlider.thumbTintList = it }
            defaultTrackActiveTint?.let { b.preampSlider.trackActiveTintList = it }
            defaultValueColors?.let { b.preampValue.setTextColor(it) }
            defaultStatusColors?.let { b.preampStatus.setTextColor(it) }
            b.preampStatus.text = when {
                peakDb > 0.05f -> getString(R.string.preamp_safe_baseline, safeBaselineDb, peakDb)
                safeBaselineDb < -0.05f -> getString(R.string.preamp_safe_baseline_margin, safeBaselineDb)
                else -> getString(R.string.preamp_safe_baseline_flat)
            }
            b.preampStatus.isClickable = false
        }
    }

    companion object {
        private const val WRITE_DEBOUNCE_MS = 40L
        private val WARNING_RED = Color.parseColor("#D32F2F")

        fun newInstance(): PreampCardFragment = PreampCardFragment()
    }
}
