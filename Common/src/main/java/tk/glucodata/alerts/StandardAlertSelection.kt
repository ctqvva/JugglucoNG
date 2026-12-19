package tk.glucodata.alerts

internal object StandardAlertSelection {
    /** Delivers the first active type in [priority] that still wants to fire;
     *  otherwise the first active type (state bookkeeping only); null when
     *  nothing is active. */
    fun deliveryOwner(
        priority: List<AlertType>,
        activeTypes: Set<AlertType>,
        shouldTryFire: (AlertType) -> Boolean
    ): AlertType? = priority.firstOrNull { it in activeTypes && shouldTryFire(it) }
        ?: priority.firstOrNull { it in activeTypes }
}
