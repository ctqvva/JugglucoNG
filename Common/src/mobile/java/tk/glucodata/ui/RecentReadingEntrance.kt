package tk.glucodata.ui

/** Recognize a new leading row without treating a history snapshot as a stream of inserts. */
internal class RecentReadingEntrance {
    private var latestAppliedMs: Long? = null

    fun shouldAnimate(headMs: Long?, resumedAtMs: Long?): Boolean =
        headMs != null && resumedAtMs != null && headMs >= resumedAtMs &&
            latestAppliedMs?.let { headMs > it } == true

    fun recordHead(headMs: Long?) {
        if (headMs != null && latestAppliedMs?.let { headMs <= it } != true) {
            latestAppliedMs = headMs
        }
    }
}
