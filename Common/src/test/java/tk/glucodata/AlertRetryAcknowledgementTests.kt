package tk.glucodata

import java.io.File
import java.net.URLClassLoader
import javax.tools.ToolProvider
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Test

/** Execute Notify's retry callbacks unchanged with a controllable main-thread queue. */
class AlertRetryAcknowledgementTests {
    @Test fun recoveryCannotReplaceAnyOtherFamilyDeliveredOnTheSameReading() {
        for (kind in listOf(0, 1, 5, 6, 7, 8, 9, 10, 11, 12, 13)) {
            val h = harness()
            invoke(h, "startEmpty")
            queue(h, kind)
            queue(h, 14)
            invoke(h, "drain")
            assertEquals("kind=$kind", listOf("start:$kind", "end:$kind"),
                compiled.getField("deliveries").get(h))
            assertEquals(1, compiled.getMethod("firings").invoke(h))
            assertEquals(kind, compiled.getMethod("sessionKind").invoke(h))
        }
    }

    @Test fun recoveryPreservesAnExistingRetryOwnerWithoutCountingAFiring() {
        val h = harness() // An outstanding high retry, with no notification/audio yet.
        queue(h, 14)
        invoke(h, "drain")
        assertEquals(0, count(h))
        assertEquals(0, compiled.getMethod("firings").invoke(h))
        assertEquals(1, compiled.getMethod("sessionKind").invoke(h))
    }

    @Test fun recoveryCannotReplaceAVisibleSilentAlertOrSoundWithoutANotification() {
        for (field in listOf("presentedStandardAlertKind", "lastalarm")) {
            val h = harness()
            invoke(h, "startEmpty")
            compiled.getField(field).setInt(null, 12)
            compiled.getMethod("activateEpisode", Int::class.javaPrimitiveType).invoke(h, 12)
            queue(h, 14)
            invoke(h, "drain")
            assertEquals(field, 0, count(h))
            assertEquals(12, compiled.getField(field).getInt(null))
        }
        for (field in listOf("presentedCustomAlert", "alarmUiVisible")) {
            val h = harness()
            invoke(h, "startEmpty")
            compiled.getField(field).setBoolean(null, true)
            queue(h, 14)
            invoke(h, "drain")
            assertEquals(field, 0, count(h))
        }
    }

    @Test fun resolvedOrDismissedStandardPresentationDoesNotPermanentlyBlockRecovery() {
        for (action in listOf("resolvePresentedEpisode", "dismissPresentedEpisode")) {
            val h = harness()
            invoke(h, "startEmpty")
            compiled.getField("presentedStandardAlertKind").setInt(null, 1)
            compiled.getMethod("activateEpisode", Int::class.javaPrimitiveType).invoke(h, 1)
            invoke(h, action)
            // The old notification metadata remains, but there is no live episode,
            // sounding alarm, window or retry owner left to protect.
            queue(h, 14)
            invoke(h, "drain")
            assertEquals(action, 1, count(h))
            assertEquals(14, compiled.getMethod("sessionKind").invoke(h))
        }
    }

    @Test fun aResolvedPresentationStillCannotLetRecoveryInterruptSoundOrAnAlarmWindow() {
        for (field in listOf("lastalarm", "alarmUiVisible")) {
            val h = harness()
            invoke(h, "startEmpty")
            compiled.getField("presentedStandardAlertKind").setInt(null, 1)
            if (field == "lastalarm") compiled.getField(field).setInt(null, 1)
            else compiled.getField(field).setBoolean(null, true)
            queue(h, 14)
            invoke(h, "drain")
            assertEquals(field, 0, count(h))
        }
    }

    @Test fun recoveryRetriesReloadTheRecoverySpecificConfiguration() {
        val h = harness()
        invoke(h, "startEmpty")
        queue(h, 14)
        invoke(h, "drain")
        assertEquals(1, count(h))
        invoke(h, "disableRecoveryRetry")
        compiled.getMethod("timerFor", Int::class.javaPrimitiveType).invoke(h, 14)
        invoke(h, "drain")
        assertEquals(1, count(h))
        assertEquals(-1, compiled.getMethod("sessionKind").invoke(h))
    }

    @Test fun recoveryDismissalUsesItsOwnTypeAndDoesNotDismissAHigh() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "dismissRecovery")
        queue(h, 14)
        queue(h, 1)
        invoke(h, "drain")
        assertEquals(listOf("start:1", "end:1"), compiled.getField("deliveries").get(h))
    }

    @Test fun recoveryRetryCannotInterruptAnAlertThatArrivedAfterItsFirstDelivery() {
        val h = harness()
        invoke(h, "startEmpty")
        queue(h, 14)
        invoke(h, "drain")
        assertEquals(1, count(h))
        compiled.getField("presentedCustomAlert").setBoolean(null, true)
        compiled.getMethod("timerFor", Int::class.javaPrimitiveType).invoke(h, 14)
        invoke(h, "drain")
        assertEquals(1, count(h))
        assertEquals(-1, compiled.getMethod("sessionKind").invoke(h))
    }

    @Test fun recoveryMayReplaceLossAndHigherAlertsMayReplaceRecovery() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "loss")
        invoke(h, "drain")
        queue(h, 14)
        invoke(h, "drain")
        assertEquals(1, count(h))
        assertEquals(14, compiled.getMethod("sessionKind").invoke(h))
        queue(h, 0)
        invoke(h, "drain")
        assertEquals(2, count(h))
        assertEquals(0, compiled.getMethod("sessionKind").invoke(h))
    }

    @Test fun dismissalAfterTimerButBeforeMainDeliveryDropsTheRetry() {
        val h = harness()
        invoke(h, "timer")
        invoke(h, "cancel")
        invoke(h, "drain")
        assertEquals(0, count(h))
    }

    @Test fun replacingAnEpisodeWithTheSameKindDoesNotReviveItsQueuedRetry() {
        val h = harness()
        invoke(h, "timer")
        invoke(h, "cancel")
        invoke(h, "start")
        invoke(h, "drain")
        assertEquals(0, count(h))
        invoke(h, "timer")
        invoke(h, "drain")
        assertEquals(1, count(h))
    }

    @Test fun anOldTimerCannotClearOrDeliverTheReplacementSchedule() {
        val h = harness()
        invoke(h, "cancel")
        invoke(h, "start")
        invoke(h, "oldTimer")
        invoke(h, "drain")
        assertEquals(0, count(h))
        assertTrue(compiled.getField("scheduled").getBoolean(h))
    }

    @Test fun currentRetryDeliversOnceAndUsesTheLatestReading() {
        val h = harness()
        invoke(h, "refresh")
        invoke(h, "timer")
        invoke(h, "drain")
        assertEquals(1, count(h))
        assertEquals(250f, compiled.getField("value").getFloat(h))
        assertEquals("High 250", compiled.getField("message").get(h))
    }

    @Test fun aBackgroundLowCannotReplaceOrSoundDuringAHighRetryDelivery() {
        val h = harness()
        invoke(h, "interleaveLow")
        invoke(h, "timer")
        invoke(h, "drain")
        assertTrue(compiled.getField("ownerStayedHigh").getBoolean(h))
        assertEquals(listOf("start:1", "end:1", "start:0", "end:0"), compiled.getField("deliveries").get(h))
        assertEquals(60f, compiled.getField("value").getFloat(h))
    }

    @Test fun realLossDeliveryTracksItsKindForBothLocalAndRemoteActions() {
        val h = harness()
        invoke(h, "loss")
        invoke(h, "drain")
        assertEquals(4, compiled.getField("soundingKind").getInt(h))
        assertTrue(compiled.getMethod("lossCanBeAcknowledged").invoke(h) as Boolean)
    }

    @Test fun fallingReadingCancelsAnInitialHighBeforeAnyRetrySessionExists() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "queueHigh")
        invoke(h, "highFalling")
        invoke(h, "drain")
        assertEquals(0, count(h))
        assertEquals(0, compiled.getMethod("firings").invoke(h))
        // The fall ends without clearing the threshold episode: a fresh request
        // can still become the first genuine firing.
        invoke(h, "queueHigh")
        invoke(h, "drain")
        assertEquals(1, count(h))
        assertEquals(1, compiled.getMethod("firings").invoke(h))
    }

    @Test fun cancellingAnotherKindDoesNotDiscardTheQueuedHigh() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "queueHigh")
        invoke(h, "cancelLow")
        invoke(h, "drain")
        assertEquals(1, count(h))
    }

    @Test fun cancellingAllAlsoDropsInitialDeliveriesWithoutSessions() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "queueHigh")
        invoke(h, "cancelAll")
        invoke(h, "drain")
        assertEquals(0, count(h))
    }

    @Test fun realLossTestTriggerActivatesBeforeSnoozeAndSharedQuietGates() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "quietLoss")
        invoke(h, "loss")
        invoke(h, "drain")
        assertEquals(-1, compiled.getField("soundingKind").getInt(h))
        invoke(h, "testLoss")
        invoke(h, "drain")
        assertEquals(4, compiled.getField("soundingKind").getInt(h))
        assertEquals(0, compiled.getMethod("firings").invoke(h))
    }

    @Test fun bothVariantsKeepANewOutagePendingThroughALossSnooze() {
        for (variant in listOf("mobile", "wear")) {
            val h = harness()
            invoke(h, "startEmpty")
            invoke(h, "${variant}Tick")
            invoke(h, "drain")
            assertTrue(compiled.getField("saidloss").getBoolean(h))
            assertEquals(1, compiled.getField("lossSounds").getInt(h))
            invoke(h, "quietLoss")
            invoke(h, "newReading")
            repeat(2) {
                invoke(h, "${variant}Tick")
                invoke(h, "drain")
                assertFalse("$variant consumed a suppressed outage", compiled.getField("saidloss").getBoolean(h))
                assertEquals(1, compiled.getField("lossSounds").getInt(h))
            }
            invoke(h, "allowLoss") // Expiry without another reading or reset.
            invoke(h, "${variant}Tick")
            invoke(h, "drain")
            assertTrue(compiled.getField("saidloss").getBoolean(h))
            assertEquals(2, compiled.getField("lossSounds").getInt(h))
            invoke(h, "${variant}Tick")
            invoke(h, "drain")
            assertEquals(2, compiled.getField("lossSounds").getInt(h))
        }
    }

    @Test fun aRealOutageCannotBorrowTheActiveLossTestsQuietBypass() {
        val h = harness()
        invoke(h, "startEmpty")
        invoke(h, "quietLoss")
        invoke(h, "testLoss")
        invoke(h, "drain")
        assertEquals(1, compiled.getField("lossSounds").getInt(h))
        invoke(h, "newReading")
        invoke(h, "loss")
        invoke(h, "drain")
        assertEquals(1, compiled.getField("lossSounds").getInt(h))
        assertEquals(-1, compiled.getField("soundingKind").getInt(h))
        invoke(h, "allowLoss")
        invoke(h, "loss")
        invoke(h, "drain")
        assertEquals(2, compiled.getField("lossSounds").getInt(h))
        assertTrue(compiled.getMethod("lossCanBeAcknowledged").invoke(h) as Boolean)
    }

    private fun harness() = compiled.getConstructor().newInstance().also { invoke(it, "start") }
    private fun invoke(h: Any, method: String) { compiled.getMethod(method).invoke(h) }
    private fun count(h: Any) = compiled.getField("delivered").getInt(h)
    private fun queue(h: Any, kind: Int) =
        compiled.getMethod("queueKind", Int::class.javaPrimitiveType).invoke(h, kind)

    companion object {
        private var scratch: File? = null
        private var loader: URLClassLoader? = null
        @JvmStatic @AfterClass fun cleanup() { loader?.close(); scratch?.deleteRecursively() }

        private val compiled: Class<*> by lazy {
            val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .first { File(it, "Common/src/main/java/tk/glucodata/Notify.java").exists() }
            val source = File(root, "Common/src/main/java/tk/glucodata/Notify.java").readText()
            fun blockFrom(source: String, signature: String): String {
                val start = source.indexOf(signature)
                check(start >= 0) { signature }
                val open = source.indexOf('{', start)
                var depth = 1
                var end = open + 1
                while (depth > 0) {
                    when (source[end++]) { '{' -> depth++; '}' -> depth-- }
                }
                return source.substring(start, end)
            }
            fun block(signature: String) = blockFrom(source, signature)
            val handlers = listOf("mobile" to "Mobile", "wear" to "Wear").joinToString("\n") { (variant, name) ->
                blockFrom(File(root, "Common/src/$variant/java/tk/glucodata/${name}GlucoseAlarms.java").readText(),
                    "public    void handlealarm()")
                    .replace("handlealarm()", "${variant}Handle()")
                    .replace("tk.glucodata.glucosecomplication.WearComplicationValue", "WearComplicationValue")
            } + "\n" + blockFrom(File(root, "Common/src/main/java/tk/glucodata/SuperGlucoseAlarms.java").readText(),
                "public void setagealarm(final long numsec,long showtime)")
            val code = listOf(
                "private static final class AlertRetrySession",
                "private static void cancelRetryScheduleLocked()",
                "private static void cancelRetrySessionLocked(String reason)",
                "public static void cancelRetrySession(int kind, String reason)",
                "public static void cancelCurrentRetrySession(String reason)",
                "public static void testTrigger(int kind)",
                "private static void runOnAlertThread(Runnable task)",
                "private static void fireRetrySession(int expectedKind, long expectedGeneration)",
                "private static boolean isRecoveryBlocker(int kind)",
                "private static boolean isActivePresentedRecoveryBlocker(int kind)",
                "private static boolean suppressRecoveryDelivery(int kind)",
                "private static void deliverRetrySession(int expectedKind, long expectedGeneration)",
                "private void deliverInitialAlert(int kind, float value, String message, notGlucose glucose,",
                "private void syncRetrySession(int kind, float glvalue, String message, notGlucose strglucose, String type,",
                "private boolean lossofsignalalarm(int kind, int draw, String message, String type, boolean alarm, boolean manualTest)",
                "private void soundalarm(int kind, int draw, String message, String type, boolean alarm)",
                "public static boolean isPresentedStandardAlert(int kind)",
                "public static boolean isCurrentStandardAlert(int kind)",
                "public static void refreshRetryReading(int kind, float glucoseValue, float rate, String message, long readingTimeMs)"
            ).joinToString("\n", transform = ::block)
            val dir = java.nio.file.Files.createTempDirectory("alert-retry-ack").toFile().also { scratch = it }
            val javaFile = File(dir, "RetryHarness.java").apply { writeText("""
                import java.util.*;
                public class RetryHarness {
                    public int delivered;
                    public float value;
                    public String message;
                    public boolean scheduled;
                    static RetryHarness onenot;
                    static final Object retrySessionLock = new Object();
                    static AlertRetrySession activeRetrySession;
                    static long retryGeneration;
                    static final Map<Integer, Long> initialDeliveryGenerations = new HashMap<>();
                    static long initialDeliveryEpoch;
                    static long lastTestTime;
                    static Future retrySessionSchedule;
                    static boolean doLog = false;
                    static String LOG_ID = "test", pureglucoseformat = "test";
                    static Object usedlocale;
                    static java.util.Queue<Runnable> main = new java.util.concurrent.ConcurrentLinkedQueue<>();
                    static Thread mainThread;
                    public java.util.List<String> deliveries = new ArrayList<>();
                    public boolean interleave;
                    public boolean ownerStayedHigh;
                    public static int presentedStandardAlertKind = -1;
                    public static int lastalarm = -1;
                    public static boolean presentedCustomAlert, alarmUiVisible;
                    static String presentedCustomAlertId;
                    public int soundingKind = -1;
                    public int lossSounds;
                    public boolean saidloss;
                    public int legacyLossCalls;
                    boolean alertwatch = false;
                    boolean isWearable;
                    static String GLUCOSENOTIFICATION = "glucose";
                    static class Future { void cancel(boolean interrupt) {} }
                    static class notGlucose {
                        long time; String value; float rate;
                        notGlucose() {}
                        notGlucose(long time, String value, float rate, int generation) {}
                    }
                    static class Log { static void i(String tag, String text) {} static void d(String tag, String text) {} }
                    static class android { static class os {
                        static class Looper {
                            static final Object MAIN = new Object();
                            static Object getMainLooper() { return MAIN; }
                            static Object myLooper() { return Thread.currentThread() == mainThread ? MAIN : null; }
                        }
                        static class Handler {
                            Handler(Object looper) {}
                            void post(Runnable task) { main.add(task); }
                        }
                    } }
                    static class AlertType {
                        static final Map<Integer, AlertType> kinds = new HashMap<>();
                        static AlertType Companion = new AlertType(-1);
                        static AlertType LOSS = new AlertType(4);
                        static AlertType SIGNAL_RESTORED = new AlertType(14);
                        final int id;
                        AlertType(int id) { this.id = id; }
                        AlertType fromId(int kind) {
                            if (kind == 4) return LOSS;
                            if (kind == 14) return SIGNAL_RESTORED;
                            return kinds.computeIfAbsent(kind, AlertType::new);
                        }
                        int getNameResId() { return 0; }
                        boolean isLegacyOnlyId(int kind) { return false; }
                    }
                    static class AlertConfig {
                        final AlertType type;
                        AlertConfig() { this(null); }
                        AlertConfig(AlertType type) { this.type = type; }
                        boolean getEnabled() { return true; }
                        boolean getRetryEnabled() { return type != AlertType.SIGNAL_RESTORED || AlertRepository.recoveryRetryEnabled; }
                        boolean isActiveNow() { return true; }
                        int getRetryCount() { return 0; }
                    }
                    static class WearAlertSync {
                        static boolean suppressed;
                        static boolean isSuppressed(int kind) { return suppressed; }
                    }
                    static class AlertStateTracker {
                        static AlertStateTracker INSTANCE = new AlertStateTracker();
                        boolean pending, manual;
                        int firings;
                        Set<AlertType> episodes = new HashSet<>(), dismissed = new HashSet<>();
                        void allowNextTriggerForTest(AlertType type) { pending = true; }
                        boolean shouldTrigger(AlertType type, AlertConfig config) {
                            if (pending) { pending = false; manual = true; return true; }
                            return !SnoozeManager.snoozed && !WearAlertSync.suppressed;
                        }
                        boolean onAlertTriggered(AlertType type, AlertConfig config) {
                            firings++;
                            if (!manual) episodes.add(type);
                            return !manual;
                        }
                        boolean isManualTestActive(AlertType type) { return manual; }
                        void supersedeManualTest(AlertType type) { manual = false; }
                        boolean isDismissed(AlertType type) { return dismissed.contains(type); }
                        boolean isEpisodeActive(AlertType type) { return episodes.contains(type); }
                    }
                    static boolean isSameRetryFamily(int a, int b) { return a == b; }
                    static class AlertRepository {
                        static AlertRepository INSTANCE = new AlertRepository();
                        static boolean recoveryRetryEnabled = true;
                        AlertConfig loadConfig(AlertType type) { return new AlertConfig(type); }
                    }
                    static class SnoozeManager {
                        static SnoozeManager INSTANCE = new SnoozeManager();
                        static boolean snoozed;
                        boolean isSnoozed(AlertType type) { return snoozed; }
                    }
                    static class tk { static class glucodata { static class Applic { static int unit; } } }
                    static class Notify {
                        static RetryHarness onenot;
                        static long glucosetimeout = 60_000;
                        static void stoplossalarm() { onenot.soundingKind = -1; }
                        static void refreshAfterDisplaySourcesChanged() {}
                    }
                    static class SensorBluetooth { static void reconnectall() {} static void ensureCurrentSensorSelection() {} }
                    static class SensorIdentity {
                        static boolean hasMainSensor() { return true; }
                        static boolean mainSensorWasRemoved() { return false; }
                    }
                    static class View { void postInvalidate() {} }
                    static class Floating { static View floatview; }
                    static class SuperGattCallback {
                        static long lastfoundL = 1;
                        static Object previousglucose;
                        static boolean doWearInt = true;
                    }
                    static class Natives {
                        static long lastglucosetime() { return 1; }
                        static boolean shouldwakesender() { return false; }
                        static void wakestreamsender() {}
                    }
                    static boolean hasalarmloss() { return true; }
                    static long waitmmsec() { return 0; }
                    static class LossOfSensorAlarm { static void setalarm(Object app, long at) {} }
                    static class GlucoseWidget { static void refreshAfterPrimaryTimeout() {} }
                    static class WearInt { static void missingalarm(long at) { onenot.legacyLossCalls++; } }
                    static class MessageSender { static void sendwakestream() {} }
                    static class WearSync2 { static void requestSync() {} }
                    static class WearComplicationValue { static void updateall() {} }
                    public boolean lossalarm(long at) { return lossofsignalalarm(4, 0, "No reading", "LOSS", true, false); }
                    public void mobileTick() { isWearable = false; runOnAlertThread(() -> mobileHandle()); }
                    public void wearTick() { isWearable = true; runOnAlertThread(() -> wearHandle()); }
                    public void newReading() { setagealarm(1L, Notify.glucosetimeout); }
                    public void allowLoss() { SnoozeManager.snoozed = false; WearAlertSync.suppressed = false; }
                    static class Applic {
                        static int unit;
                        static Applic app = new Applic();
                        String getString(int id) { return "Test LOSS"; }
                    }
                    static class R { static class drawable { static int loss; } }
                    static class CurrentDisplaySource { static class Snapshot { float getPrimaryValue() { return 180; } } }
                    static class AlertTestValuePolicy {
                        static float resolve(AlertType type, AlertConfig config, boolean mmol, float value) { return 180; }
                    }
                    static CurrentDisplaySource.Snapshot resolveNotificationCurrentSnapshot() { return null; }
                    static float currentAlarmRate() { return Float.NaN; }
                    static class AlertTestSample { static Float rate(AlertType type) { return null; } }
                    static void asTestAlarm(Runnable body) { body.run(); }
                    static String glucosestr(float value) { return "" + value; }
                    static String buildTestAlertMessage(AlertType type, AlertConfig config, String label, float dummyValue) {
                        return type == AlertType.LOSS || type == AlertType.SIGNAL_RESTORED
                                ? label
                                : label + " " + glucosestr(dummyValue);
                    }
                    static String alertChannelForKind(int kind) { return "test"; }
                    static void allowNextAlertEffectsForTest() {}
                    void arrowglucosealarm(int kind, float value, String message, notGlucose glucose, String type, boolean alarm) {}
                    static class AlertDeliveryPolicy {
                        static String SYSTEM_ALARM = "SYSTEM_ALARM", BOTH = "BOTH";
                    }
                    static class MainActivity {
                        static MainActivity thisone;
                        static String showmessage;
                        void replaceDialogMessage(String text) {}
                    }
                    String getDeliveryMode(int kind) { return "NOTIFICATION_ONLY"; }
                    String normalizeDeliveryMode(String mode) { return mode; }
                    void launchOrQueueAlarmActivityResult(String value, String message, float rate, int kind, String custom, String mode) {}
                    void lossofsensornotification(int draw, String message, String type, boolean alarm) {}
                    void mksound(int kind) { soundingKind = kind; if (kind == 4) lossSounds++; }
                    void placelargenotification(int draw, String message, String type, boolean once) {}
                    void postWearAlert(String message, String type, int kind) {}
                    public void loss() { lossofsignalalarm(4, 0, "No reading", "LOSS", true, false); }
                    public boolean lossCanBeAcknowledged() { return isPresentedStandardAlert(4) && isCurrentStandardAlert(4); }
                    static void cancelQueuedAlarmActivityLaunch(int kind, String id, String reason) {}
                    static void supersedeAlarmWindowFallback() {}
                    static String format(Object locale, String format, float value) { return "" + value; }
                    static notGlucose copyGlucoseSnapshot(notGlucose original, float value) { return new notGlucose(); }
                    void deliverTriggeredAlert(int kind, float glucose, String text, notGlucose snapshot, String type) {
                        // Recording notification/audio sinks; the ownership/gating methods
                        // above are compiled unchanged from production Notify.
                        presentedStandardAlertKind = kind;
                        presentedCustomAlert = false;
                        lastalarm = kind;
                        deliveries.add("start:" + kind);
                        if (interleave && kind == 1) {
                            interleave = false;
                            Thread background = new Thread(() -> deliverInitialAlert(0, 60, "Low 60",
                                    new notGlucose(), "LOW", new AlertConfig(), true));
                            background.start();
                            try { background.join(2000); } catch (InterruptedException failure) { throw new AssertionError(failure); }
                            if (background.isAlive()) throw new AssertionError("background runtime blocked");
                            ownerStayedHigh = activeRetrySession.kind == 1;
                        }
                        delivered++; value = glucose; message = text;
                        deliveries.add("end:" + kind);
                    }
                    public void start() {
                        onenot = this;
                        Notify.onenot = this;
                        activeRetrySession = new AlertRetrySession(1, 180, new notGlucose(), "High 180", "HIGH", 1);
                        retrySessionSchedule = new Future(); scheduled = true;
                        presentedStandardAlertKind = lastalarm = -1;
                        presentedCustomAlert = alarmUiVisible = false;
                        AlertStateTracker.INSTANCE.firings = 0;
                        AlertStateTracker.INSTANCE.episodes.clear();
                        AlertStateTracker.INSTANCE.dismissed.clear();
                        AlertRepository.recoveryRetryEnabled = true;
                    }
                    public void cancel() { cancelRetrySessionLocked("dismiss"); }
                    public void timer() { fireRetrySession(1, retryGeneration); }
                    public void oldTimer() {
                        Future original = retrySessionSchedule;
                        fireRetrySession(1, retryGeneration - 1);
                        scheduled = retrySessionSchedule == original;
                    }
                    public void refresh() { refreshRetryReading(1, 250, 2, "High 250", 2L); }
                    public void drain() {
                        mainThread = Thread.currentThread();
                        try { Runnable task; while ((task = main.poll()) != null) task.run(); }
                        finally { mainThread = null; }
                    }
                    public void interleaveLow() { interleave = true; }
                    public void startEmpty() {
                        main.clear();
                        mainThread = null;
                        onenot = this;
                        Notify.onenot = this;
                        activeRetrySession = null;
                        initialDeliveryGenerations.clear();
                        initialDeliveryEpoch = 0;
                        lastTestTime = 0;
                        SnoozeManager.snoozed = false;
                        WearAlertSync.suppressed = false;
                        AlertStateTracker.INSTANCE.pending = false;
                        AlertStateTracker.INSTANCE.manual = false;
                        AlertStateTracker.INSTANCE.firings = 0;
                        AlertStateTracker.INSTANCE.episodes.clear();
                        AlertStateTracker.INSTANCE.dismissed.clear();
                        AlertRepository.recoveryRetryEnabled = true;
                        presentedStandardAlertKind = lastalarm = -1;
                        presentedCustomAlert = alarmUiVisible = false;
                    }
                    public void queueKind(int kind) { deliverInitialAlert(kind, 180, "Alert", new notGlucose(), "ALERT", AlertRepository.INSTANCE.loadConfig(AlertType.Companion.fromId(kind)), true); }
                    public void activateEpisode(int kind) { AlertStateTracker.INSTANCE.episodes.add(AlertType.Companion.fromId(kind)); }
                    public void resolvePresentedEpisode() { AlertStateTracker.INSTANCE.episodes.remove(AlertType.Companion.fromId(presentedStandardAlertKind)); }
                    public void dismissPresentedEpisode() { AlertStateTracker.INSTANCE.dismissed.add(AlertType.Companion.fromId(presentedStandardAlertKind)); }
                    public void disableRecoveryRetry() { AlertRepository.recoveryRetryEnabled = false; }
                    public void dismissRecovery() { AlertStateTracker.INSTANCE.dismissed.add(AlertType.SIGNAL_RESTORED); }
                    public int sessionKind() { return activeRetrySession == null ? -1 : activeRetrySession.kind; }
                    public void timerFor(int kind) { fireRetrySession(kind, retryGeneration); }
                    public void queueHigh() { deliverInitialAlert(1, 180, "High", new notGlucose(), "HIGH", new AlertConfig(), true); }
                    public void highFalling() { cancelRetrySession(1, "high-falling"); }
                    public void cancelLow() { cancelRetrySession(0, "resolved"); }
                    public void cancelAll() { cancelCurrentRetrySession("user-action"); }
                    public int firings() { return AlertStateTracker.INSTANCE.firings; }
                    public void quietLoss() { SnoozeManager.snoozed = true; WearAlertSync.suppressed = true; }
                    public void testLoss() { testTrigger(4); }
                    $code
                    $handlers
                }
            """.trimIndent()) }
            val output = java.io.ByteArrayOutputStream()
            val result = checkNotNull(ToolProvider.getSystemJavaCompiler()).run(null, output, output,
                "-d", dir.path, javaFile.path)
            check(result == 0) { output.toString() }
            URLClassLoader(arrayOf(dir.toURI().toURL())).also { loader = it }.loadClass("RetryHarness")
        }
    }
}
