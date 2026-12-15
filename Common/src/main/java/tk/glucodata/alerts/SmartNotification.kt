package tk.glucodata.alerts

import tk.glucodata.WearAlertConfigSync

data class SmartNotificationSettings(
    val enabled: Boolean = true,
    val quietMinutes: Int = 15,
    val lookbackMinutes: Int = 5,
) {
    companion object {
        val durationRange = 1..60
        val lookbackRange = 1..30
    }

    fun delayDeadline(crossedAt: Long, bolusAt: Long): Long? {
        if (!enabled || bolusAt <= 0L || bolusAt > crossedAt) return null
        if (crossedAt - bolusAt > lookbackMinutes * 60_000L) return null
        return crossedAt + quietMinutes * 60_000L
    }
}

data class SmartNotificationBolus(val observedAt: Long = 0, val bolusAt: Long = 0)

/** In-memory evidence of a recorded rapid bolus. Missing evidence leaves alerts eligible. */
internal object SmartNotification {
    @Volatile
    private var latest = SmartNotificationBolus()

    fun snapshot(): SmartNotificationBolus = latest

    @Synchronized
    fun updateLocalBolus(bolusAt: Long) {
        if (latest.observedAt != 0L && latest.bolusAt == bolusAt) return
        latest = SmartNotificationBolus(maxOf(System.currentTimeMillis(), latest.observedAt + 1), bolusAt)
        WearAlertConfigSync.push()
    }

    @Synchronized
    fun applyPhoneBolus(snapshot: SmartNotificationBolus) {
        if (snapshot.observedAt > latest.observedAt) latest = snapshot
    }
}
