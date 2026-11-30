// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

internal const val CARESENS_LEGACY_CLOCK_SENTINEL = 31_532_400L

internal class CareSensAirSession(
    private val journal: CareSensAirJournal,
    val config: CareSensAirJournal.Config,
    private val engine: CareSensAirEngine,
) {
    data class Computed(val output: CareSensAirOutput, val hasSensorTime: Boolean, val receivedSeconds: Long)

    sealed interface Arrival {
        data object Duplicate : Arrival
        data object Gap : Arrival
        data object Invalid : Arrival
        data class Accepted(val computed: Computed?) : Arrival
    }

    var cursor = config.initialCursor
        private set
    var replayTail: Computed? = null
        private set
    var lastSensorTimestamp = 0L
        private set
    private var recovered = false
    private var initialized = config.checkpoint != null

    // A restored vendor checkpoint or an observed prefix establishes the engine. A
    // checkpoint-less takeover must rebuild through the existing publication edge first.
    val canResumeAfterGap: Boolean get() = initialized && (config.checkpoint != null || cursor >= config.historyThrough)

    /** Return results only after every journal entry has passed continuity and integrity checks. */
    fun recover(): List<Computed> = buildList {
        check(!recovered && cursor == config.initialCursor)
        cursor = journal.replay(config) { entry ->
            replayTail = compute(entry)
            replayTail?.let { add(it) }
        }
        recovered = true
    }

    fun receive(frame: ByteArray, now: Long, batchCount: Int = 0, batchIndex: Int = 0,
                allowGap: Boolean = false): Arrival {
        val record = CareSensAirProtocol.parseRecord(frame) ?: return Arrival.Invalid
        if (record.sequence !in 1..CareSensAirFactoryConfig.MAX_SEQUENCE) return Arrival.Invalid
        if (record.sequence <= cursor) return Arrival.Duplicate
        if (record.sequence != cursor + 1L && (!allowGap || !canResumeAfterGap)) return Arrival.Gap

        // Match the legacy C4/C5 batch arithmetic, including the unsigned timestamp.
        val timestamp = if (record.sensorTimestampSeconds >= CARESENS_LEGACY_CLOCK_SENTINEL) record.sensorTimestampSeconds
            else (now - (if (batchCount > 1) (batchCount - batchIndex) * 300L else 0L)) and 0xFFFFFFFFL
        val entry = CareSensAirJournal.Entry(frame.copyOf(CareSensAirProtocol.RECORD_BYTES), now, timestamp, record)
        // An engine exception must not leave a poison record in the durable journal.
        // The caller drops the in-memory engine if either calculation or append fails.
        val computed = compute(entry)
        journal.append(config, cursor, entry)
        cursor = record.sequence.toInt()
        return Arrival.Accepted(computed)
    }

    private fun compute(entry: CareSensAirJournal.Entry): Computed? {
        val record = entry.record
        if (record.sensorTimestampSeconds >= CARESENS_LEGACY_CLOCK_SENTINEL) lastSensorTimestamp = record.sensorTimestampSeconds
        // Native Air never feeds a transmitter error packet into the algorithm.
        if (record.deviceError != 0) return null
        val output = engine.process(
            record.sequence.toInt(), entry.timestampSeconds, record.adcSamples(), record.temperatureCelsius,
        )
        if (output.stage != 2 && output.error and 64 == 0) initialized = true
        return output.takeIf {
            it.usable && it.sequence.toLong() in 1..CareSensAirFactoryConfig.MAX_SEQUENCE &&
                it.timestampSeconds in CARESENS_LEGACY_CLOCK_SENTINEL..0xFFFFFFFFL
        }?.let { Computed(it, entry.hasSensorTimestamp, entry.receivedSeconds) }
    }


}
