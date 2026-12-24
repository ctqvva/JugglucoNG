package tk.glucodata;

/** Pure launch ordering used by Notify and unit tests. */
final class AlarmLaunchStrategy {
    /** Build.VERSION_CODES.Q, kept as a plain int so tests need no Android stubs. */
    private static final int FIRST_BACKGROUND_START_LIMIT_SDK = 29;

    private AlarmLaunchStrategy() {
    }

    static boolean shouldAttemptDirectStart() {
        return true;
    }

    /**
     * Whether a direct activity start can be trusted to open the alarm window. Since
     * Android 10 a start from the background is dropped without an exception unless the
     * app may draw over other apps, so an unlocked screen alone proves nothing.
     */
    static boolean isDirectStartReliable(boolean appInFront, boolean interactiveAndUnlocked, boolean wearable,
            int sdkInt, boolean canDrawOverlays) {
        if (appInFront) {
            return true;
        }
        return interactiveAndUnlocked
                && (wearable || sdkInt < FIRST_BACKGROUND_START_LIMIT_SDK || canDrawOverlays);
    }

    /**
     * Whether Alarm mode may hold its notification back while the window opens. On the phone
     * the full-screen notification is the dependable route whenever a direct start is not.
     * The watch keeps its own queued launch.
     */
    static boolean isWindowExpected(boolean startedOrQueued, boolean directStartIsReliable, boolean wearable) {
        return startedOrQueued && (directStartIsReliable || wearable);
    }

    static boolean shouldQueueBackup(boolean directStartIsReliable) {
        return !directStartIsReliable;
    }
}
