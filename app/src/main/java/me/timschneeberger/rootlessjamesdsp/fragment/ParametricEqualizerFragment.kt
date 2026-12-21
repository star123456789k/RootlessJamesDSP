package me.timschneeberger.rootlessjamesdsp.fragment

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.ParametricEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.fragment.LiveEqBottomSheet
import me.timschneeberger.rootlessjamesdsp.adapter.ParametricEqBandAdapter
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentParametricEqBinding
import me.timschneeberger.rootlessjamesdsp.interop.PreferenceCache
import me.timschneeberger.rootlessjamesdsp.model.ApoImportResult
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqFilterType
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.UnifiedPreampManager
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showInputAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showYesNoAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

class ParametricEqualizerFragment : Fragment() {
    private lateinit var binding: FragmentParametricEqBinding

    private val adapter: ParametricEqBandAdapter
        get() = binding.bandList.adapter as ParametricEqBandAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingBandSave = false
    private var pendingPreampSaveValue: Float? = null
    private val flushSavesRunnable = Runnable { flushPendingSaves() }
    private var surfaceClipping = false
    private var editorBandBackup: ParametricEqBand? = null
    private var editorBandUuid: UUID? = null
    private var editorPreviousFilterType: ParametricEqFilterType? = null
    private var isPopulatingEditor = false
    private var editorActive = false
        set(value) {
            field = value
            binding.add.isEnabled = !value
            binding.reset.isEnabled = !value
            binding.importFile.isEnabled = !value
            binding.exportFile.isEnabled = !value
            binding.editString.isEnabled = !value
            binding.liveEq?.isEnabled = !value && adapter.bands.isNotEmpty()
        }

    private val importFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            try {
                val text = requireContext().contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() } ?: return@registerForActivityResult
                val result = adapter.bands.fromApoString(text)

                save()
                flushPendingSaves()
                if (result.preampDb != 0.0) {
                    val importedPreamp = result.preampDb.toFloat()
                    val safe = UnifiedPreampManager.getSafeBaselineDb(requireContext())
                    if (importedPreamp < safe) {
                        UnifiedPreampManager.setPreampDb(requireContext(), importedPreamp, broadcast = true)
                    }
                }
                val currentPreamp = UnifiedPreampManager.getPreampDb(requireContext())
                binding.preampInput.setValueSilently(currentPreamp)
                binding.equalizerSurface.setBands(adapter.bands, currentPreamp.toDouble())
                updatePreampWarningState(currentPreamp)
                updateViewState()
                val msg = getString(R.string.peq_import_success, adapter.bands.size)
                var toast = msg
                if (result.skippedFilters > 0) {
                    toast += " (${result.skippedFilters} unsupported filters skipped)"
                }
                importWarnings(result)?.let { toast += "\n$it" }
                requireContext().toast(toast)
            } catch (e: Exception) {
                Timber.e(e, "Failed to import PEQ file")
                requireContext().toast(R.string.peq_import_error)
            }
        }

    private val exportFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            uri ?: return@registerForActivityResult
            try {
                val apoString = adapter.bands.toApoString(binding.preampInput.value.toDouble())
                requireContext().contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(apoString)
                }
                requireContext().toast(R.string.peq_export_success)
            } catch (e: Exception) {
                Timber.e(e, "Failed to export PEQ file")
                requireContext().toast("Export failed: ${e.message}")
            }
        }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    activity?.finish()
                    startActivity(Intent(requireContext(), ParametricEqualizerActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                    })
                }
                Constants.ACTION_PREAMP_UPDATED -> {
                    if (::binding.isInitialized) {
                        val preamp = UnifiedPreampManager.getPreampDb(requireContext())
                        binding.preampInput.setValueSilently(preamp)
                        binding.equalizerSurface.setPreampDb(preamp.toDouble())
                        updatePreampWarningState(preamp)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requireContext().registerLocalReceiver(
            broadcastReceiver,
            IntentFilter().apply {
                addAction(Constants.ACTION_PRESET_LOADED)
                addAction(Constants.ACTION_PREAMP_UPDATED)
            },
        )
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        flushPendingSaves()
        requireContext().unregisterLocalReceiver(broadcastReceiver)
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentParametricEqBinding.inflate(layoutInflater, container, false)

        binding.previewCard.setOnClickListener {
            if (resources.configuration.orientation != ORIENTATION_LANDSCAPE) {
                val newState = !binding.equalizerSurface.isVisible
                collapsePreview(newState)
            }
        }

        binding.reset.setOnClickListener {
            requireContext().showYesNoAlert(
                R.string.peq_reset_confirm_title,
                R.string.peq_reset_confirm,
            ) {
                if (it) {
                    adapter.bands.deserialize(Constants.DEFAULT_PEQ)
                    editorDiscard()
                    save()
                    flushPendingSaves()
                    val preamp = UnifiedPreampManager.getPreampDb(requireContext())
                    binding.preampInput.setValueSilently(preamp)
                    binding.equalizerSurface.setBands(adapter.bands, preamp.toDouble())
                    updatePreampWarningState(preamp)
                    updateViewState()
                }
            }
        }

        binding.editString.setOnClickListener {
            requireContext().showInputAlert(
                layoutInflater,
                R.string.peq_edit_as_string,
                R.string.peq_edit_hint,
                adapter.bands.toApoString(binding.preampInput.value.toDouble()),
                false,
                null
            ) {
                it?.let { text ->
                    val result = adapter.bands.fromApoString(text)
                    save()
                    flushPendingSaves()
                    if (result.preampDb != 0.0) {
                        val importedPreamp = result.preampDb.toFloat()
                        val safe = UnifiedPreampManager.getSafeBaselineDb(requireContext())
                        if (importedPreamp < safe) {
                            UnifiedPreampManager.setPreampDb(requireContext(), importedPreamp, broadcast = true)
                        }
                    }
                    val currentPreamp = UnifiedPreampManager.getPreampDb(requireContext())
                    binding.preampInput.setValueSilently(currentPreamp)
                    binding.equalizerSurface.setBands(adapter.bands, currentPreamp.toDouble())
                    updatePreampWarningState(currentPreamp)
                    importWarnings(result)?.let { msg -> requireContext().toast(msg) }
                } ?: save()
            }
        }

        binding.add.setOnClickListener {
            if (editorActive) return@setOnClickListener

            // Limit to 64 bands maximum (PEQ_MAX_BANDS in native code)
            if (adapter.bands.size >= 64) {
                requireContext().toast(R.string.peq_max_bands_reached)
                return@setOnClickListener
            }

            editorBandBackup = null
            editorBandUuid = null
            editorActive = true

            isPopulatingEditor = true
            editorPreviousFilterType = ParametricEqFilterType.PEAKING
            setFilterTypeSelection(ParametricEqFilterType.PEAKING)
            setChannelSelection(ParametricEqChannel.LEFT_RIGHT)
            updateEditorInputsVisibility()
            binding.freqInput.setValueSilently(1000f)
            binding.gainInput.setValueSilently(0f)
            binding.qInput.setValueSilently(1.41f)
            isPopulatingEditor = false
            editorApply()
            updateViewState()
        }

        binding.importFile.setOnClickListener {
            importFileLauncher.launch(arrayOf("text/plain", "text/*"))
        }

        binding.exportFile.setOnClickListener {
            exportFileLauncher.launch("parametric_eq.txt")
        }

        // Live EQ — открытие bottom sheet с интерактивными слайдерами для настройки полос
        binding.liveEq?.setOnClickListener {
            var sheet: LiveEqBottomSheet? = null
            val liveSheet = LiveEqBottomSheet.newInstance(
                bands = adapter.bands,
                preampDb = binding.preampInput.value.toDouble(),
                onLiveUpdate = { bands ->
                    binding.equalizerSurface.setBands(bands, binding.preampInput.value.toDouble())
                },
                onCommit = {
                    // Изменённые полосы уже записаны в adapter.bands через ссылку;
                    // обновляем UI и сохраняем
                    if (isAdded && view != null) {
                        save()
                        flushPendingSaves()
                        val preamp = UnifiedPreampManager.getPreampDb(requireContext())
                        binding.preampInput.setValueSilently(preamp)
                        binding.equalizerSurface.setBands(adapter.bands, preamp.toDouble())
                        updatePreampWarningState(preamp)
                        sheet?.updatePreampFromExternal(preamp.toDouble())
                        updateViewState()
                    }
                },
                onPreampUpdate = { db ->
                    if (isAdded && view != null) {
                        val valueDb = db.toFloat()
                        binding.preampInput.setValueSilently(valueDb)
                        binding.equalizerSurface.setPreampDb(valueDb.toDouble())
                        UnifiedPreampManager.setPreampDb(requireContext(), valueDb, broadcast = true)
                        updatePreampWarningState(valueDb)
                    }
                },
                computeAutoPreamp = { liveBands ->
                    UnifiedPreampManager.previewSafePreampForPeq(
                        requireContext(),
                        liveBands,
                        outputSampleRate(),
                    )
                },
            )
            sheet = liveSheet
            liveSheet.show(parentFragmentManager, "live_eq")
        }

        binding.freqInput.setOnValueChangedListener { editorApply() }
        binding.gainInput.setOnValueChangedListener { editorApply() }
        binding.qInput.setOnValueChangedListener { editorApply() }

        // Filter type spinner
        val filterTypeLabels = ParametricEqFilterType.entries.map { type ->
            when (type) {
                ParametricEqFilterType.PEAKING -> getString(R.string.peq_filter_type_peaking)
                ParametricEqFilterType.LOW_SHELF -> getString(R.string.peq_filter_type_low_shelf)
                ParametricEqFilterType.HIGH_SHELF -> getString(R.string.peq_filter_type_high_shelf)
                ParametricEqFilterType.LOW_PASS -> getString(R.string.peq_filter_type_low_pass)
                ParametricEqFilterType.HIGH_PASS -> getString(R.string.peq_filter_type_high_pass)
                ParametricEqFilterType.BAND_PASS -> getString(R.string.peq_filter_type_band_pass)
                ParametricEqFilterType.NOTCH -> getString(R.string.peq_filter_type_notch)
                ParametricEqFilterType.ALL_PASS -> getString(R.string.peq_filter_type_all_pass)
                ParametricEqFilterType.PREAMP -> getString(R.string.peq_filter_type_preamp)
            }
        }
        binding.filterTypeSpinner.adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, filterTypeLabels
        )
        binding.filterTypeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateEditorInputsVisibility()
                editorApply()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        binding.channelModeGroup.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) editorApply()
        }

        binding.freqInput.customStepScale = { value: Float, _: Boolean ->
            when (value) {
                in 0f..400f -> 10f
                in 400f..600f -> 20f
                in 600f..1000f -> 50f
                in 1000f..5000f -> 100f
                in 5000f..Float.MAX_VALUE -> 500f
                else -> 10f
            }
        }

        binding.qInput.customStepScale = { value: Float, _: Boolean ->
            when (value) {
                in 0f..1f -> 0.05f
                in 1f..5f -> 0.1f
                in 5f..10f -> 0.5f
                in 10f..Float.MAX_VALUE -> 1f
                else -> 0.1f
            }
        }

        binding.confirm.setOnClickListener {
            editorSave()
        }

        binding.cancel.setOnClickListener {
            editorDiscard()
        }

        // Preamp listener
        binding.preampInput.setOnValueChangedListener {
            binding.equalizerSurface.setPreampDb(binding.preampInput.value.toDouble())
            savePreamp()
        }
        binding.preampWarning.setOnClickListener {
            val safe = UnifiedPreampManager.getSafeBaselineDb(requireContext())
            binding.preampInput.setValueSilently(safe)
            binding.equalizerSurface.setPreampDb(safe.toDouble())
            UnifiedPreampManager.setPreampDb(requireContext(), safe, broadcast = true)
            updatePreampWarningState(safe)
        }

        // Load band data
        binding.bandList.layoutManager = LinearLayoutManager(requireContext())
        loadBands(savedInstanceState)

        updateViewState()
        return binding.root
    }

    private fun loadBands(savedInstanceState: Bundle?) {
        val bands = ParametricEqBandList()
        val prefs = PreferenceCache.getPreferences(requireContext(), Constants.PREF_PEQ)
        val dataSaved = savedInstanceState?.getBundle(STATE_BANDS)
        if (dataSaved != null) {
            bands.fromBundle(dataSaved)
        } else {
            val bandString = prefs.getString(getString(R.string.key_peq_bands), Constants.DEFAULT_PEQ)
                ?: Constants.DEFAULT_PEQ
            bands.deserialize(bandString)
        }

        // Load unified preamp
        val preampDb = UnifiedPreampManager.getPreampDb(requireContext())
        binding.preampInput.setValueSilently(preampDb)
        binding.equalizerSurface.setBands(bands, preampDb.toDouble())
        setupClippingCallback()
        updatePreampWarningState(preampDb)

        binding.bandList.adapter = ParametricEqBandAdapter(bands).apply {
            onItemsChanged = {
                save()
                val currentPreamp = UnifiedPreampManager.getPreampDb(requireContext())
                binding.equalizerSurface.setBands(it.bands, currentPreamp.toDouble())
                updateViewState()
            }

            onItemClicked = { band: ParametricEqBand, _: Int ->
                editorBandBackup = band
                editorBandUuid = band.uuid
                editorActive = true

                isPopulatingEditor = true
                editorPreviousFilterType = band.filterType
                setFilterTypeSelection(band.filterType)
                setChannelSelection(band.channel)
                updateEditorInputsVisibility()
                binding.freqInput.setValueSilently(band.frequency.toFloat())
                val isCutoff = band.filterType == ParametricEqFilterType.LOW_PASS ||
                    band.filterType == ParametricEqFilterType.HIGH_PASS
                val displayGain = if (isCutoff) {
                    val effectiveSlope = if (band.gain < 6.0) 48.0 else band.gain.coerceIn(6.0, 96.0)
                    ((effectiveSlope / 12.0).roundToInt().coerceIn(1, 8) * 12).toFloat()
                } else {
                    band.gain.toFloat()
                }
                binding.gainInput.setValueSilently(displayGain)
                binding.qInput.setValueSilently(band.q.toFloat())
                isPopulatingEditor = false
                updateViewState()
            }
        }
    }

    private fun setupClippingCallback() {
        binding.equalizerSurface.onClippingChanged = { isClipping ->
            surfaceClipping = isClipping
            updatePreampWarningState()
        }
    }

    private fun updatePreampWarningState(currentDb: Float = binding.preampInput.value) {
        if (!::binding.isInitialized) return
        val ctx = context ?: return
        val safeBaselineDb = UnifiedPreampManager.getSafeBaselineDb(ctx)
        val exceedsBaseline = UnifiedPreampManager.isExceedingSafeBaseline(currentDb, safeBaselineDb)
        val showWarning = exceedsBaseline

        val inputLayout = binding.preampInput
            .findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.inputLayout)
        if (showWarning) {
            inputLayout.boxBackgroundColor = android.graphics.Color.parseColor("#33FF0000")
        } else {
            inputLayout.boxBackgroundColor = android.graphics.Color.TRANSPARENT
        }

        if (exceedsBaseline) {
            binding.preampWarning.text = getString(R.string.peq_preamp_warning, safeBaselineDb)
            binding.preampWarning.isVisible = true
        } else {
            binding.preampWarning.isVisible = false
        }
    }

    private fun getSelectedFilterType(): ParametricEqFilterType {
        val pos = binding.filterTypeSpinner.selectedItemPosition
        return ParametricEqFilterType.entries.getOrElse(pos) { ParametricEqFilterType.PEAKING }
    }

    private fun setFilterTypeSelection(type: ParametricEqFilterType) {
        binding.filterTypeSpinner.setSelection(type.ordinal)
    }

    /**
     * Show/hide and configure editor inputs for the selected filter type.
     * Preamp hides frequency and Q; Low-Pass / High-Pass switches gainInput to slope (12..96 dB/oct, step 12).
     */
    private fun updateEditorInputsVisibility() {
        val prevType = editorPreviousFilterType
        val type = getSelectedFilterType()
        editorPreviousFilterType = type
        val flatGain = type.isFlatGain
        val wasCutoff = prevType == ParametricEqFilterType.LOW_PASS || prevType == ParametricEqFilterType.HIGH_PASS
        val isCutoff = type == ParametricEqFilterType.LOW_PASS || type == ParametricEqFilterType.HIGH_PASS
        binding.freqInput.visibility = if (flatGain) View.GONE else View.VISIBLE
        binding.qInput.visibility = if (flatGain) View.GONE else View.VISIBLE

        val prevPopulating = isPopulatingEditor
        isPopulatingEditor = true
        if (isCutoff) {
            val currentVal = binding.gainInput.value
            binding.gainInput.max = 96f
            binding.gainInput.min = 12f
            binding.gainInput.step = 12f
            binding.gainInput.precision = 0
            binding.gainInput.suffixText = "dB/oct"
            binding.gainInput.hintText = "Slope"
            binding.gainInput.helperText = "12 – 96 dB/oct"
            if (!wasCutoff || currentVal < 12f) {
                binding.gainInput.setValueSilently(48f)
            } else {
                val snapped = ((currentVal / 12f).roundToInt().coerceIn(1, 8) * 12).toFloat()
                if (snapped != currentVal) {
                    binding.gainInput.setValueSilently(snapped)
                }
            }
        } else {
            val currentVal = binding.gainInput.value
            binding.gainInput.min = -30f
            binding.gainInput.max = 30f
            binding.gainInput.step = 0.5f
            binding.gainInput.precision = 2
            binding.gainInput.suffixText = "dB"
            binding.gainInput.hintText = getString(R.string.peq_gain)
            binding.gainInput.helperText = getString(R.string.peq_gain_range)
            if (wasCutoff || currentVal > 30f) {
                binding.gainInput.setValueSilently(0f)
            }
        }
        isPopulatingEditor = prevPopulating
    }

    private fun getSelectedChannel(): ParametricEqChannel {
        return when (binding.channelModeGroup.checkedButtonId) {
            R.id.channel_left -> ParametricEqChannel.LEFT
            R.id.channel_right -> ParametricEqChannel.RIGHT
            else -> ParametricEqChannel.LEFT_RIGHT
        }
    }

    private fun setChannelSelection(channel: ParametricEqChannel) {
        val buttonId = when (channel) {
            ParametricEqChannel.LEFT_RIGHT -> R.id.channel_both
            ParametricEqChannel.LEFT -> R.id.channel_left
            ParametricEqChannel.RIGHT -> R.id.channel_right
        }
        binding.channelModeGroup.check(buttonId)
    }

    private fun updateViewState() {
        val empty = adapter.bands.isEmpty()
        binding.emptyView.isVisible = empty && !editorActive
        binding.bandList.isVisible = !empty && !editorActive
        binding.bandEdit.isVisible = editorActive
        binding.bandDetailContextButtons.visibility = if (editorActive) View.VISIBLE else View.INVISIBLE
        binding.editCardTitle.text = getString(if (editorActive) R.string.peq_band_editor else R.string.peq_band_list)
        binding.liveEq?.isEnabled = !empty && !editorActive
    }

    override fun onStop() {
        if (editorActive) {
            Timber.d("onStop: discarding unsaved changes")
            editorDiscard()
        }
        flushPendingSaves()
        super.onStop()
    }

    private fun editorCanSave(): Boolean {
        val gainValid = binding.gainInput.isCurrentValueValid()
        if (getSelectedFilterType().isFlatGain) {
            return gainValid
        }
        val freqValid = binding.freqInput.isCurrentValueValid()
        val qValid = binding.qInput.isCurrentValueValid()
        return freqValid && gainValid && qValid
    }

    private fun editorApply() {
        if (isPopulatingEditor) return
        if (editorCanSave()) {
            val uuid = editorBandUuid
            val freq = binding.freqInput.value.toDouble()
            val gain = binding.gainInput.value.toDouble()
            val q = binding.qInput.value.toDouble()
            val filterType = getSelectedFilterType()
            val channel = getSelectedChannel()

            if (uuid == null) {
                val band = ParametricEqBand(freq, gain, q, filterType, channel)
                adapter.bands.add(band)
                editorBandUuid = band.uuid
                Timber.d("editorApply: tracking new band $editorBandUuid for $freq Hz $gain dB Q$q $filterType $channel")
            } else {
                Timber.d("editorApply: modifying band $editorBandUuid")
                val index = adapter.bands.indexOfFirst { it.uuid == uuid }
                if (index < 0)
                    Timber.e("editorApply: failed to find matching band UUID")
                else
                    adapter.bands[index] = ParametricEqBand(freq, gain, q, filterType, channel, uuid)
            }
        }
    }

    private fun editorDiscard() {
        val uuid = editorBandUuid
        if (editorBandBackup != null && uuid != null) {
            Timber.d("editorDiscard: reverting modifications to band $uuid")
            val index = adapter.bands.indexOfFirst { it.uuid == uuid }
            if (index < 0)
                Timber.e("editorDiscard: failed to find matching band UUID")
            else
                adapter.bands[index] = editorBandBackup
        } else if (uuid != null) {
            Timber.d("editorDiscard: reverting addition of band $uuid")
            adapter.bands.removeAll { it.uuid == uuid }
        }

        editorBandBackup = null
        editorBandUuid = null
        editorPreviousFilterType = null
        editorActive = false
        updateViewState()
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun editorSave() {
        if (!editorCanSave()) {
            requireContext().showYesNoAlert(
                R.string.peq_discard_changes_title,
                R.string.peq_discard_changes
            ) {
                if (it) {
                    editorDiscard()
                }
            }
            return
        }

        Timber.d("editorSave: confirming changes to band $editorBandUuid")
        val savedUuid = editorBandUuid
        editorBandBackup = null
        editorBandUuid = null
        editorPreviousFilterType = null
        editorActive = false

        adapter.notifyDataSetChanged()
        updateViewState()

        // Warn once per confirmed band when it is near instability; do not block saving
        savedUuid?.let { uuid ->
            adapter.bands.firstOrNull { it.uuid == uuid }?.let { band ->
                if (!BiquadUtils.isBandStable(band, outputSampleRate()))
                    requireContext().toast(R.string.peq_stability_warning_single)
            }
        }
    }

    /** Best-effort output sample rate for stability checks; prefers live engine rate, else 48 kHz. */
    private fun outputSampleRate(): Double {
        val engineRate = (context?.applicationContext as? MainApplication)?.engineSampleRate?.toDouble()
        if (engineRate != null && engineRate.isFinite() && engineRate > 0.0) {
            return engineRate
        }
        val audioManager = requireContext().getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return 48000.0
        return AudioSampleRateDetector.getActiveOutputSampleRate(audioManager).toDouble()
    }

    /** Warning lines for an imported band list; null when nothing to report. */
    private fun importWarnings(result: ApoImportResult): String? {
        val lines = mutableListOf<String>()
        if (result.problematicFilters > 0)
            lines += getString(R.string.peq_import_invalid_params, result.problematicFilters)
        val unstable = adapter.bands.count { !BiquadUtils.isBandStable(it, outputSampleRate()) }
        if (unstable > 0)
            lines += getString(R.string.peq_stability_warning, unstable)
        return if (lines.isEmpty()) null else lines.joinToString("\n")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (newConfig.orientation == ORIENTATION_LANDSCAPE) {
            collapsePreview(false)
        }
        super.onConfigurationChanged(newConfig)
    }

    private fun collapsePreview(collapsed: Boolean) {
        binding.equalizerSurface.isVisible = collapsed
        binding.previewTitle.text =
            getString(if (collapsed) R.string.peq_preview else R.string.peq_preview_collapsed)
    }

    private fun save() {
        pendingBandSave = true
        scheduleDebouncedSave()
    }

    private fun savePreamp() {
        pendingPreampSaveValue = binding.preampInput.value
        updatePreampWarningState(binding.preampInput.value)
        scheduleDebouncedSave()
    }

    private fun scheduleDebouncedSave() {
        mainHandler.removeCallbacks(flushSavesRunnable)
        mainHandler.postDelayed(flushSavesRunnable, 50L)
    }

    private fun flushPendingSaves() {
        mainHandler.removeCallbacks(flushSavesRunnable)
        val ctx = context ?: return
        val hadBandSave = pendingBandSave
        val pendingPreamp = pendingPreampSaveValue
        pendingBandSave = false
        pendingPreampSaveValue = null
        if (!hadBandSave && pendingPreamp == null) return

        if (hadBandSave) {
            PreferenceCache.getPreferences(ctx, Constants.PREF_PEQ)
                .edit()
                .putString(ctx.getString(R.string.key_peq_bands), adapter.bands.serialize())
                .apply()
            val updatedPreamp = UnifiedPreampManager.recalculateFromPrefs(
                ctx,
                outputSampleRate(),
                broadcast = true,
            )
            if (pendingPreamp == null && ::binding.isInitialized) {
                binding.preampInput.setValueSilently(updatedPreamp)
                binding.equalizerSurface.setPreampDb(updatedPreamp.toDouble())
                updatePreampWarningState(updatedPreamp)
            }
            ctx.sendLocalBroadcast(Intent(Constants.ACTION_PARAMETRIC_EQ_CHANGED))
        }
        if (pendingPreamp != null) {
            UnifiedPreampManager.setPreampDb(ctx, pendingPreamp, broadcast = true)
            if (::binding.isInitialized) {
                updatePreampWarningState(pendingPreamp)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (editorActive)
            editorDiscard()

        super.onSaveInstanceState(outState)
    }

    companion object {
        const val STATE_BANDS = "bands"

        fun newInstance(): ParametricEqualizerFragment {
            return ParametricEqualizerFragment()
        }
    }
}
