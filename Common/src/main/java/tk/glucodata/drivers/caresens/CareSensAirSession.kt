// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

internal const val CARESENS_LEGACY_CLOCK_SENTINEL = 31_532_400L

internal class CareSensAirSession(
    private val journal: CareSensAirJournal,
    val config: CareSensAirJournal.Config,
    private val engine: CareSensAirEngine,
) {
    class CalculationFailure(cause: Exception) : IllegalStateException(cause)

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
    var lastMeasurementSeconds: Long? = null
        private set
    private var recovered = false
    var firstMissingRange: IntRange? = null
        private set

    /** Return results only after every journal entry has passed continuity and integrity checks. */
    fun recover(): List<Computed> = buildList {
        check(!recovered && cursor == config.initialCursor)
        journal.replay(config) { entry ->
            replayTail = compute(entry)
            replayTail?.let { add(it) }
            advance(entry)
        }
        recovered = true
    }

    fun receive(frame: ByteArray, now: Long, batchCount: Int = 0, batchIndex: Int = 0,
                allowGap: Boolean = false): Arrival {
        val record = CareSensAirProtocol.parseRecord(frame) ?: return Arrival.Invalid
        if (record.sequence !in 1..CareSensAirFactoryConfig.MAX_SEQUENCE) return Arrival.Invalid
        if (record.sequence <= cursor) return Arrival.Duplicate
        if (record.sequence != cursor + 1L && !allowGap) return Arrival.Gap

        // Match the legacy C4/C5 batch arithmetic, including the unsigned timestamp.
        val timestamp = if (record.sensorTimestampSeconds >= CARESENS_LEGACY_CLOCK_SENTINEL) record.sensorTimestampSeconds
            else (now - (if (batchCount > 1) (batchCount - batchIndex) * 300L else 0L)) and 0xFFFFFFFFL
        val entry = CareSensAirJournal.Entry(frame.copyOf(CareSensAirProtocol.RECORD_BYTES), now, timestamp, record)
        // An engine exception must not leave a poison record in the durable journal.
        // The caller drops the in-memory engine if either calculation or append fails.
        val computed = compute(entry)
        journal.append(config, cursor, entry)
        advance(entry)
        return Arrival.Accepted(computed)
    }

    private fun advance(entry: CareSensAirJournal.Entry) {
        val sequence = entry.record.sequence.toInt()
        if (firstMissingRange == null && sequence > cursor + 1) {
            firstMissingRange = (cursor + 1) until sequence
        }
        cursor = sequence
        lastMeasurementSeconds = entry.timestampSeconds
    }

    private fun compute(entry: CareSensAirJournal.Entry): Computed? {
        val record = entry.record
        if (record.sensorTimestampSeconds >= CARESENS_LEGACY_CLOCK_SENTINEL) lastSensorTimestamp = record.sensorTimestampSeconds
        // Native Air never feeds a transmitter error packet into the algorithm.
        if (record.deviceError != 0) return null
        val output = try {
            engine.process(record.sequence.toInt(), entry.timestampSeconds, record.adcSamples(), record.temperatureCelsius)
        } catch (error: Exception) {
            throw CalculationFailure(error)
        }
        return output.takeIf {
            it.usable && it.sequence.toLong() in 1..CareSensAirFactoryConfig.MAX_SEQUENCE &&
                it.timestampSeconds in CARESENS_LEGACY_CLOCK_SENTINEL..0xFFFFFFFFL
        }?.let { Computed(it, entry.hasSensorTimestamp, entry.receivedSeconds) }
    }
}
