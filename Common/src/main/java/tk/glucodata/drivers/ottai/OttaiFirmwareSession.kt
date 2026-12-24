@file:Suppress("DEPRECATION", "MissingPermission")

package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.SensorBluetooth
import tk.glucodata.logi

/** How long the session looks for an unseen sensor's advertisement before connecting directly. */
private const val ADVERTISEMENT_SCAN_MS = 20_000L
private const val RETRY_ADVERTISEMENT_SCAN_MS = 10_000L
private const val POST_UPDATE_SCAN_WINDOW_MS = 60_000L
private const val POST_UPDATE_RESCAN_DELAY_MS = 1_500L
// Android's GATT_CONNECTION_TIMEOUT (0x93), delivered before STATE_CONNECTED in the field trace.
private const val GATT_CONNECTION_TIMEOUT = 0x93
private const val OTTAI_SETUP_LINK_TIMEOUT = "setup_connect_timeout_status=147"

/**
 * Android only knows an LE device's address type after it has seen it advertise. Until then
 * ([BluetoothDevice.DEVICE_TYPE_UNKNOWN]) a direct connect to the bare address can never link.
 */
internal fun ottaiFirmwareNeedsAdvertisement(deviceType: Int): Boolean =
    deviceType == BluetoothDevice.DEVICE_TYPE_UNKNOWN

/**
 * One dialog owns one serial BLE client. It is never registered as a managed sensor and cannot
 * activate. Closing it invalidates every outstanding GATT/network completion before releasing it;
 * successful shutdown lets the advisory cloud report finish without retaining BLE or the handler.
 */
internal class OttaiFirmwareSession private constructor(
    private val context: Context,
    private val sensorId: String,
    private val address: String,
    materials: OttaiRegistry.DeviceMaterials,
    mode: OttaiFirmwareMode,
    prepareForSetup: Boolean,
    publish: (OttaiFirmwareState) -> Unit,
) : OttaiFirmwareIo {
    private class RebootVerification(val deadlineMs: Long) {
        var canRetry = true
        fun remainingMs() = deadlineMs - SystemClock.elapsedRealtime()
    }
    private val thread = HandlerThread("OttaiFirmware").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val otaCloud = lazy { OttaiCloudClient.OtaClient(context) }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            try { task.run() }
            finally { if (otaCloud.isInitialized()) otaCloud.value.close() }
        }, "OttaiFirmwareCloud")
    }
    private var closed = false
    private val discardLock = Any()
    private val pendingDiscards = mutableListOf<(Result<Unit>) -> Unit>()
    private var generation = 0
    private var gatt: BluetoothGatt? = null
    private var mtu = 23
    private var connectCompletion: ((Result<OttaiFirmwareGatt>) -> Unit)? = null
    private var readCompletion: ((Result<ByteArray>) -> Unit)? = null
    private var writeCompletion: ((Result<Unit>) -> Unit)? = null
    private var finishOnDisconnect: (() -> Unit)? = null
    private var rebootVerification: RebootVerification? = null
    private var expected: UUID? = null
    private var expectedService: UUID? = null
    private var operationTimeout: Runnable? = null
    private var discoveryStarted = false
    private var linkEstablished = false
    private var retriedInitialConnect = false
    private var discoveryGate: OttaiFirmwareDiscovery? = null
    private var advertisementScanner: BluetoothLeScanner? = null
    private var advertisementScan: ScanCallback? = null
    private val recovery = AtomicFile(File(context.filesDir, "ottai-ota/$sensorId.bin"))
    private val controller = OttaiFirmwareController(sensorId, materials, this, mode, prepareForSetup) { state ->
        main.post { publish(state) }
    }

    fun install() { handler.post { controller.install() } }
    fun prepareOnly() { handler.post { controller.prepareOnly() } }
    fun retryOffer() { handler.post { controller.retryOffer() } }
    fun recheckWithCloudAuth() { handler.post { controller.recheckWithCloudAuth() } }
    fun dispose() { handler.post { controller.close() } }

    suspend fun closeAndAwaitRelease() {
        dispose()
        withContext(Dispatchers.IO) { thread.join() }
    }

    fun discardRecovery(done: (Result<Unit>) -> Unit) {
        synchronized(discardLock) {
            if (closed) {
                completeDiscards(listOf(done)) { discardPendingTransfer(context, sensorId) }
                return
            }
            // Register before posting: close() can remove an accepted Handler message.
            pendingDiscards += done
            if (!handler.post {
                val requests = synchronized(discardLock) { takePendingDiscards() }
                completeDiscards(requests) { check(controller.discardRecovery()) { "transfer_in_progress" } }
            }) close(completed = false)
        }
    }

    /** Caller holds discardLock; claiming requests prevents reentrant close() completing twice. */
    private fun takePendingDiscards() = pendingDiscards.toList().also { pendingDiscards.clear() }

    private fun completeDiscards(requests: List<(Result<Unit>) -> Unit>, discard: () -> Unit) {
        if (requests.isEmpty()) return
        val result = runCatching(discard)
        main.post { requests.forEach { it(result) } }
    }

    companion object {
        private fun preparationPrefs(context: Context) = context.getSharedPreferences("ottai-preparation", Context.MODE_PRIVATE)

        fun hasPendingPreparation(context: Context, sensorId: String): Boolean =
            preparationPrefs(context).contains(OttaiConstants.canonicalSensorId(sensorId))

        fun hasPendingSetup(context: Context, sensorId: String): Boolean =
            hasPendingTransfer(context, sensorId) || hasPendingPreparation(context, sensorId)

        internal fun markPreparation(context: Context, sensorId: String, address: String, version: String) {
            val id = OttaiConstants.canonicalSensorId(sensorId)
            require(OttaiConstants.looksLikeMac(id) && OttaiOtaProtocol.version(version) != null)
            val ble = requireNotNull(OttaiConstants.normalizeBleAddress(address))
            require(preparationPrefs(context).edit().putString(id, "$ble|$version").commit()) { "preparation_save" }
        }

        private fun clearPreparation(context: Context, sensorId: String) {
            require(preparationPrefs(context).edit().remove(OttaiConstants.canonicalSensorId(sensorId)).commit()) { "preparation_clear" }
        }

        internal fun preparationMaterials(version: String, cached: OttaiRegistry.DeviceMaterials,
            refresh: () -> OttaiRegistry.DeviceMaterials): OttaiRegistry.DeviceMaterials = try {
            refresh()
        } catch (error: Exception) {
            if (Thread.currentThread().isInterrupted ||
                error is InterruptedException || (error is OttaiOtaCloudException && error.diagnostic == "cancelled")) throw error
            val minor = OttaiOtaProtocol.minor(version)
            val reusable = cached.authKeys != null && OttaiOtaProtocol.materialsVersionMatches(version, cached.deviceVersion) &&
                minor >= 0 && (minor < 6 || runCatching { OttaiOtaProtocol.coefficientPacket(cached.coefficient) }.isSuccess) &&
                (minor < 8 || (cached.calibrationValueK?.isFinite() == true && cached.calibrationValueB?.isFinite() == true))
            if (!reusable) throw error
            cached
        }

        internal fun savePreparedMaterials(context: Context, sensorId: String,
            fresh: OttaiRegistry.DeviceMaterials): OttaiRegistry.DeviceMaterials {
            // bindV3 can echo its request timestamp. The managed owner derives the start from BLE.
            val prepared = fresh.copy(activeTimeMs = 0L)
            require(OttaiRegistry.saveMaterials(context, sensorId, prepared)) { "materials_save" }
            return prepared
        }

        fun hasPendingTransfer(context: Context, sensorId: String): Boolean {
            val id = OttaiConstants.canonicalSensorId(sensorId)
            if (!OttaiConstants.looksLikeMac(id)) return false
            val file = File(context.filesDir, "ottai-ota/$id.bin")
            return file.exists() || File(file.path + ".bak").exists()
        }

        fun pendingMode(context: Context, sensorId: String, address: String): OttaiFirmwareMode? = runCatching {
            val id = OttaiConstants.canonicalSensorId(sensorId)
            require(OttaiConstants.looksLikeMac(id))
            val ble = requireNotNull(OttaiConstants.normalizeBleAddress(address))
            if (!hasPendingTransfer(context, id) && hasPendingPreparation(context, id)) {
                val saved = requireNotNull(preparationPrefs(context).getString(id, null)).split('|', limit = 2)
                require(saved.size == 2 && saved[0] == ble && OttaiOtaProtocol.version(saved[1]) != null)
                return@runCatching OttaiFirmwareMode.PREACTIVATION
            }
            DataInputStream(AtomicFile(File(context.filesDir, "ottai-ota/$id.bin")).openRead()).use {
                OttaiFirmwareJournal.read(it, id, ble).mode
            }
        }.getOrNull()

        fun discardPendingTransfer(context: Context, sensorId: String) {
            val id = OttaiConstants.canonicalSensorId(sensorId)
            require(OttaiConstants.looksLikeMac(id))
            AtomicFile(File(context.filesDir, "ottai-ota/$id.bin")).delete()
            clearPreparation(context, id)
            require(!hasPendingTransfer(context, id)) { "recovery_discard" }
        }

        fun hasManagedOwner(context: Context, sensorId: String): Boolean =
            OttaiRegistry.findRecord(context, sensorId) != null || SensorBluetooth.mygatts().any { callback ->
                callback is OttaiDriver && callback.matchesManagedSensorId(sensorId)
            }

        fun start(context: Context, sensorId: String, address: String,
            mode: OttaiFirmwareMode = OttaiFirmwareMode.PREACTIVATION,
            prepareForSetup: Boolean = false,
            publish: (OttaiFirmwareState) -> Unit): OttaiFirmwareSession? {
            val id = OttaiConstants.canonicalSensorId(sensorId)
            val ble = OttaiConstants.normalizeBleAddress(address) ?: return null
            if (!OttaiConstants.looksLikeMac(id)) return null
            if (prepareForSetup && (mode != OttaiFirmwareMode.PREACTIVATION || hasPendingTransfer(context, id))) return null
            val materials = OttaiRegistry.loadMaterials(context, id)
            // A validated saved package and local keys can recover without an available account.
            // New experiments still require the signed-in regional session.
            if (!OttaiCloudClient.loadOtaSession(context) &&
                !(hasPendingSetup(context, id) && materials.authKeys != null)) return null
            if (hasPendingPreparation(context, id) && !hasPendingTransfer(context, id) &&
                pendingMode(context, id, ble) == null) return null
            // A managed owner could reconnect and consume activation intent in parallel.
            if (hasManagedOwner(context, id)) return null
            // Setup no longer starts the wizard-owned legacy bootstrap, so this flag has no live
            // owner: it survives only from an older build killed mid-bootstrap. Nothing else can
            // clear it before keys exist, so refusing here would block this sensor indefinitely.
            // A managed owner that could act on it is excluded above.
            if (OttaiRegistry.isV3CredentialBootstrapPending(context, id)) {
                OttaiRegistry.setV3CredentialBootstrapPending(context, id, false)
            }
            // Fresh OTA must precede bindV3. Its server-authenticated BLE handshake does
            // not require fetching account-bound credentials first.
            if (materials.authKeys == null && mode != OttaiFirmwareMode.PREACTIVATION) return null
            return OttaiFirmwareSession(context.applicationContext, id, ble, materials, mode, prepareForSetup, publish).also { session ->
                session.handler.post { session.controller.start() }
            }
        }
    }

    override fun connect(done: (Result<OttaiFirmwareGatt>) -> Unit) = connect(done, afterTimeout = false)

    override fun connectAfterUpdate(done: (Result<OttaiFirmwareGatt>) -> Unit) {
        val verification = RebootVerification(SystemClock.elapsedRealtime() + POST_UPDATE_SCAN_WINDOW_MS)
        connect(done, afterTimeout = false, verification = verification)
    }

    private fun connect(done: (Result<OttaiFirmwareGatt>) -> Unit, afterTimeout: Boolean,
        verification: RebootVerification? = null) {
        if (closed) return
        disconnect()
        rebootVerification = verification
        connectCompletion = done
        mtu = 23
        discoveryStarted = false
        linkEstablished = false
        log("connect address=$address")
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter?.isEnabled != true) { controller.fail("bluetooth_off"); return }
        val known = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            ?: run { controller.fail("connect_start"); return }
        val freshAdvertisementRequired = afterTimeout || verification != null
        if (!freshAdvertisementRequired && !ottaiFirmwareNeedsAdvertisement(known.type)) { connectGatt(known); return }
        // A QR-scanned or typed ID gives an address Android has never seen advertising. A direct
        // connect then guesses the LE address type and waits out the stack's timeout, while the
        // same sensor picked from the nearby list connects at once. Find the advertisement first
        // and connect from it, as the list does.
        fun scanUnavailable(code: String) {
            when {
                verification != null -> controller.fail(code)
                afterTimeout -> controller.fail(OTTAI_SETUP_LINK_TIMEOUT)
                else -> connectGatt(known)
            }
        }
        val scanMs = verification?.remainingMs() ?: if (afterTimeout) RETRY_ADVERTISEMENT_SCAN_MS else ADVERTISEMENT_SCAN_MS
        if (scanMs <= 0) { scanUnavailable("ota_reboot_advertisement_timeout"); return }
        val scanner = adapter.bluetoothLeScanner ?: run { scanUnavailable("ota_reboot_scan_unavailable"); return }
        val token = generation
        lateinit var scan: ScanCallback
        val finish: (BluetoothDevice?, String) -> Unit = { device, failure ->
            if (advertisementScan === scan) {
                stopAdvertisementScan()
                if (token == generation && !closed) {
                    if (device == null) scanUnavailable(failure)
                    else if (verification != null && verification.remainingMs() <= 0) scanUnavailable("ota_reboot_advertisement_timeout")
                    else connectGatt(device, afterTimeout)
                }
            }
        }
        scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (!result.device.address.equals(address, ignoreCase = true) || (freshAdvertisementRequired && !result.isConnectable)) return
                handler.post {
                    log("advertisement_seen rssi=${result.rssi}")
                    finish(result.device, "")
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    log("advertisement_scan_failed code=$errorCode")
                    finish(null, "ota_reboot_scan_failed=$errorCode")
                }
            }
        }
        val started = runCatching {
            scanner.startScan(
                listOf(ScanFilter.Builder().setDeviceAddress(address).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scan,
            )
        }.isSuccess
        if (!started) { scanUnavailable("ota_reboot_scan_start"); return }
        advertisementScanner = scanner
        advertisementScan = scan
        log("advertisement_scan address=$address")
        // The initial QR scan can fall back to a direct connect. A timeout recovery only
        // tries a fresh connectable advertisement, even if Android still remembers the device.
        handler.postDelayed({
            if (advertisementScan === scan) log("advertisement_not_seen")
            finish(null, "ota_reboot_advertisement_timeout")
        }, scanMs)
    }

    private fun connectGatt(device: BluetoothDevice, afterTimeout: Boolean = false) {
        log("connect_gatt type=${device.type}")
        runCatching {
            // This callback handler also serializes callbacks on pre-API-33 devices.
            gatt = device.connectGatt(context, false, callbacks,
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
            require(gatt != null) { "connect_start" }
            if (rebootVerification != null) armTimeout("ota_reboot_link_timeout", 20_000L)
            else if (afterTimeout) armTimeout(OTTAI_SETUP_LINK_TIMEOUT, 20_000L)
            else armTimeout("connect_timeout", 60_000L)
        }.onFailure { failConnection("connect_start") }
    }

    private fun failConnection(code: String) {
        val verification = rebootVerification
        val done = connectCompletion
        if (verification != null && done != null && verification.canRetry &&
            verification.remainingMs() > POST_UPDATE_RESCAN_DELAY_MS) {
            verification.canRetry = false
            log("ota_reboot_rescan reason=$code")
            disconnect()
            val owner = generation
            handler.postDelayed({
                if (!closed && generation == owner) connect(done, afterTimeout = false, verification = verification)
            }, POST_UPDATE_RESCAN_DELAY_MS)
        } else controller.fail(code)
    }

    private fun stopAdvertisementScan() {
        val scan = advertisementScan ?: return
        advertisementScan = null
        runCatching { advertisementScanner?.stopScan(scan) }
        advertisementScanner = null
    }

    override fun rediscover(done: (Result<OttaiFirmwareGatt>) -> Unit) {
        val current = gatt
        if (!idle() || current == null) { controller.fail("rediscovery_unavailable"); return }
        discoveryGate?.close()
        discoveryGate = null
        connectCompletion = done
        discoveryStarted = false
        armTimeout("rediscovery_timeout")
        discover(current)
    }

    private fun discover(current: BluetoothGatt) {
        if (closed || gatt !== current || discoveryStarted) return
        discoveryStarted = true
        val started = runCatching { current.discoverServices() }.getOrDefault(false)
        log("discovery_requested started=$started mtu=$mtu")
        if (started) armTimeout("discovery_timeout") else failConnection("discovery_start")
    }

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(current: BluetoothGatt, status: Int, newState: Int) = dispatch(current) {
            log("connection status=$status state=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                val finish = finishOnDisconnect
                if (newState == BluetoothProfile.STATE_DISCONNECTED && finish != null) {
                    finishOnDisconnect = null
                    finish()
                    return@dispatch
                }
                val done = connectCompletion
                val initialTimeout = rebootVerification == null && status == GATT_CONNECTION_TIMEOUT && !linkEstablished &&
                    controller.state.stage == OttaiFirmwareStage.CONNECTING
                if (initialTimeout && !retriedInitialConnect && done != null) {
                    retriedInitialConnect = true
                    log("connection_timeout_retry=wait_for_advertisement")
                    connect(done, afterTimeout = true)
                } else if (linkEstablished && controller.state.stage in setOf(OttaiFirmwareStage.READY,
                        OttaiFirmwareStage.NO_UPDATE, OttaiFirmwareStage.PREPARATION_READY)) {
                    controller.linkLost("disconnected_status=$status")
                } else {
                    failConnection(if (initialTimeout) OTTAI_SETUP_LINK_TIMEOUT else "disconnected_status=$status")
                }
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                linkEstablished = true
                current.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                // Like the normal driver, defer discovery until the last MTU callback settles.
                // Starting on the first of two callbacks can lose service discovery on Mi9T.
                discoveryGate?.close()
                val gate = OttaiFirmwareDiscovery(::after) { discover(current) }
                discoveryGate = gate
                val requested = current.requestMtu(247)
                log("mtu_requested started=$requested")
                gate.connected(requested)
            }
        }

        override fun onMtuChanged(current: BluetoothGatt, value: Int, status: Int) = dispatch(current) {
            if (status == BluetoothGatt.GATT_SUCCESS && value >= 23) mtu = value
            log("mtu=$mtu status=$status")
            discoveryGate?.mtuChanged()
        }

        override fun onServicesDiscovered(current: BluetoothGatt, status: Int) = dispatch(current) {
            if (!discoveryStarted || connectCompletion == null) {
                log("discovery_callback_ignored status=$status")
                return@dispatch
            }
            log("discovery_callback status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) { failConnection("discovery_status=$status"); return@dispatch }
            current.services.forEach { service ->
                log("service=${service.uuid} chars=${service.characteristics.joinToString { "${it.uuid}:${it.properties}" }}")
            }
            val hasOta = characteristic(OttaiConstants.SERVICE_OTA, OttaiConstants.CHAR_OTA_CONTROL) != null &&
                characteristic(OttaiConstants.SERVICE_OTA, OttaiConstants.CHAR_OTA_DATA) != null
            val normal = characteristic(OttaiConstants.SERVICE_DEVICE_INFO, OttaiConstants.CHAR_SOFTWARE_VERSION) != null &&
                current.getService(OttaiConstants.SERVICE_AUTH) != null && current.getService(OttaiConstants.SERVICE_CGM) != null
            if (!normal && !hasOta) { controller.fail("services_missing"); return@dispatch }
            if (!normal && rebootVerification != null) { failConnection("still_in_bootloader"); return@dispatch }
            cancelTimeout()
            rebootVerification = null
            val done = connectCompletion
            connectCompletion = null
            done?.invoke(Result.success(OttaiFirmwareGatt(mtu, !normal, hasOta)))
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(current: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            readResult(current, ch, ch.value?.copyOf() ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(current: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            readResult(current, ch, value.copyOf(), status)
        }

        override fun onCharacteristicWrite(current: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = dispatch(current) {
            if (ch.uuid != expected || ch.service?.uuid != expectedService || writeCompletion == null) return@dispatch
            cancelTimeout()
            finishOnDisconnect = null
            expected = null
            expectedService = null
            val done = writeCompletion
            writeCompletion = null
            if (status == BluetoothGatt.GATT_SUCCESS) done?.invoke(Result.success(Unit))
            else done?.invoke(Result.failure(IllegalStateException("write_status=$status")))
        }
    }

    private fun dispatch(current: BluetoothGatt, action: () -> Unit) {
        handler.post {
            if (!closed && current === gatt) runCatching(action).onFailure { controller.fail("gatt_callback") }
        }
    }

    private fun readResult(current: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = dispatch(current) {
        if (ch.uuid != expected || ch.service?.uuid != expectedService || readCompletion == null) return@dispatch
        cancelTimeout()
        expected = null
        expectedService = null
        val done = readCompletion
        readCompletion = null
        if (status == BluetoothGatt.GATT_SUCCESS) done?.invoke(Result.success(value))
        else done?.invoke(Result.failure(IllegalStateException("read_status=$status")))
    }

    private fun characteristic(service: UUID, ch: UUID): BluetoothGattCharacteristic? = gatt?.getService(service)?.getCharacteristic(ch)

    private fun idle(): Boolean = readCompletion == null && writeCompletion == null && connectCompletion == null

    override fun read(service: UUID, characteristic: UUID, done: (Result<ByteArray>) -> Unit) {
        if (closed) return
        val ch = characteristic(service, characteristic)
        if (!idle() || ch == null) { controller.fail("read_unavailable"); return }
        expected = characteristic
        expectedService = service
        readCompletion = done
        armTimeout("read_timeout")
        log("read=$characteristic")
        if (!runCatching { gatt?.readCharacteristic(ch) == true }.getOrDefault(false)) controller.fail("read_start")
    }

    override fun readOptional(service: UUID, characteristic: UUID, done: (Result<ByteArray>) -> Unit) {
        if (closed) return
        if (idle() && characteristic(service, characteristic) == null) {
            done(Result.failure(IllegalStateException("optional_missing")))
        } else read(service, characteristic, done)
    }

    override fun write(service: UUID, characteristic: UUID, value: ByteArray, done: (Result<Unit>) -> Unit) {
        submitWrite(service, characteristic, value, done)
    }

    private fun submitWrite(service: UUID, characteristic: UUID, value: ByteArray, done: (Result<Unit>) -> Unit): Boolean {
        if (closed) return false
        val ch = characteristic(service, characteristic)
        if (!idle() || ch == null || ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0) {
            controller.fail("write_unavailable")
            return false
        }
        expected = characteristic
        expectedService = service
        writeCompletion = done
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        ch.value = value
        armTimeout("write_timeout")
        // Firmware chunks and factory parameters are intentionally never dumped.
        if (characteristic != OttaiConstants.CHAR_OTA_DATA) log("write=$characteristic bytes=${value.size}")
        val accepted = runCatching { gatt?.writeCharacteristic(ch) == true }.getOrDefault(false)
        if (!accepted) controller.fail("write_start")
        return accepted
    }

    override fun finishUpdate(done: (Result<OttaiOtaFinish>) -> Unit) {
        val accepted = submitWrite(OttaiConstants.SERVICE_OTA, OttaiConstants.CHAR_OTA_CONTROL, byteArrayOf(OttaiOtaProtocol.FINISH)) { result ->
            done(result.map { OttaiOtaFinish.ACKNOWLEDGED })
        }
        // GATT callbacks are queued on this owner. Only a write accepted by Android can
        // be overtaken by a reboot. An explicit write failure still takes the error path.
        if (accepted) {
            finishOnDisconnect = {
                cancelTimeout()
                writeCompletion = null
                expected = null
                expectedService = null
                done(Result.success(OttaiOtaFinish.DISCONNECTED))
            }
        }
    }

    private fun armTimeout(code: String, delayMs: Long = 20_000L) {
        cancelTimeout()
        operationTimeout = Runnable { failConnection(code) }.also { handler.postDelayed(it, delayMs) }
    }

    private fun cancelTimeout() {
        operationTimeout?.let { handler.removeCallbacks(it) }
        operationTimeout = null
    }

    override fun after(delayMs: Long, action: () -> Unit) { handler.postDelayed(action, delayMs) }

    private fun <T> work(task: () -> T, done: (Result<T>) -> Unit) {
        val owner = generation
        worker.execute {
            val result = runCatching(task)
            handler.post {
                if (!closed && owner == generation) {
                    // Never expose exception messages from HTTP (they may contain signed URLs).
                    done(result.fold({ Result.success(it) }, { error ->
                        val safe = setOf("ota_session", "ota_judge", "ota_response", "ota_flags", "download_missing",
                            "download_url", "download_filename", "target_version", "not_an_upgrade", "download_status",
                            "download_size", "download_redirects", "download_network", "redirect", "gbl_size", "gbl_header", "gbl_truncated",
                            "gbl_tag", "gbl_header_duplicate", "gbl_length", "gbl_end", "gbl_crc", "materials_refresh",
                            "materials_identity", "materials_decrypt", "cancelled", "cloud_auth_parameter", "cloud_auth_material")
                        Result.failure(IllegalStateException(if (error is OttaiOtaCloudException) error.diagnostic
                            else error.message?.takeIf { it in safe } ?: "cloud_or_package"))
                    }))
                }
            }
        }
    }

    override fun prepareImage(version: String, done: (Result<OttaiFirmwareImage?>) -> Unit) {
        work({
            var offer = otaCloud.value.judgeOta(sensorId, version)
            log("offer required=${offer.required} allowed=${offer.allowed} image=${offer.downloadUrl != null}")
            val cloudSpelling = OttaiOtaProtocol.withoutVariant(version)
            if (!offer.required && !offer.allowed && cloudSpelling != null) {
                // Every judge with the full BLE revision (…,STDRD) has come back empty, while a
                // bind with the cloud's variant-less spelling answered OTA_UPGRADE_REQUIRED.
                // Ask once more, read-only, in that spelling. The package must still be an
                // upgrade of the sensor's actual revision, and installing stays a separate step.
                offer = otaCloud.value.judgeOta(sensorId, cloudSpelling)
                log("offer variantless required=${offer.required} allowed=${offer.allowed} image=${offer.downloadUrl != null}")
            }
            if (!offer.required && !offer.allowed) null
            else {
                val url = offer.downloadUrl ?: throw IllegalArgumentException("download_missing")
                val target = OttaiOtaProtocol.targetVersion(url)
                require(OttaiOtaProtocol.isUpgrade(version, target)) { "not_an_upgrade" }
                val image = try {
                    download(url)
                } catch (_: IOException) {
                    error("download_network")
                }
                log("downloaded bytes=${image.size} sha256=${image.sha256}")
                OttaiFirmwareImage(version, target, image)
            }
        }, done)
    }

    override fun verifyCloudAuth(param: ByteArray, signature: ByteArray,
        done: (Result<OttaiCloudClient.V3AuthMaterial>) -> Unit) {
        work({ otaCloud.value.verifySensor(sensorId, param, signature) }, done)
    }

    private fun download(url: String): OttaiOtaPackage {
        var next = OttaiOtaProtocol.downloadUri(url)
        repeat(4) {
            val connection = next.toURL().openConnection() as HttpURLConnection
            try {
                // Never send cloud Authorization/device headers to the download host.
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 30_000
                connection.readTimeout = 30_000
                val status = connection.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    next = OttaiOtaProtocol.downloadUri(next.resolve(connection.getHeaderField("Location") ?: error("redirect")).toString())
                } else {
                    require(status == 200 && connection.contentLengthLong <= OttaiOtaPackage.MAX_BYTES) { "download_status" }
                    val bytes = ByteArrayOutputStream()
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            require(!Thread.currentThread().isInterrupted) { "cancelled" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(bytes.size() + count <= OttaiOtaPackage.MAX_BYTES) { "download_size" }
                            bytes.write(buffer, 0, count)
                        }
                    }
                    return OttaiOtaPackage.parse(bytes.toByteArray())
                }
            } finally { connection.disconnect() }
        }
        error("download_redirects")
    }

    override fun refreshMaterials(version: String, done: (Result<OttaiRegistry.DeviceMaterials>) -> Unit) {
        work({
            preparationMaterials(version, OttaiRegistry.loadMaterials(context, sensorId)) {
                require(OttaiCloudClient.loadOtaSession(context)) { "ota_session" }
                val resp = otaCloud.value.bindMaterials(sensorId, version)
                require(OttaiConstants.canonicalSensorId(resp.mac) == sensorId &&
                    OttaiOtaProtocol.materialsVersionMatches(version, resp.deviceVersion)) { "materials_identity" }
                OttaiCloudClient.toMaterials(context, sensorId, resp)?.takeIf { it.authKeys != null } ?: error("materials_decrypt")
            }
        }, done)
    }

    override fun persistMaterials(materials: OttaiRegistry.DeviceMaterials) {
        // Runs on the current session's owner after the controller validates the result.
        savePreparedMaterials(context, sensorId, materials)
    }

    override fun savedImage(): OttaiFirmwareImage? {
        if (!hasPendingTransfer(context, sensorId)) return null
        // Invalid data/address is a recovery failure, never permission to fetch a new package.
        return try {
            DataInputStream(recovery.openRead()).use { input ->
                OttaiFirmwareJournal.read(input, sensorId, address)
            }
        } catch (error: Exception) {
            throw IllegalStateException("recovery_image", error)
        }
    }

    override fun markTransferStarted(image: OttaiFirmwareImage) {
        val saved = savedImage()
        require(saved == null || (saved.source == image.source && saved.target == image.target &&
            saved.mode == image.mode && saved.image.sha256 == image.image.sha256)) { "recovery_package" }
        recovery.baseFile.parentFile?.mkdirs()
        val output = recovery.startWrite()
        try {
            val data = DataOutputStream(output)
            OttaiFirmwareJournal.write(data, sensorId, address, image)
            recovery.finishWrite(output)
        } catch (error: Exception) {
            recovery.failWrite(output)
            throw IllegalStateException("recovery_save")
        }
    }

    override fun reportVerified(image: OttaiFirmwareImage) {
        worker.execute {
            runCatching { otaCloud.value.reportOtaSuccess(sensorId, image.source, image.target) }
                .onFailure { log("report_failed") }
        }
    }

    override fun clearRecovery() {
        recovery.delete()
        clearPreparation(context, sensorId)
        require(!hasPendingTransfer(context, sensorId)) { "recovery_clear" }
    }
    override fun preparationPending(): Boolean = hasPendingPreparation(context, sensorId)
    override fun markPreparationStarted(version: String) = markPreparation(context, sensorId, address, version)
    override fun log(message: String) { logi("OttaiOTA") { message } }

    override fun disconnect() {
        generation++
        stopAdvertisementScan()
        discoveryGate?.close()
        discoveryGate = null
        cancelTimeout()
        val old = gatt
        gatt = null
        connectCompletion = null
        readCompletion = null
        writeCompletion = null
        finishOnDisconnect = null
        rebootVerification = null
        expected = null
        expectedService = null
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
    }

    override fun close(completed: Boolean) {
        val requests = synchronized(discardLock) {
            if (closed) return
            closed = true
            disconnect()
            handler.removeCallbacksAndMessages(null)
            // Success has no pending material writes: only the best-effort OTA report may remain.
            // Drain it with the usual HTTP timeouts, without waiting here or retaining the GATT.
            // Cancellation/failure must still interrupt outstanding downloads/material requests.
            if (completed) worker.shutdown() else worker.shutdownNow()
            thread.quitSafely()
            takePendingDiscards()
        }
        // Retiring the owner cancels queued messages, including accepted discard requests.
        // BLE and material callbacks are now stopped, so finish those requests directly.
        completeDiscards(requests) { discardPendingTransfer(context, sensorId) }
    }
}
