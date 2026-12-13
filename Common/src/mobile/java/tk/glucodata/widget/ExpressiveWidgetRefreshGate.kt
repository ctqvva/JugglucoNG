package tk.glucodata.widget

/** Coalesces readings received while a home-screen widget is not visible. */
internal class ExpressiveWidgetRefreshGate {
    private var deferred = false

    @Synchronized
    fun onReadingUpdate(interactive: Boolean, forced: Boolean): Boolean {
        if (!interactive && !forced) {
            deferred = true
            return false
        }
        deferred = false
        return true
    }

    @Synchronized
    fun onScreenOn(): Boolean {
        val refresh = deferred
        deferred = false
        return refresh
    }
}
