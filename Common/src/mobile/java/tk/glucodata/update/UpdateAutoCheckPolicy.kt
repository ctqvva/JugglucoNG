package tk.glucodata.update

/** The default is delayed, official-source metadata checks on fresh installs only. */
internal object UpdateAutoCheckPolicy {
    const val DEFAULT_DELAY_MS = 72L * 60 * 60 * 1_000

    fun defaultCheckAt(firstInstallMillis: Long, lastUpdateMillis: Long): Long =
        if (firstInstallMillis in 1..Long.MAX_VALUE - DEFAULT_DELAY_MS &&
            firstInstallMillis == lastUpdateMillis
        ) firstInstallMillis + DEFAULT_DELAY_MS else 0L

    fun isOfficialSource(source: String): Boolean =
        source == "https://github.com/ctqvva/JugglucoNG" || source == "https://github.com/ctqvva/Glucy"

    fun delayMillis(
        explicitChoice: Boolean?,
        legacyIntroAnswered: Boolean,
        defaultCheckAtMillis: Long,
        officialDefaultSource: Boolean,
        nowMillis: Long
    ): Long? = when {
        explicitChoice == true -> 0L
        explicitChoice == false || legacyIntroAnswered -> null
        !officialDefaultSource || defaultCheckAtMillis <= 0L -> null
        else -> (defaultCheckAtMillis - nowMillis.coerceAtLeast(0L)).coerceIn(0L, DEFAULT_DELAY_MS)
    }
}
