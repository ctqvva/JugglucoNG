package tk.glucodata.update

/** Default-on metadata checks for fresh official-source installs; preserve earlier choices. */
internal object UpdateAutoCheckPolicy {
    const val DEFAULT_INTERVAL_HOURS = 24
    val INTERVAL_HOURS = listOf(24, 48, 72, 168)

    fun intervalHours(stored: Int): Int = stored.takeIf { it in INTERVAL_HOURS } ?: DEFAULT_INTERVAL_HOURS

    fun defaultEnabled(firstInstallMillis: Long, lastUpdateMillis: Long): Boolean =
        firstInstallMillis > 0L && firstInstallMillis == lastUpdateMillis

    fun isOfficialSource(source: String): Boolean =
        source == "https://github.com/ctqvva/JugglucoNG" || source == "https://github.com/ctqvva/Glucy"

    fun enabled(
        explicitChoice: Boolean?,
        legacyIntroAnswered: Boolean,
        freshInstallDefault: Boolean,
        officialDefaultSource: Boolean,
    ): Boolean = explicitChoice ?: (!legacyIntroAnswered && freshInstallDefault && officialDefaultSource)
}
