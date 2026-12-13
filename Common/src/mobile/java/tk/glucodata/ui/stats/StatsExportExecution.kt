package tk.glucodata.ui.stats

import kotlinx.coroutines.CancellationException

/** Include report preparation in the same failure and busy-state boundary as writing. */
internal suspend fun <T> runStatsExport(
    setExporting: (Boolean) -> Unit,
    export: suspend () -> Result<T>,
): Result<T> {
    setExporting(true)
    return try {
        Result.success(export().getOrThrow())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    } finally {
        setExporting(false)
    }
}
