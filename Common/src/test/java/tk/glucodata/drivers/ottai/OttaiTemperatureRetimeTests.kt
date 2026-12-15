package tk.glucodata.drivers.ottai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class OttaiTemperatureRetimeTests {

    @Test
    fun temperatureRecordsFollowTheCorrectedSampleNumbers() {
        val records = listOf(
            OttaiRegistry.TemperatureRecord(40, 1_000L, 30f),
            OttaiRegistry.TemperatureRecord(41, 2_000L, 31f),
            OttaiRegistry.TemperatureRecord(42, 3_000L, 32f),
        )

        val retimed = OttaiRegistry.retimeTemperatureRecords(
            records,
            dataNos = intArrayOf(41, 42),
            provisionalTimestampsMs = longArrayOf(2_000L, 3_000L),
            correctedTimestampsMs = longArrayOf(2_500L, 3_500L),
        )

        assertEquals(listOf(1_000L, 2_500L, 3_500L), retimed.map { it.timestampMs })
        assertEquals(listOf(30f, 31f, 32f), retimed.map { it.temperatureC })
    }

    @Test
    fun correctedSampleOwnsItsMinuteOverAnUnrelatedProvisionalRecord() {
        val records = listOf(
            OttaiRegistry.TemperatureRecord(40, 1_000L, 30f),
            OttaiRegistry.TemperatureRecord(41, 2_000L, 31f),
        )

        val retimed = OttaiRegistry.retimeTemperatureRecords(
            records,
            dataNos = intArrayOf(41),
            provisionalTimestampsMs = longArrayOf(2_000L),
            correctedTimestampsMs = longArrayOf(1_000L),
        )

        assertEquals(listOf(OttaiRegistry.TemperatureRecord(41, 1_000L, 31f)), retimed)
    }

    @Test
    fun wrappedDataNoLeavesTheOlderSampleOnItsOwnMinute() {
        val records = listOf(
            OttaiRegistry.TemperatureRecord(41, 1_000L, 30f),
            OttaiRegistry.TemperatureRecord(41, 2_000L, 31f),
        )

        val retimed = OttaiRegistry.retimeTemperatureRecords(
            records,
            dataNos = intArrayOf(41),
            provisionalTimestampsMs = longArrayOf(2_000L),
            correctedTimestampsMs = longArrayOf(2_500L),
        )

        assertEquals(
            listOf(
                OttaiRegistry.TemperatureRecord(41, 1_000L, 30f),
                OttaiRegistry.TemperatureRecord(41, 2_500L, 31f),
            ),
            retimed,
        )
    }

    @Test
    fun correctingSampleKeepsItsTemperatureWhenAProvisionalNeighbourMovesOntoIt() {
        val records = listOf(
            OttaiRegistry.TemperatureRecord(41, 1_500L, 30f),
            OttaiRegistry.TemperatureRecord(42, 2_000L, 33f),
        )

        val retimed = OttaiRegistry.retimeTemperatureRecords(
            records,
            dataNos = intArrayOf(41, 42),
            provisionalTimestampsMs = longArrayOf(1_500L, 1_800L),
            correctedTimestampsMs = longArrayOf(2_000L, 2_000L),
        )

        assertEquals(1, retimed.size)
        assertEquals(OttaiRegistry.TemperatureRecord(42, 2_000L, 33f), retimed.single())
    }

    @Test
    fun mismatchedMappingLeavesRecordsUntouched() {
        val records = listOf(OttaiRegistry.TemperatureRecord(40, 1_000L, 30f))

        val retimed = OttaiRegistry.retimeTemperatureRecords(
            records,
            dataNos = intArrayOf(40, 41),
            provisionalTimestampsMs = longArrayOf(1_000L, 2_000L),
            correctedTimestampsMs = longArrayOf(2_000L),
        )

        assertSame(records, retimed)
    }
}
