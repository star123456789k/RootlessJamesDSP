package me.timschneeberger.rootlessjamesdsp.model

import android.os.Bundle
import androidx.databinding.ObservableArrayList
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getSerializableAs
import timber.log.Timber
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.*

/**
 * Result of parsing an EqualizerAPO format string.
 * @param skippedFilters number of unsupported filter lines that were skipped
 * @param preampDb the parsed Preamp value in dB (0.0 if not present)
 * @param problematicFilters number of imported bands with invalid parameters
 * (non-positive or non-finite frequency/Q). They are kept in the list but the
 * stability layer renders them inert; the UI reports them as a warning.
 */
data class ApoImportResult(
    val skippedFilters: Int,
    val preampDb: Double,
    val problematicFilters: Int = 0
)

class ParametricEqBandList : ObservableArrayList<ParametricEqBand>() {
    private val dfFreq = DecimalFormat("0", DecimalFormatSymbols.getInstance(Locale.ENGLISH))
    private val dfGain = DecimalFormat("0", DecimalFormatSymbols.getInstance(Locale.ENGLISH))
    private val dfQ = DecimalFormat("0", DecimalFormatSymbols.getInstance(Locale.ENGLISH))

    init {
        dfFreq.maximumFractionDigits = 2
        dfGain.maximumFractionDigits = 6
        dfQ.maximumFractionDigits = 4
    }

    /**
     * Internal serialization format for SharedPreferences.
     * Format: "PEQ: freq gain q type channel; freq gain q type channel; ..."
     * Channel is optional for backward compatibility and defaults to LEFT_RIGHT.
     */
    fun serialize(): String {
        val sb = StringBuilder("PEQ: ")
        for (band in this) {
            sb.append("${dfFreq.format(band.frequency)} ${dfGain.format(band.gain)} ${dfQ.format(band.q)} ${band.filterType.code} ${band.channel.code}; ")
        }
        return sb.toString()
    }

    /**
     * Parse the internal serialization format.
     * Supports both old 4-field format (freq gain q type) and new 5-field (freq gain q type channel).
     */
    fun deserialize(str: String) {
        this.clear()

        str.replace("PEQ:", "")
            .replace("\n", " ")
            .split(";")
            .map { it.trim() }
            .filter(String::isNotBlank)
            .forEach { s ->
                val parts = s.split(" ").filter(String::isNotBlank)
                val freq = parts.getOrNull(0)?.toDoubleOrNull()
                val gain = parts.getOrNull(1)?.toDoubleOrNull()
                val q = parts.getOrNull(2)?.toDoubleOrNull()
                val type = parts.getOrNull(3)?.toIntOrNull()
                val channel = parts.getOrNull(4)?.toIntOrNull()

                if (freq != null && gain != null && q != null && type != null &&
                    freq.isFinite() && gain.isFinite() && q.isFinite()) {
                    this.add(
                        ParametricEqBand(
                            freq,
                            gain,
                            q,
                            ParametricEqFilterType.fromCode(type),
                            ParametricEqChannel.fromCode(channel ?: ParametricEqChannel.LEFT_RIGHT.code)
                        )
                    )
                }
            }
    }

    /**
     * Export to EqualizerAPO format. Per-channel bands are preceded by a "Channel:" line, which
     * applies to all following filters.
     * Example:
     *   Preamp: 0 dB
     *   Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
     *   Channel: L
     *   Filter 2: ON LSC Fc 100 Hz Gain 5.0 dB Q 0.71
     */
    fun toApoString(preampDb: Double = 0.0): String {
        val sb = StringBuilder()
        sb.appendLine("Preamp: ${dfGain.format(preampDb)} dB")

        var channel: ParametricEqChannel? = null
        for ((i, band) in this.withIndex()) {
            if (band.channel != channel) {
                channel = band.channel
                sb.appendLine("Channel: ${if (channel == ParametricEqChannel.LEFT_RIGHT) "all" else channel.apoLabel}")
            }
            sb.appendLine(
                "Filter ${i + 1}: ON ${band.filterType.apoLabel} Fc ${dfFreq.format(band.frequency)} Hz Gain ${dfGain.format(band.gain)} dB Q ${dfQ.format(band.q)}"
            )
        }

        return sb.toString()
    }

    /**
     * Parse EqualizerAPO format.
     * Supports lines like:
     *   Preamp: -3 dB
     *   Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
     *   Channel: L
     *   Filter 2: ON LSC Fc 100 Hz Gain 5.0 dB Q 0.71
     *
     * Parses Preamp value and filter bands. "Channel:" lines select the channels of the following
     * filters; filters for channels other than L/R are skipped.
     *
     * Bands with invalid parameters (non-positive or non-finite frequency/Q, which can also
     * result from numeric overflow when parsing extreme values) are kept and counted in
     * [ApoImportResult.problematicFilters] instead of crashing or being dropped.
     * Returns [ApoImportResult] with the parsed preamp and number of skipped filters.
     */
    fun fromApoString(text: String): ApoImportResult {
        this.clear()
        var skipped = 0
        var problematic = 0
        var preampDb = 0.0
        // null: the current Channel selection contains neither L nor R
        var channel: ParametricEqChannel? = ParametricEqChannel.LEFT_RIGHT

        val filterHeaderRegex = Regex(
            """^Filter\s+\d+:\s+(ON|OFF)\s+(\S+)(.*)$""",
            RegexOption.IGNORE_CASE
        )
        val shelfSlopeRegex = Regex(
            """^(Filter\s+\d+:\s+(?:ON|OFF)\s+)(LS|HS)\s+(6|12)\s*dB(\b.*)$""",
            RegexOption.IGNORE_CASE
        )
        val fcRegex = Regex("""(?:^|\s)Fc\s+([+-]?[\d.]+)\s+Hz(?:\s|$)""", RegexOption.IGNORE_CASE)
        val gainRegex = Regex("""(?:^|\s)Gain\s+([+-]?[\d.]+)\s+dB(?:\s|$)""", RegexOption.IGNORE_CASE)
        val qRegex = Regex("""(?:^|\s)Q\s+([+-]?[\d.]+)(?:\s|$)""", RegexOption.IGNORE_CASE)
        val bwRegex = Regex("""(?:^|\s)BW\s+Oct\s+([+-]?[\d.]+)(?:\s|$)""", RegexOption.IGNORE_CASE)
        val channelSuffixRegex = Regex("""(?:^|\s)Channel\s+([LR])(?:\s|$)""", RegexOption.IGNORE_CASE)
        val preampRegex = Regex(
            """Preamp:\s*([+-]?[\d.]+)\s*dB""",
            RegexOption.IGNORE_CASE
        )
        val unsupportedDirectives = listOf(
            "GraphicEQ:", "Convolution:", "Include:", "Stage:", "Copy:", "Device:", "Eval:"
        )

        for (rawLine in text.lines()) {
            val trimmed = rawLine.substringBefore('#').trim()
            if (trimmed.isBlank()) {
                continue
            }

            if (trimmed.startsWith("Channel:", ignoreCase = true)) {
                channel = parseApoChannels(trimmed.substringAfter(":"))
                continue
            }

            // Parse preamp line (accumulate L+R; emit PREAMP band when scoped to L or R)
            if (trimmed.startsWith("Preamp", ignoreCase = true)) {
                val preampMatch = preampRegex.find(trimmed)
                if (preampMatch != null) {
                    val parsed = preampMatch.groupValues[1].toDoubleOrNull()
                    if (parsed != null && parsed.isFinite()) {
                        if (channel == ParametricEqChannel.LEFT_RIGHT) {
                            preampDb = (preampDb + parsed).coerceIn(-30.0, 15.0)
                        } else if (channel != null) {
                            this.add(
                                ParametricEqBand(
                                    1000.0,
                                    parsed.coerceIn(-30.0, 15.0),
                                    1.0,
                                    ParametricEqFilterType.PREAMP,
                                    channel
                                )
                            )
                        }
                    }
                } else {
                    Timber.d("fromApoString: could not parse preamp line: $trimmed")
                }
                continue
            }

            if (unsupportedDirectives.any { trimmed.startsWith(it, ignoreCase = true) }) {
                Timber.d("fromApoString: unsupported EqualizerAPO directive, skipping: $trimmed")
                skipped++
                continue
            }

            val normalized = shelfSlopeRegex.replace(trimmed) { mr ->
                "${mr.groupValues[1]}${mr.groupValues[2]}${mr.groupValues[3]}${mr.groupValues[4]}"
            }
            val headerMatch = filterHeaderRegex.find(normalized)
            if (headerMatch == null) {
                Timber.d("fromApoString: skipping unrecognized line: $trimmed")
                continue
            }

            val stateStr = headerMatch.groupValues[1]
            if (stateStr.equals("OFF", ignoreCase = true)) {
                continue
            }

            val typeStr = headerMatch.groupValues[2]
            val rest = headerMatch.groupValues[3]
            val fcMatch = fcRegex.find(rest)
            if (fcMatch == null) {
                Timber.d("fromApoString: missing Fc on filter line: $trimmed")
                continue
            }

            val filterType = ParametricEqFilterType.fromApoLabel(typeStr)
            if (filterType == null) {
                Timber.d("fromApoString: unsupported filter type '$typeStr', skipping")
                skipped++
                continue
            }

            val freq = fcMatch.groupValues[1].toDoubleOrNull() ?: continue
            val gainMatch = gainRegex.find(rest)
            val gain = if (gainMatch != null) {
                gainMatch.groupValues[1].toDoubleOrNull() ?: continue
            } else {
                when (filterType) {
                    ParametricEqFilterType.LOW_PASS,
                    ParametricEqFilterType.HIGH_PASS,
                    ParametricEqFilterType.BAND_PASS,
                    ParametricEqFilterType.NOTCH,
                    ParametricEqFilterType.ALL_PASS -> 0.0
                    else -> {
                        Timber.d("fromApoString: missing Gain for $typeStr: $trimmed")
                        continue
                    }
                }
            }

            val qMatch = qRegex.find(rest)
            val bwMatch = if (qMatch == null) bwRegex.find(rest) else null
            val q = when {
                qMatch != null -> qMatch.groupValues[1].toDoubleOrNull() ?: continue
                bwMatch != null -> {
                    val bw = bwMatch.groupValues[1].toDoubleOrNull() ?: continue
                    if (!bw.isFinite() || bw <= 0.0) bw
                    else 1.0 / (2.0 * kotlin.math.sinh(kotlin.math.ln(2.0) / 2.0 * bw))
                }
                else -> when (filterType) {
                    ParametricEqFilterType.LOW_PASS,
                    ParametricEqFilterType.HIGH_PASS,
                    ParametricEqFilterType.LOW_SHELF,
                    ParametricEqFilterType.HIGH_SHELF -> 0.70710678
                    ParametricEqFilterType.BAND_PASS,
                    ParametricEqFilterType.NOTCH,
                    ParametricEqFilterType.ALL_PASS -> 1.41421356
                    else -> {
                        Timber.d("fromApoString: missing Q for $typeStr: $trimmed")
                        continue
                    }
                }
            }

            val channelStr = channelSuffixRegex.find(rest)?.groupValues?.getOrNull(1)
            // A " Channel L" suffix on the filter line comes from files exported by older versions
            val bandChannel = if (!channelStr.isNullOrEmpty()) ParametricEqChannel.fromApoLabel(channelStr) else channel
            if (bandChannel == null) {
                Timber.d("fromApoString: filter for other channels, skipping: $trimmed")
                skipped++
                continue
            }

            // Extreme values may overflow to Infinity during parsing; keep the band
            // (the biquad layer renders it inert) but flag it for the UI
            if (!freq.isFinite() || !gain.isFinite() || !q.isFinite() || freq <= 0.0 || q <= 0.0) {
                Timber.d("fromApoString: problematic filter parameters, keeping flagged: $trimmed")
                problematic++
            }

            this.add(ParametricEqBand(freq, gain, q, filterType, bandChannel))
        }

        return ApoImportResult(skippedFilters = skipped, preampDb = preampDb, problematicFilters = problematic)
    }

    private fun parseApoChannels(list: String): ParametricEqChannel? {
        var left = false
        var right = false
        for (token in list.trim().split(Regex("[\\s+]+"))) {
            when (token.uppercase()) {
                "ALL" -> { left = true; right = true }
                "BOTH" -> { left = true; right = true }
                "L", "1", "LEFT" -> left = true
                "R", "2", "RIGHT" -> right = true
                "L+R", "R+L" -> { left = true; right = true }
            }
        }
        return when {
            left && right -> ParametricEqChannel.LEFT_RIGHT
            left -> ParametricEqChannel.LEFT
            right -> ParametricEqChannel.RIGHT
            else -> null
        }
    }

    fun fromBundle(bundle: Bundle) {
        this.clear()

        val freq = bundle.getDoubleArray(STATE_FREQ) ?: return
        val gain = bundle.getDoubleArray(STATE_GAIN) ?: return
        val q = bundle.getDoubleArray(STATE_Q) ?: return
        val types = bundle.getIntArray(STATE_TYPE) ?: return
        val channels = bundle.getIntArray(STATE_CHANNEL)
        val uuids = bundle.getSerializableAs<Array<UUID>>(STATE_UUID)

        val count = minOf(freq.size, gain.size, q.size, types.size)
        for (i in 0 until count) {
            this.add(
                ParametricEqBand(
                    freq[i], gain[i], q[i],
                    ParametricEqFilterType.fromCode(types[i]),
                    ParametricEqChannel.fromCode(channels?.getOrNull(i) ?: ParametricEqChannel.LEFT_RIGHT.code),
                    uuids?.getOrNull(i) ?: UUID.randomUUID()
                )
            )
        }
    }

    fun toBundle(): Bundle {
        val bundle = Bundle()
        val freqArr = DoubleArray(this.size)
        val gainArr = DoubleArray(this.size)
        val qArr = DoubleArray(this.size)
        val typeArr = IntArray(this.size)
        val channelArr = IntArray(this.size)
        val uuidArr = arrayListOf<UUID>()

        for ((i, band) in this.withIndex()) {
            freqArr[i] = band.frequency
            gainArr[i] = band.gain
            qArr[i] = band.q
            typeArr[i] = band.filterType.code
            channelArr[i] = band.channel.code
            uuidArr.add(band.uuid)
        }

        bundle.putDoubleArray(STATE_FREQ, freqArr)
        bundle.putDoubleArray(STATE_GAIN, gainArr)
        bundle.putDoubleArray(STATE_Q, qArr)
        bundle.putIntArray(STATE_TYPE, typeArr)
        bundle.putIntArray(STATE_CHANNEL, channelArr)
        bundle.putSerializable(STATE_UUID, uuidArr.toTypedArray())
        return bundle
    }

    companion object {
        private const val STATE_FREQ = "peq_freq"
        private const val STATE_GAIN = "peq_gain"
        private const val STATE_Q = "peq_q"
        private const val STATE_TYPE = "peq_type"
        private const val STATE_CHANNEL = "peq_channel"
        private const val STATE_UUID = "peq_uuid"
    }
}
