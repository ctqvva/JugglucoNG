package tk.glucodata

/** Optional consumer of fresh readings received by the local Wear BLE driver. */
object WearNightscoutUploadAccess {
    fun interface Output {
        fun offer(sensor: String, sampleMs: Long)
    }

    /** Applies credentials the phone pushed ([WearNightscoutCredentialSync]); only a wear build registers one. */
    fun interface CredentialsApplier {
        /** True when the settings were stored; false on any rejection. */
        fun apply(url: String, token: String): Boolean
    }

    @Volatile private var output: Output? = null
    @Volatile private var applier: CredentialsApplier? = null

    @JvmStatic
    fun register(consumer: Output) {
        output = consumer
    }

    @JvmStatic
    fun registerApplier(registered: CredentialsApplier) {
        applier = registered
    }

    fun offer(sensor: String?, sampleMs: Long) {
        if (!sensor.isNullOrBlank()) output?.offer(sensor, sampleMs)
    }

    /** True when an applier took the settings; false with none registered or on rejection. */
    fun applyCredentials(url: String, token: String): Boolean = applier?.apply(url, token) ?: false
}
