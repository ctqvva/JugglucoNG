package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.SensorVendor

class SensorTraceLogTests {
    @Test
    fun filterRecentSensorTraceLines_matchesIdentifiersAndKeepsNewestLines() {
        val lines = listOf(
            "1 10 unrelated",
            "2 10 sensor ABC123 connecting",
            "3 10 address aa:bb:cc:dd:ee:ff",
            "4 10 ABC123 connected",
        )

        assertEquals(
            listOf(lines[2], lines[3]),
            filterRecentSensorTraceLines(
                lines = lines,
                identifiers = listOf("ABC123", "AA:BB:CC:DD:EE:FF"),
                limit = 2,
            ),
        )
    }

    // Real lines from the 2026-09-03 trace. Identity matching alone returned only the
    // storage bookkeeping, which is exactly what the log showed on screen.
    private val realTrace = listOf(
        "1788437835 22678 I/SensorBluetooth D76C7BB368A3 checkBluetoothAddress(D7:6C:7B:B3:68:A3) succeeded",
        "1788437839 22689 I/Anytime Connected to D7:6C:7B:B3:68:A3",
        "1788437841 22690 get previous state /data/user/0/tk.glucodata.ng.debug/files/sensors/D76C7BB368A3",
        "1788437841 22690 setSensorWearDays: D76C7BB368A3 days=32 wear=46080",
        "1788437841 22690 getdataptr(D76C7BB368A3) Libre2",
        "1788437944 22793 D/Anytime TX ct5-endCycle-querySSN bytes=3F 55 AA 3E",
        "1788437953 22709 E/Anytime CT5 end-cycle failed (no response); preserving the existing session",
    )

    @Test
    fun storageBookkeepingIsDroppedEvenThoughItNamesTheSensor() {
        assertFalse(isUsefulSensorTraceLine(realTrace[2]))
        assertFalse(isUsefulSensorTraceLine(realTrace[3]))
        assertFalse(isUsefulSensorTraceLine(realTrace[4]))
        assertFalse(isUsefulSensorTraceLine(realTrace[0]))
    }

    @Test
    fun driverTrafficIsKeptEvenThoughItNeverNamesTheSensor() {
        // The lines worth reading carry the driver tag and no identifier at all.
        val kept = filterRecentSensorTraceLines(
            lines = realTrace,
            identifiers = listOf("D76C7BB368A3"),
            driverTags = sensorTraceDriverTags(SensorVendor.YUWELL),
        )

        assertEquals(
            listOf(realTrace[1], realTrace[5], realTrace[6]),
            kept,
        )
    }

    @Test
    fun anErrorSurvivesEveryNoiseRule() {
        // A noise marker inside a failure must not hide the failure.
        val failure = "1788437953 22709 E/Anytime get previous state failed for D76C7BB368A3"

        assertTrue(isUsefulSensorTraceLine(failure))
    }

    @Test
    fun otherFamiliesDoNotBorrowEachOthersTraffic() {
        val lines = listOf(
            "1788437944 1 I/Ottai BG dataNo=15794 mmol=4,50",
            "1788437945 1 I/Anytime CT5 identity check OK",
        )

        assertEquals(
            listOf(lines[0]),
            filterRecentSensorTraceLines(
                lines = lines,
                identifiers = emptyList(),
                driverTags = sensorTraceDriverTags(SensorVendor.OTTAI),
            ),
        )
        assertEquals(emptyList<String>(), sensorTraceDriverTags(SensorVendor.ABBOTT))
        // Dexcom's handshake and backfill steps mostly do not name the sensor (#767).
        assertEquals(listOf("DexGattCallback"), sensorTraceDriverTags(SensorVendor.DEXCOM))
        assertEquals(listOf("MedtrumBLE"), sensorTraceDriverTags(SensorVendor.MEDTRUM))
        assertEquals(listOf("ZikiBLE"), sensorTraceDriverTags(SensorVendor.BIOECARE, tk.glucodata.SensorTypeName.ZIKI_CGM))
        assertEquals(listOf("BioeBLE"), sensorTraceDriverTags(SensorVendor.BIOECARE, tk.glucodata.SensorTypeName.BIOE_CGM))
    }

    @Test
    fun medtrumConnectionLogKeepsDriverTrafficAndDropsScanMismatchNoise() {
        val lines = listOf(
            "1797848995 17494 I/MedtrumBLE Medtrum glucose: 64.85 mg/dL (signal=949 calibFactor=14634)",
            "1797849012 17478 D/SensorBluetooth not: 493008040",
            "1797849033 17488 D/MedtrumBLE readState: MEASURING seq=1521 battery=4.11V elapsed=182557s",
        )

        assertFalse(isUsefulSensorTraceLine(lines[1]))
        assertEquals(
            listOf(lines[0], lines[2]),
            filterRecentSensorTraceLines(
                lines = lines,
                identifiers = listOf("493008040"),
                driverTags = sensorTraceDriverTags(SensorVendor.MEDTRUM),
            ),
        )
    }

    @Test
    fun formattingTradesEpochAndPidForAWallClock() {
        val formatted = formatSensorTraceLine(realTrace[6]) { millis -> "17:19:13[$millis]" }

        assertEquals(
            "17:19:13[1788437953000]  E/Anytime CT5 end-cycle failed (no response); preserving the existing session",
            formatted,
        )
    }

    @Test
    fun aLineWithoutTheExpectedShapeIsLeftAlone() {
        // Native lines and stack traces do not carry the epoch/pid prefix.
        val odd = "INFO: Initialized TensorFlow Lite runtime."

        assertEquals(odd, formatSensorTraceLine(odd) { "never" })
    }

    // The reader used to pick its source from Log.doLog. That flag says whether trace.log is
    // being written, not whether what it already holds is still current, and a stale file
    // beat a live ring. These pin the choice to the lines instead.
    @Test
    fun aLiveRingBeatsAStaleTraceFile() {
        val file = listOf("1000 10 I/Anytime connected", "1100 10 I/Anytime reading")
        val ring = listOf("5000 20 I/Anytime connected", "5100 20 I/Anytime reading")

        assertEquals(ring, newerTraceSource(fromFile = file, fromRing = ring))
    }

    @Test
    fun aLiveTraceFileBeatsARingFromEarlierInTheSession() {
        val file = listOf("5000 10 I/Anytime reading", "5200 10 GLU: streamstart")
        val ring = listOf("4000 10 I/Anytime reading")

        assertEquals(file, newerTraceSource(fromFile = file, fromRing = ring))
    }

    @Test
    fun theFileWinsATieBecauseItAlsoCarriesTheNativeLines() {
        val file = listOf("5000 10 I/Anytime reading", "5000 10 GLU: streamstart")
        val ring = listOf("5000 10 I/Anytime reading")

        assertEquals(file, newerTraceSource(fromFile = file, fromRing = ring))
    }

    @Test
    fun eitherSourceStandsAloneWhenTheOtherHasNothing() {
        val only = listOf("5000 10 I/Anytime reading")

        assertEquals(only, newerTraceSource(fromFile = emptyList(), fromRing = only))
        assertEquals(only, newerTraceSource(fromFile = only, fromRing = emptyList()))
        assertEquals(emptyList<String>(), newerTraceSource(emptyList(), emptyList()))
    }

    @Test
    fun aSourceWithNoParsableTimestampYieldsToOneThatHasOne() {
        val timeless = listOf("no timestamp here at all")
        val timed = listOf("5000 10 I/Anytime reading")

        assertEquals(timed, newerTraceSource(fromFile = timeless, fromRing = timed))
        assertEquals(timed, newerTraceSource(fromFile = timed, fromRing = timeless))
    }

    @Test
    fun theExportFileNamesTheSensorAndTheMoment() {
        val at = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getDefault() }
            .parse("2026-09-09 22:57:04")!!

        assertEquals(
            "juggluco-connection-70D07E2552DB-20260909-225704.txt",
            sensorTraceExportName("70D07E2552DB", at),
        )
    }

    @Test
    fun anExportNameSurvivesAWkwardSerials() {
        // A picker filename is not a place for path separators or colons.
        assertEquals(
            "juggluco-connection-70D07E2552DB-20260909-225704.txt",
            sensorTraceExportName("70:D0:7E:25:52:DB", stamp),
        )
        assertTrue(sensorTraceExportName("", stamp).startsWith("juggluco-connection-sensor-"))
        assertTrue(sensorTraceExportName("../../etc/passwd", stamp).let { "/" !in it })
    }

    private val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        .parse("2026-09-09 22:57:04")!!
}
