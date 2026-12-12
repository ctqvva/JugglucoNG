package tk.glucodata

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Characterisation of the two `GlucoseAlarms` implementations, before either is changed.
 *
 * This is the category S pair the plan singles out: "GlucoseAlarms sits on the alert path:
 * characterise it first and give it full review" (direction.md §4). So these tests assert
 * the *asymmetry* between the phone and the watch, not that they are equal -- the
 * asymmetries are mostly deliberate, and unifying them is a behaviour change that would
 * need a device, not a refactor.
 *
 * Source checks rather than behavioural ones, like HealthConnectNullSensorptrTests next
 * door: `handlealarm()` calls Natives, Notify, SensorBluetooth and LossOfSensorAlarm, none
 * of which a local JVM test can load or fake usefully. The decision logic itself (the
 * nexttime arithmetic and the `saidloss` latch) is identical in both and lives in
 * [SuperGlucoseAlarms] on the alarm path, so it is not restated here either.
 *
 * What this pins, phone vs watch:
 * - the watch recomputes the complication views, the phone does not;
 * - only the phone relays the loss alarm to WearInt, and only behind `doWearInt`;
 * - only the phone pushes the stale value to the home-screen widget;
 * - the phone's wake is conditional on `shouldwakesender()`; the watch no longer sends
 *   `/wakestream` (it ingests nothing over `/data` since Wear v2), but keeps its own
 *   `wakestreamsender()`;
 * - the watch asks for a sync afterwards, the phone does not;
 * - the phone calls `ensureCurrentSensorSelection()` on reconnect, the watch does not;
 * - the phone refreshes the notification and phone widget when the primary ages out.
 */
class GlucoseAlarmsAsymmetryTests {
    private fun source(relative: String): String = File(repoRoot(), relative).readText()

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/cpp/g.cpp").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("repo root not found")
    }

    private val phone: String
        get() = source("Common/src/mobile/java/tk/glucodata/MobileGlucoseAlarms.java")
    private val watch: String
        get() = source("Common/src/wear/java/tk/glucodata/WearGlucoseAlarms.java")

    @Test
    fun onlyTheWatchRecomputesTheComplicationViews() {
        // Spelled as the watch spells it today. This assertion encoded the old name
        // GlucoseValue and went red on rebase, because #469 renamed that class to
        // WearComplicationValue -- which is the property of source checks worth remembering:
        // they are only as stable as the names they quote.
        assertTrue(watch, watch.contains("ComplicationValue.updateall()"))
        assertFalse(phone, phone.contains("ComplicationValue.updateall()"))
        assertFalse(phone, phone.contains("GlucoseValue.updateall()"))
    }

    @Test
    fun onlyThePhoneRelaysTheLossAlarmToWearInt() {
        assertTrue(phone, phone.contains("WearInt.missingalarm("))
        assertTrue("the relay must stay behind doWearInt", phone.contains("doWearInt"))
        assertFalse(watch, watch.contains("WearInt.missingalarm("))
    }

    @Test
    fun onlyThePhoneReconcilesTheNotificationAndWidgetAfterPrimaryTimeout() {
        assertTrue(phone, phone.contains("Notify.refreshAfterDisplaySourcesChanged()"))
        assertTrue(phone, phone.contains("GlucoseWidget.refreshAfterPrimaryTimeout()"))
        assertFalse(watch, watch.contains("GlucoseWidget.refreshAfterPrimaryTimeout()"))
    }

    @Test
    fun thePhoneGatesTheWakeAndTheWatchNoLongerPokesTheStreamSender() {
        assertTrue("the phone must gate the wake", phone.contains("Natives.shouldwakesender()"))
        assertTrue(phone, phone.contains("if (shouldwake)"))
        // The watch used to wake the phone unconditionally. It stops doing that because the
        // watch ingests nothing over /data (Wear v2) and the same tick already requests a
        // WearSync2 sync. The watch keeps its own wakestreamsender.
        assertFalse(
            "the watch must not poke the phone's stream sender",
            watch.contains("MessageSender.sendwakestream()"),
        )
        assertTrue("the watch keeps its own stream sender", watch.contains("Natives.wakestreamsender()"))
        assertFalse(watch, watch.contains("shouldwakesender()"))
    }

    @Test
    fun onlyTheWatchAsksForASyncAfterwards() {
        assertTrue(watch, watch.contains("WearSync2.requestSync()"))
        assertFalse(phone, phone.contains("WearSync2.requestSync()"))
    }

    @Test
    fun onlyThePhoneReselectsTheCurrentSensorOnReconnect() {
        assertTrue(phone, phone.contains("ensureCurrentSensorSelection()"))
        assertFalse(watch, watch.contains("ensureCurrentSensorSelection()"))
    }

    /**
     * [after] must be present, or substringAfter hands back the whole file and the
     * assertion that follows would pass for the wrong reason.
     */
    private fun after(source: String, anchor: String): String {
        assertTrue("anchor not found: $anchor", source.contains(anchor))
        return source.substringAfter(anchor)
    }

    @Test
    fun neitherSideReportsALossOnceTheSensorWasRemoved() {
        // Nothing can go silent with no sensor left: this path kept posting "No new value" and
        // could sound the loss alarm for a sensor the user had just removed.
        val gate = "if(!SensorIdentity.hasMainSensor()) {"
        val phoneGate = phone.indexOf(gate)
        assertTrue("the phone must check for a sensor", phoneGate >= 0)
        assertTrue(
            "the check has to come before anything that reports the loss",
            phoneGate < phone.indexOf("refreshAfterDisplaySourcesChanged(") && phoneGate < phone.indexOf("lossalarm("),
        )
        val noSensorBranch = after(phone, gate).substringBefore("if(haslossalarm)")
        assertTrue("the branch has to leave handlealarm", noSensorBranch.contains("return;"))
        assertFalse(noSensorBranch, noSensorBranch.contains("refreshAfterDisplaySourcesChanged("))
        assertTrue("a loss alarm still sounding has nothing left to report", noSensorBranch.contains("Notify.stoplossalarm()"))
        assertTrue(
            "a sender still waiting to be woken must keep its alarm",
            noSensorBranch.contains("if(shouldwake)") && noSensorBranch.contains("LossOfSensorAlarm.setalarm("),
        )
        // The watch keeps ticking for WearSync2 and can show the phone's readings with no
        // native sensor, so only a sensor that really was removed silences its loss alarm.
        assertTrue(watch, watch.contains("if(hasalarmloss() && !SensorIdentity.mainSensorWasRemoved())"))
    }

    @Test
    fun phoneReconcilesDisplayEvenWhenLossAlarmIsOff() {
        val afterAlarmScheduling = after(phone, "LossOfSensorAlarm.setalarm(Applic.app, nexttime);")
        assertTrue(afterAlarmScheduling.contains("Notify.refreshAfterDisplaySourcesChanged()"))
        assertTrue(afterAlarmScheduling.contains("GlucoseWidget.refreshAfterPrimaryTimeout()"))
        assertFalse(watch.contains("Notify.refreshAfterDisplaySourcesChanged()"))
    }
}
