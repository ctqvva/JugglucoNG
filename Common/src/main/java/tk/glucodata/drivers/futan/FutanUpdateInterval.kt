package tk.glucodata.drivers.futan

/**
 * Configurable live display update cadence for Futan CGM sensors.
 *
 * The sensor natively commits one authoritative 20-sample record every 5 minutes (300 s).
 * Intervals shorter than 5 minutes poll `SUB_CURRENT (0x0B)` between authoritative records
 * and compute non-committing `A2_rollBlend` shadow estimates anchored to the latest 5-minute
 * V2.1.16 algorithm state. At [MIN_5], additional `SUB_CURRENT` polling is disabled entirely.
 */
enum class FutanUpdateInterval(val seconds: Int) {
    SEC_15(15),
    SEC_30(30),
    MIN_1(60),
    MIN_2(120),
    MIN_3(180),
    MIN_5(300);

    val intervalMs: Long
        get() = seconds * 1_000L

    val requiresSubCurrentPolling: Boolean
        get() = this != MIN_5

    companion object {
        val DEFAULT: FutanUpdateInterval = MIN_1
        const val DEFAULT_SECONDS: Int = 60

        fun fromSeconds(seconds: Int): FutanUpdateInterval =
            entries.firstOrNull { it.seconds == seconds } ?: DEFAULT

        /**
         * Versioned, credential-free wire payload mirrored from phone to watch through
         * [tk.glucodata.WearPrefsSync]: `<FUTAN-alias>|<seconds>|<monotonicRevision>`.
         */
        data class MirroredSelection(
            val sensorAlias: String,
            val interval: FutanUpdateInterval,
            val revision: Long,
        ) {
            fun encode(): String = "$sensorAlias|${interval.seconds}|$revision"
        }

        fun encodeMirroredSelection(
            sensorId: String,
            interval: FutanUpdateInterval,
            revision: Long,
        ): String? {
            val alias = FutanLogRedaction.exportAlias(sensorId)
            if (alias.isEmpty() || revision <= 0L) return null
            return MirroredSelection(alias, interval, revision).encode()
        }

        fun parseMirroredSelection(raw: String?): MirroredSelection? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split('|')
            if (parts.size != 3) return null
            val alias = parts[0].trim()
            val seconds = parts[1].toIntOrNull() ?: return null
            val revision = parts[2].toLongOrNull() ?: return null
            if (!alias.startsWith(FutanLogRedaction.EXPORT_ALIAS_PREFIX) ||
                alias.length <= FutanLogRedaction.EXPORT_ALIAS_PREFIX.length
            ) {
                return null
            }
            val interval = entries.firstOrNull { it.seconds == seconds } ?: return null
            if (revision <= 0L) return null
            return MirroredSelection(alias, interval, revision)
        }
    }
}
