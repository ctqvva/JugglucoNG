package tk.glucodata.drivers.ottai

import kotlin.math.abs

/**
 * Final output gate before Ottai readings are allowed into current publishing or storage.
 *
 * The parser/formula should stay literal. This gate handles vendor output validity and
 * single-sample electrode-current excursions observed on live hardware.
 */
object OttaiOutputFilter {
    const val MIN_RAW_CURRENT = 1_000
    const val MAX_TEMPERATURE_C = 45.0

    // A sensor outdoors in winter really does sit below 15 C, and a floor there refused every
    // correctly decoded reading (no glucose, no low alarm). Temperature is an unsigned le16/100,
    // so garbage cannot decode negative: the 2026-07-14 corruption decoded HIGH (185-421 C) and
    // MAX_TEMPERATURE_C refuses it. A frame read at the wrong width can still decode cold; see
    // MISFRAMED_COUNTED_MIN_TEMPERATURE_C.
    const val MIN_TEMPERATURE_C = 0.0
    const val MAX_GLUCOSE_MMOL = 40.0f

    // A one-minute CGM point moving this far while the electrode current jumps this much
    // is treated as sensor noise. The next normal sample is accepted against the last
    // accepted baseline; no replacement value is fabricated.
    const val SINGLE_SAMPLE_DELTA_MMOL = 1.5f
    const val RAW_EXCURSION_RATIO = 0.18f

    /** Smallest history frame worth judging as a whole; a couple of records prove nothing. */
    const val MISFRAMED_MIN_RECORDS = 8

    /**
     * Temperatures no body-worn sensor reports, however cold or hot its surroundings. The hot
     * end sits well above the hard gate's 45 C on purpose, so a warm but real frame is not
     * mistaken for a misframed one.
     */
    const val IMPOSSIBLE_TEMPERATURE_LOW_C = 0.0
    const val IMPOSSIBLE_TEMPERATURE_HIGH_C = 60.0

    /**
     * A record read at the wrong width can decode 0-15 C (voltage or current bytes taken for the
     * temperature), so [isMisframedFrame] counts a record as passing only from here up, and a
     * colder record is believed only once its frame is shown to be cut at its real width (see
     * [isTemperatureContinuous]). Then it keeps the hard gate's 0 C floor.
     */
    const val MISFRAMED_COUNTED_MIN_TEMPERATURE_C = 15.0

    /**
     * Largest change of temperature from one record to the next in a frame cut at its real width.
     * The trace changes 0.1 C a record; cut at the wrong width, neighbouring slots take their
     * temperature from different bytes (voltage, runtime, current) and scatter by tens of degrees.
     */
    const val MAX_TEMPERATURE_STEP_C = 3.0

    /**
     * The step allowed in a frame of [LONG_FRAME_SLOTS] slots or more. Skin can cool faster than
     * 3 C a minute (cold water); cut at the wrong width, a frame that long scatters at nearly
     * every slot, so none of 3000 simulated wrong cuts of 5 or more slots stayed within 10 C,
     * while two to four slots can line up by chance.
     */
    const val MAX_LONG_FRAME_TEMPERATURE_STEP_C = 10.0
    const val LONG_FRAME_SLOTS = 5

    /** True when [records], padding left out, read as one slowly changing temperature. */
    fun isTemperatureContinuous(records: List<OttaiRecord>): Boolean {
        val maxStepC = if (records.size >= LONG_FRAME_SLOTS) MAX_LONG_FRAME_TEMPERATURE_STEP_C else MAX_TEMPERATURE_STEP_C
        return records.size >= 2 && records.zipWithNext().all { (a, b) -> withinTemperatureStep(a.temperatureC, b.temperatureC, maxStepC) }
    }

    /** [a] and [b], sent in hundredths of a degree, differ by at most [maxStepC] (compared in hundredths, not doubles). */
    fun withinTemperatureStep(a: Double, b: Double, maxStepC: Double): Boolean =
        Math.round(abs(a - b) * 100.0) <= Math.round(maxStepC * 100.0)

    /**
     * True when a history frame is almost certainly decoded at the wrong record width.
     *
     * A frame read at the wrong width is not a few bad records among good ones: nearly all of
     * it fails the hard gate, and the few survivors are coincidences where the two grids line
     * up (2026-09-26: 2 of 17 passed, as a constant ~4.5 mmol/L). Those survivors are still
     * plausible-looking glucose, so they are worse than the rejects — the frame is judged
     * whole and none of it is stored.
     *
     * Failing the count is not proof on its own: a cold sensor sits below its temperature bound
     * with every record correctly framed, and its readings are real. So the frame
     * must also be mostly physically impossible temperatures (the trace: 76–535 C), which a
     * correctly framed record never decodes to. Withholding real readings on a guess is not
     * allowed; this only drops what cannot be a reading.
     */
    fun isMisframedFrame(readings: List<OttaiReading>): Boolean {
        if (readings.size < MISFRAMED_MIN_RECORDS) return false
        val accepted = readings.count {
            it.record.temperatureC >= MISFRAMED_COUNTED_MIN_TEMPERATURE_C &&
                hardRejectReason(it.record, it.adjustGlucose.toFloat()) == null
        }
        if (accepted * 4 >= readings.size) return false
        val impossible = readings.count { isImpossibleTemperature(it.record.temperatureC) }
        return impossible * 2 > readings.size
    }

    private fun isImpossibleTemperature(celsius: Double): Boolean =
        !celsius.isFinite() || celsius < IMPOSSIBLE_TEMPERATURE_LOW_C || celsius > IMPOSSIBLE_TEMPERATURE_HIGH_C

    fun hardRejectReason(record: OttaiRecord, mmol: Float): String? {
        if (!mmol.isFinite() || mmol <= 0f) return "glucose=$mmol"
        if (mmol > MAX_GLUCOSE_MMOL) return "glucose=$mmol"
        if (record.rawCurrent < MIN_RAW_CURRENT) return "raw=${record.rawCurrent}"
        if (!record.temperatureC.isFinite() ||
            record.temperatureC > MAX_TEMPERATURE_C ||
            record.temperatureC < MIN_TEMPERATURE_C
        ) {
            return "temp=${record.temperatureC}"
        }
        return null
    }

    fun isOneMinuteRawExcursion(
        candidateMmol: Float,
        candidateRaw: Int,
        baselineMmol: Float,
        baselineRaw: Int,
    ): Boolean {
        if (!candidateMmol.isFinite() || !baselineMmol.isFinite()) return false
        if (candidateMmol <= 0f || baselineMmol <= 0f) return false
        if (candidateRaw <= 0 || baselineRaw <= 0) return false

        val glucoseDelta = abs(candidateMmol - baselineMmol)
        val rawDeltaRatio = abs(candidateRaw - baselineRaw).toFloat() / baselineRaw
        return glucoseDelta >= SINGLE_SAMPLE_DELTA_MMOL &&
            rawDeltaRatio >= RAW_EXCURSION_RATIO
    }
}
