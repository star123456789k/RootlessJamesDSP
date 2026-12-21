package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.audio.ProcessingMode
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentDspBinding
import me.timschneeberger.rootlessjamesdsp.interop.PreferenceCache
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private lateinit var binding: FragmentDspBinding
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    /** Primary effect cards pinned at top in fixed order: Output Control, PEQ, Convolver, LiveProg. */
    private val primaryCards = mutableListOf<EffectCard>()
    /** Additional effect cards hidden under the "More" toggle until expanded. */
    private val secondaryCards = mutableListOf<EffectCard>()
    /** Non-effect cards pinned above all effect cards (notices, device profiles). */
    private var pinnedCards = emptyList<View>()
    private val registeredPrefNames = mutableSetOf<String>()
    private var isMoreExpanded = false
    private var secondaryFragmentsAttached = false

    private val primaryEffectOrder = listOf(
        R.id.card_output_control,
        R.id.card_peq,
        R.id.card_convolver,
        R.id.card_liveprog,
    )

    /** Maps the inner card id (FragmentContainerView) to its prefs file and enable key. */
    private val effectCardSpecs = listOf(
        Triple(R.id.card_compressor, Constants.PREF_COMPANDER, R.string.key_compander_enable),
        Triple(R.id.card_bass, Constants.PREF_BASS, R.string.key_bass_enable),
        Triple(R.id.card_eq, Constants.PREF_EQ, R.string.key_eq_enable),
        Triple(R.id.card_peq, Constants.PREF_PEQ, R.string.key_peq_enable),
        Triple(R.id.card_dynamiceq, Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_enable),
        Triple(R.id.card_squig, Constants.PREF_SQUIG, R.string.key_squig_enable),
        Triple(R.id.card_nosr2r, Constants.PREF_NOSR2R, R.string.key_nosr2r_enable),
        Triple(R.id.card_geq, Constants.PREF_GEQ, R.string.key_geq_enable),
        Triple(R.id.card_ddc, Constants.PREF_DDC, R.string.key_ddc_enable),
        Triple(R.id.card_convolver, Constants.PREF_CONVOLVER, R.string.key_convolver_enable),
        Triple(R.id.card_liveprog, Constants.PREF_LIVEPROG, R.string.key_liveprog_enable),
        Triple(R.id.card_tube, Constants.PREF_TUBE, R.string.key_tube_enable),
        Triple(R.id.card_harmonic_expander, Constants.PREF_HARMONIC_EXPANDER, R.string.key_harmonic_expander_enable),
        Triple(R.id.card_subharmonic_expander, Constants.PREF_SUBHARMONIC_EXPANDER, R.string.key_subharmonic_expander_enable),
        Triple(R.id.card_stereowide, Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable),
        Triple(R.id.card_crossfeed, Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable),
        Triple(R.id.card_reverb, Constants.PREF_REVERB, R.string.key_reverb_enable),
        Triple(R.id.card_loudness, Constants.PREF_LOUDNESS, R.string.key_loudness_enable),
        Triple(R.id.card_fetcomp, Constants.PREF_FETCOMP, R.string.key_fetcomp_enable),
        Triple(R.id.card_clarity, Constants.PREF_CLARITY, R.string.key_clarity_enable),
        Triple(R.id.card_fieldsurround, Constants.PREF_FIELDSURROUND, R.string.key_fieldsurround_enable),
        Triple(R.id.card_agc, Constants.PREF_AGC, R.string.key_agc_enable),
        Triple(R.id.card_cure, Constants.PREF_CURE, R.string.key_cure_enable),
        Triple(R.id.card_tape, Constants.PREF_TAPE, R.string.key_tape_enable),
        Triple(R.id.card_voice_isolation, Constants.PREF_VOICE_ISOLATION, R.string.key_voice_isolation_enable),
    )

    private data class EffectCard(
        val innerId: Int,
        val view: View,
        val prefName: String?,
        val enableKey: String?,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        isMoreExpanded = savedInstanceState?.getBoolean(STATE_MORE_EXPANDED, false) ?: false
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_MORE_EXPANDED, isMoreExpanded)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentDspBinding.inflate(layoutInflater, container, false)

        binding.translationNotice.setOnCloseClickListener(::hideTranslationNotice)
        binding.translationNotice.setOnRootClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://crowdin.com/project/rootlessjamesdsp")))
            hideTranslationNotice()
        }

        binding.updateNotice.setOnCloseClickListener {
            updateNoticeOnCloseClick?.invoke()
        }
        binding.updateNotice.setOnRootClickListener {
            updateNoticeOnClick?.invoke()
        }

        // Should show notice?
        Timber.e(Locale.getDefault().language.toString())
        binding.translationNotice.isVisible =
           prefsVar.get<Long>(R.string.key_snooze_translation_notice) < (System.currentTimeMillis() / 1000L) &&
                    !Locale.getDefault().language.equals("en")
        binding.updateNotice.isVisible = false

        val transition = LayoutTransition()
        transition.enableTransitionType(LayoutTransition.CHANGING)
        binding.cardContainer.layoutTransition = transition

        // Eagerly attach only primary cards (Device Profiles, Output Control, PEQ, Convolver, LiveProg).
        // All remaining secondary effect cards are created lazily when the user expands "More effects".
        childFragmentManager.beginTransaction()
            .replace(R.id.card_device_profiles, DeviceCardsFragment.newInstance())
            .replace(R.id.card_output_control, PreampCardFragment.newInstance())
            .replace(
                R.id.card_peq, PreferenceGroupFragment.newInstance(Constants.PREF_PEQ,
                    R.xml.dsp_parametriceq_preferences
                ))
            .replace(
                R.id.card_convolver, PreferenceGroupFragment.newInstance(Constants.PREF_CONVOLVER,
                    R.xml.dsp_convolver_preferences
                ))
            .replace(
                R.id.card_liveprog, PreferenceGroupFragment.newInstance(Constants.PREF_LIVEPROG,
                    R.xml.dsp_liveprog_preferences
                ))
            .commit()

        secondaryFragmentsAttached = childFragmentManager.findFragmentById(R.id.card_compressor) != null
        if (isMoreExpanded) {
            ensureSecondaryFragmentsAttached()
        }

        binding.moreEffectsCard.setOnClickListener {
            isMoreExpanded = !isMoreExpanded
            if (isMoreExpanded) {
                ensureSecondaryFragmentsAttached()
            }
            updateCardVisibility()
            applyEffectCardOrder()
        }

        collectEffectCards()
        applyEffectCardOrder()

        // Load initial preferences
        arrayOf(R.string.key_device_profiles_enable, R.string.key_processing_mode).forEach {
            onSharedPreferenceChanged(null, getString(it))
        }

        return binding.root
    }

    override fun onDestroyView() {
        registeredPrefNames.forEach {
            PreferenceCache.getPreferences(requireContext(), it)
                .unregisterOnSharedPreferenceChangeListener(this)
        }
        registeredPrefNames.clear()
        primaryCards.clear()
        secondaryCards.clear()
        pinnedCards = emptyList()
        secondaryFragmentsAttached = false
        super.onDestroyView()
    }

    private fun ensureSecondaryFragmentsAttached() {
        if (secondaryFragmentsAttached || !isAdded) return
        secondaryFragmentsAttached = true
        childFragmentManager.beginTransaction()
            .replace(
                R.id.card_compressor, PreferenceGroupFragment.newInstance(Constants.PREF_COMPANDER,
                    R.xml.dsp_compander_preferences
                ))
            .replace(
                R.id.card_bass, PreferenceGroupFragment.newInstance(Constants.PREF_BASS,
                    R.xml.dsp_bass_preferences
                ))
            .replace(
                R.id.card_eq, PreferenceGroupFragment.newInstance(Constants.PREF_EQ,
                    R.xml.dsp_equalizer_preferences
                ))
            .replace(
                R.id.card_measurement, PreferenceGroupFragment.newInstance(Constants.PREF_MEASUREMENT,
                    R.xml.dsp_measurement_preferences
                ))
            .replace(
                R.id.card_dynamiceq, PreferenceGroupFragment.newInstance(Constants.PREF_DYNAMICEQ,
                    R.xml.dsp_dynamiceq_preferences
                ))
            .replace(
                R.id.card_squig, PreferenceGroupFragment.newInstance(Constants.PREF_SQUIG,
                    R.xml.dsp_squig_preferences
                ))
            .replace(
                R.id.card_squig_preview, SquigPreviewFragment.newInstance()
            )
            .replace(
                R.id.card_nosr2r, PreferenceGroupFragment.newInstance(Constants.PREF_NOSR2R,
                    R.xml.dsp_nosr2r_preferences
                ))
            .replace(
                R.id.card_geq, PreferenceGroupFragment.newInstance(Constants.PREF_GEQ,
                    R.xml.dsp_graphiceq_preferences
                ))
            .replace(
                R.id.card_ddc, PreferenceGroupFragment.newInstance(Constants.PREF_DDC,
                    R.xml.dsp_ddc_preferences
                ))
            .replace(
                R.id.card_tube, PreferenceGroupFragment.newInstance(Constants.PREF_TUBE,
                    R.xml.dsp_tube_preferences
                ))
            .replace(
                R.id.card_harmonic_expander, PreferenceGroupFragment.newInstance(Constants.PREF_HARMONIC_EXPANDER,
                    R.xml.dsp_harmonic_expander_preferences
                ))
            .replace(
                R.id.card_subharmonic_expander, PreferenceGroupFragment.newInstance(Constants.PREF_SUBHARMONIC_EXPANDER,
                    R.xml.dsp_subharmonic_expander_preferences
                ))
            .replace(
                R.id.card_stereowide, PreferenceGroupFragment.newInstance(Constants.PREF_STEREOWIDE,
                    R.xml.dsp_stereowide_preferences
                ))
            .replace(
                R.id.card_crossfeed, PreferenceGroupFragment.newInstance(Constants.PREF_CROSSFEED,
                    R.xml.dsp_crossfeed_preferences
                ))
            .replace(
                R.id.card_reverb, PreferenceGroupFragment.newInstance(Constants.PREF_REVERB,
                    R.xml.dsp_reverb_preferences
                ))
            .replace(
                R.id.card_loudness, PreferenceGroupFragment.newInstance(Constants.PREF_LOUDNESS,
                    R.xml.dsp_loudness_preferences
                ))
            .replace(
                R.id.card_fetcomp, PreferenceGroupFragment.newInstance(Constants.PREF_FETCOMP,
                    R.xml.dsp_fetcomp_preferences
                ))
            .replace(
                R.id.card_clarity, PreferenceGroupFragment.newInstance(Constants.PREF_CLARITY,
                    R.xml.dsp_clarity_preferences
                ))
            .replace(
                R.id.card_fieldsurround, PreferenceGroupFragment.newInstance(Constants.PREF_FIELDSURROUND,
                    R.xml.dsp_fieldsurround_preferences
                ))
            .replace(
                R.id.card_agc, PreferenceGroupFragment.newInstance(Constants.PREF_AGC,
                    R.xml.dsp_agc_preferences
                ))
            .replace(
                R.id.card_cure, PreferenceGroupFragment.newInstance(Constants.PREF_CURE,
                    R.xml.dsp_cure_preferences
                ))
            .replace(
                R.id.card_tape, PreferenceGroupFragment.newInstance(Constants.PREF_TAPE,
                    R.xml.dsp_tape_preferences
                ))
            .replace(
                R.id.card_voice_isolation, PreferenceGroupFragment.newInstance(Constants.PREF_VOICE_ISOLATION,
                    R.xml.dsp_voice_isolation_preferences
                ))
            .commitAllowingStateLoss()
    }

    override fun onResume() {
        super.onResume()
        // Catch enable changes made outside this fragment's SharedPreferences
        // instance (service process, preset/profile loads).
        applyEffectCardOrder()
        updateCardVisibility()
    }

    /**
     * Resolve the card_container children into pinned cards, the 3 primary top cards
     * (Output Control, PEQ, Convolver), and collapsible secondary cards.
     */
    private fun collectEffectCards() {
        val container = binding.cardContainer
        primaryCards.clear()
        secondaryCards.clear()
        pinnedCards = emptyList()
        val pinned = mutableListOf<View>()
        val primaryById = HashMap<Int, EffectCard>()

        val children = (0 until container.childCount).map { container.getChildAt(it) }
        for (child in children) {
            if (child.id == R.id.more_effects_card) continue
            if (child.id == R.id.translation_notice ||
                child.id == R.id.update_notice ||
                child.findViewById<View>(R.id.card_device_profiles) != null
            ) {
                pinned.add(child)
                continue
            }

            val spec = effectCardSpecs.firstOrNull { child.findViewById<View>(it.first) != null }
            val card = when {
                spec != null -> EffectCard(spec.first, child, spec.second, getString(spec.third))
                child.findViewById<View>(R.id.card_output_control) != null ->
                    EffectCard(R.id.card_output_control, child, null, null)
                child.findViewById<View>(R.id.card_measurement) != null ->
                    EffectCard(R.id.card_measurement, child, null, null)
                else -> EffectCard(child.id, child, null, null)
            }

            if (card.innerId in primaryEffectOrder) {
                primaryById[card.innerId] = card
            } else {
                secondaryCards.add(card)
            }
        }
        pinnedCards = pinned
        primaryEffectOrder.mapNotNullTo(primaryCards) { primaryById[it] }

        (primaryCards + secondaryCards).mapNotNull { it.prefName }.distinct().forEach { name ->
            PreferenceCache.getPreferences(requireContext(), name)
                .registerOnSharedPreferenceChangeListener(this)
            registeredPrefNames.add(name)
        }
    }

    private fun isEffectEnabled(card: EffectCard): Boolean {
        val prefName = card.prefName ?: return false
        val enableKey = card.enableKey ?: return false
        return runCatching {
            PreferenceCache.getPreferences(requireContext(), prefName)
                .getBoolean(enableKey, false)
        }.getOrDefault(false)
    }

    /**
     * Keep pinned notices/profiles first, then Output Control, PEQ, Convolver at top,
     * followed by the "More" toggle card, and finally secondary effects (enabled first).
     */
    private fun applyEffectCardOrder() {
        if (!::binding.isInitialized || (primaryCards.isEmpty() && secondaryCards.isEmpty())) return
        val container = binding.cardContainer
        val children = (0 until container.childCount).map { container.getChildAt(it) }
        if (children.size < 2) return

        val enabledSecondary = secondaryCards.filter { isEffectEnabled(it) }.map { it.view }
        val disabledSecondary = secondaryCards.filterNot { isEffectEnabled(it) }.map { it.view }

        val ordered = ArrayList<View>(children.size)
        ordered.addAll(pinnedCards)
        ordered.addAll(primaryCards.map { it.view })
        ordered.add(binding.moreEffectsCard)
        ordered.addAll(enabledSecondary)
        ordered.addAll(disabledSecondary)

        updateMoreEffectsCard()

        if (children == ordered) return

        val parent = container.parent as? ViewGroup ?: return
        // Pause layout transitions while re-attaching to avoid flicker; the
        // CHANGING transition animates the final layout shift once.
        val transition = container.layoutTransition
        container.layoutTransition = null
        children.forEach { container.removeView(it) }
        ordered.forEach { container.addView(it, it.layoutParams) }
        container.layoutTransition = transition
        container.requestLayout()
        parent.invalidate()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when(key) {
            getString(R.string.key_device_profiles_enable) -> {
                (binding.cardDeviceProfiles.parent as ViewGroup).isVisible =
                    prefsApp.get<Boolean>(R.string.key_device_profiles_enable)
            }
            getString(R.string.key_processing_mode) -> {
                updateCardVisibility()
            }
            else -> if (key != null && key.endsWith("_enable") && ::binding.isInitialized) {
                applyEffectCardOrder()
            }
        }
    }

    private fun isDirectMode(): Boolean {
        val modeInt = prefsApp.get<String>(R.string.key_processing_mode).toIntOrNull() ?: 1
        return ProcessingMode.fromInt(modeInt) == ProcessingMode.DIRECT
    }

    private fun isCardAvailableInMode(card: EffectCard, directMode: Boolean): Boolean {
        if (directMode) {
            return card.innerId == R.id.card_output_control ||
                card.innerId == R.id.card_peq ||
                card.innerId == R.id.card_geq
        }
        if (card.innerId == R.id.card_voice_isolation) {
            return isRootless()
        }
        return true
    }

    private fun updateMoreEffectsCard() {
        if (!::binding.isInitialized) return
        val directMode = isDirectMode()
        val availableSecondary = secondaryCards.filter { isCardAvailableInMode(it, directMode) }
        binding.moreEffectsCard.isVisible = availableSecondary.isNotEmpty()
        if (availableSecondary.isEmpty()) return

        val enabledSecondaryCount = availableSecondary.count { isEffectEnabled(it) }
        binding.moreEffectsTitle.setText(
            if (isMoreExpanded) R.string.dsp_less_effects else R.string.dsp_more_effects
        )
        binding.moreEffectsSummary.text = when {
            isMoreExpanded -> getString(R.string.dsp_less_effects_summary)
            enabledSecondaryCount > 0 -> getString(
                R.string.dsp_more_effects_summary_active,
                availableSecondary.size,
                enabledSecondaryCount,
            )
            else -> getString(R.string.dsp_more_effects_summary, availableSecondary.size)
        }
        binding.moreEffectsChevron.setImageResource(
            if (isMoreExpanded) R.drawable.ic_baseline_keyboard_arrow_up_24dp
            else R.drawable.ic_baseline_keyboard_arrow_down_24dp
        )
    }

    /**
     * Updates visibility of primary cards, the "More" toggle, and secondary effect cards,
     * respecting Direct Mode (Android EQ only: PEQ + GEQ) and Rootless-only features.
     */
    private fun updateCardVisibility() {
        if (!::binding.isInitialized) return
        val directMode = isDirectMode()

        primaryCards.forEach { card ->
            card.view.isVisible = isCardAvailableInMode(card, directMode)
        }
        secondaryCards.forEach { card ->
            card.view.isVisible = isMoreExpanded && isCardAvailableInMode(card, directMode)
        }

        // Keep inner containers aligned with wrapper visibility
        binding.cardSquig.isVisible = !directMode
        binding.cardSquigPreview.isVisible = !directMode

        updateMoreEffectsCard()
    }

    private fun hideTranslationNotice() {
        binding.translationNotice.isVisible = false
        // Set timer +1y
        prefsVar.set<Long>(R.string.key_snooze_translation_notice, (System.currentTimeMillis() / 1000L) + 31536000L)
    }

    fun setUpdateCardVisible(visible: Boolean) {
        binding.updateNotice.isVisible = visible
    }

    fun setUpdateCardTitle(title: String) {
        binding.updateNotice.titleText = title
    }

    fun setUpdateCardOnClick(onClick: () -> Unit) {
        updateNoticeOnClick = onClick
    }

    fun setUpdateCardOnCloseClick(onClick: () -> Unit) {
        updateNoticeOnCloseClick = onClick
    }

    fun restartFragment(id: Int, newFragment: Fragment) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                childFragmentManager.beginTransaction()
                    .replace(id, newFragment)
                    .commitAllowingStateLoss()
            }
            catch(ex: IllegalStateException) {
                Timber.e("Failed to restart fragment")
                Timber.i(ex)
            }
        }
    }

    companion object {
        private const val STATE_MORE_EXPANDED = "state_more_expanded"

        fun newInstance(): DspFragment {
            return DspFragment()
        }
    }
}