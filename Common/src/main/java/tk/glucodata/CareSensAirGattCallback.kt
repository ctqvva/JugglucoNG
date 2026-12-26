// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File
import java.util.TreeMap
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.drivers.caresens.CARESENS_LEGACY_CLOCK_SENTINEL
import tk.glucodata.drivers.caresens.CareSensAirFactoryConfig
import tk.glucodata.drivers.caresens.CareSensAirEngine
import tk.glucodata.drivers.caresens.CareSensAirInfoAssembler
import tk.glucodata.drivers.caresens.CareSensAirJournal
import tk.glucodata.drivers.caresens.CareSensAirProtocol
import tk.glucodata.drivers.caresens.CareSensAirSession
import tk.glucodata.drivers.caresens.CareSensAirVersion
import tk.glucodata.drivers.caresens.hasHeader
import tk.glucodata.drivers.caresens.legacyAirConfig
import tk.glucodata.drivers.caresens.openCareSensAirEngine

/**
 * Managed collector. Android scan, PIN storage and the native poll shell retain the normal
 * CareSens identity. The BLE state and calibration cursor are owned by the Kotlin worker.
 */
@SuppressLint("MissingPermission")
internal class CareSensAirGattCallback(
    serial: String,
    pointer: Long,
    private val directory: File,
    private val openEngine: (CareSensAirJournal.Config) -> CareSensAirEngine,
    private val worker: ScheduledExecutorService = sharedWorker,
    private val reconnectTransport: (CareSensAirGattCallback) -> Unit = {
        SensorBluetooth.blueone?.connectToActiveDevice(it, 0L)
    },
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
) : SuperGattCallback(serial, pointer, SensorSourceResolver.SENSOR_KIND_CARESENS_AIR) {
    private enum class Stage {
        MTU, DISCOVERY, SERIAL, SOFTWARE, REGISTER_SUBSCRIBE, REGISTER_REPLY, BOND,
        DATA_SUBSCRIBE, CONTROL_SUBSCRIBE, AUTH_REPLY, START, FACTORY, CLOCK, RECORDS, CLOSED,
    }

    private data class PendingRecord(
        val frame: ByteArray,
        val received: Long,
        val count: Int,
        val index: Int,
        val sensorTimestamp: Long,
    )

    private class Link(val gatt: BluetoothGatt) {
        var stage = Stage.MTU
        var deadline: ScheduledFuture<*>? = null
        var batchSettled: ScheduledFuture<*>? = null
        var verifiedSerial: String? = null
        lateinit var characteristics: Map<UUID, BluetoothGattCharacteristic>
        lateinit var software: CareSensAirVersion
        var syncClock = false
        var start: CareSensAirProtocol.StartInfo? = null
        var startSeconds = 0L
        var existingStart = 0L
        var existingTail = 0
        val factory = CareSensAirInfoAssembler()
        var askedCount = false
        var endReceived = false
        var newerClockOnOldSequence = false
        var acceptedRecord = false
        var batchCount = 0
        var batchIndex = 0
        val seenSequences = mutableSetOf<Int>()
        val ahead = TreeMap<Int, PendingRecord>()
        var historyStartSeconds = Long.MAX_VALUE
    }

    private val registration = File(directory, "registered")
    private var registrationRejected = false
    private val journal = CareSensAirJournal(directory, "kotlin-calibration-v1", serial)
    private var session: CareSensAirSession? = null
    @Volatile private var link: Link? = null
    @Volatile private var pairingGatt: BluetoothGatt? = null
    private val rejectedAddresses = CopyOnWriteArraySet<String>()
    @Volatile private var storageFailure: String? = null
    @Volatile private var calculationFailure: String? = null
    @Volatile private var acquisitionStatus: String? = null
    @Volatile private var incompleteHistoryStatus: String? = null
    private var reconnectToken: Uri? = null
    private var reconnectAlarm: PendingIntent? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var latest: CareSensAirSession.Computed? = null
    private var lastRecordSeconds = 0L
    private var earlierRecordRequest = 0
    private var gapFrom = -1
    private var gapAttempts = 0
    private var failures = 0
    private var lastLivePublishedSequence = 0

    init {
        showtime = 6 * 60 * 1000L
        mActiveDeviceAddress = Natives.getDeviceAddress(dataptr, false)
    }

    @Synchronized
    override fun connectDevice(delayMillis: Long): Boolean {
        cancelReconnect()
        if (mActiveDeviceAddress in rejectedAddresses) clearCandidate()
        return super.connectDevice(delayMillis)
    }

    override fun getReadingIntervalMinutes(): Int = 5

    override fun connectsPerReading(): Boolean = true

    @Synchronized
    override fun setPause(pause: Boolean) {
        super.setPause(pause)
        if (pause) cancelReconnect()
    }

    @Synchronized
    override fun close() {
        cancelReconnect()
        super.close()
    }

    override fun onClosingGattTransport() = cancelReconnect()

    override fun connectionAttemptTimeoutMillis(): Long = 45_000

    override fun getService(): UUID = SERVICE

    override fun matchDeviceName(nameDevice: String?, address: String?): Boolean =
        nameDevice?.startsWith("CSAir " + SerialNumber.takeLast(4)) == true &&
            address !in rejectedAddresses

    @Synchronized
    override fun setDevice(device: BluetoothDevice?) {
        if (device?.address in rejectedAddresses) {
            // A scan that matched the old binding before rejection may have set foundtime.
            if (mActiveBluetoothDevice == null) foundtime = 0L
            return
        }
        mActiveBluetoothDevice = device
        mActiveDeviceAddress = device?.address
        // Scan results are candidates. The verified serial read commits the address.
        if (device == null) super.setDeviceAddress(null)
    }

    @Synchronized
    override fun resetdataptr(): Long {
        val pointer = super.resetdataptr()
        mActiveDeviceAddress = Natives.getDeviceAddress(pointer, false)?.takeUnless { it in rejectedAddresses }
        return pointer
    }

    private fun clearCandidate() {
        mActiveDeviceAddress = null
        mActiveBluetoothDevice = null
        foundtime = 0L
    }

    @Synchronized
    override fun pairingRequest(): Boolean {
        val active = pairingGatt ?: return false
        if (!current(active) || active.device.address != mActiveBluetoothDevice?.address || dataptr == 0L) return false
        val pin = Natives.airGetPin(dataptr) ?: return false
        return pin.size == 6 && active.device.setPin(pin)
    }

    override fun bonded() {
        val gatt = pairingGatt ?: return
        event(gatt) {
            if (stage == Stage.BOND && gatt.device.bondState == BluetoothDevice.BOND_BONDED) {
                pairingGatt = null
                wrotepass[0] = System.currentTimeMillis()
                subscribe(DATA, Stage.DATA_SUBSCRIBE)
            }
        }
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        observeApplicationTransportState(gatt, newState)
        noteFirstGattCallback("onConnectionStateChange", gatt)
        if (!acceptConnectionAttemptCallback(gatt, newState)) return
        super.onConnectionStateChange(gatt, status, newState)
        worker.execute {
            if (!current(gatt)) return@execute
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        closeGattTransport()
                        reconnectAfterFailure()
                        return@execute
                    }
                    cancelReconnect()
                    constatchange[0] = System.currentTimeMillis()
                    val next = Link(gatt)
                    link?.let {
                        it.deadline?.cancel(false)
                        it.batchSettled?.cancel(false)
                    }
                    link = next
                    event(gatt) {
                        arm(Stage.MTU, 5_000)
                        if (!gatt.requestMtu(512)) discover()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    link?.deadline?.cancel(false)
                    link?.batchSettled?.cancel(false)
                    link = null
                    pairingGatt = null
                    constatchange[1] = System.currentTimeMillis()
                    setConStatus(status)
                    closeGattTransport()
                    reconnectAfterFailure()
                }
            }
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = event(gatt) {
        if (stage == Stage.MTU) discover()
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = event(gatt) {
        if (stage != Stage.DISCOVERY) return@event
        require(status == BluetoothGatt.GATT_SUCCESS)
        val services = gatt.services
        characteristics = services.flatMap { it.characteristics }.associateBy { it.uuid }
        if (services.none { it.uuid == SERVICE } || !REQUIRED_CHARACTERISTICS.all(characteristics::containsKey)) {
            fail("CareSens Air required GATT service or characteristic missing")
            return@event
        }
        read(SERIAL, Stage.SERIAL)
    }

    override fun onCharacteristicRead(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
    ) = readInfo(gatt, characteristic.uuid, value.copyOf(), status)

    @Deprecated("Android reads through the value snapshot overload on API 33 and later")
    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        readInfo(gatt, characteristic.uuid, characteristic.value?.copyOf() ?: ByteArray(0), status)
    }

    private fun readInfo(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) = event(gatt) {
        if (stage == Stage.SERIAL && uuid == SERIAL) {
            require(status == BluetoothGatt.GATT_SUCCESS)
            val identity = ascii(value)
            // The callback name can be the native 11-character suffix. Only the
            // stored QR for this stream supplies the complete transmitter identity.
            val expected = synchronized(this@CareSensAirGattCallback) {
                if (!current(gatt) || dataptr == 0L) return@event
                Natives.airGetQrSerial(dataptr)?.toString(Charsets.US_ASCII)
            }
            val shape = "bytes=${value.size} trailingNuls=${value.size - identity.length}"
            if (expected == null || expected.length != 12 || expected.any { it !in '!'..'~' } ||
                SerialNumber.length < 11 || !expected.endsWith(SerialNumber.takeLast(12))
            ) {
                fail("CareSens Air stored QR serial unavailable or inconsistent ($shape)")
                return@event
            }
            if (identity.length != expected.length || identity.any { it !in '!'..'~' }) {
                fail("CareSens Air transmitter serial unreadable ($shape)")
                return@event
            }
            Log.i(TAG, "CareSens Air serial $shape match=${identity == expected}")
            if (identity != expected) {
                rejectCandidate("CareSens Air transmitter serial mismatch")
                return@event
            }
            synchronized(this@CareSensAirGattCallback) {
                if (!current(gatt) || dataptr == 0L) return@event
                super@CareSensAirGattCallback.setDeviceAddress(gatt.device.address)
            }
            verifiedSerial = identity
            read(SOFTWARE, Stage.SOFTWARE)
        } else if (stage == Stage.SOFTWARE && uuid == SOFTWARE) {
            require(status == BluetoothGatt.GATT_SUCCESS)
            software = CareSensAirVersion.parse(ascii(value))
            if (software >= CareSensAirVersion.V1_5 && REGISTRATION !in characteristics) {
                fail("CareSens Air registration characteristic missing")
                return@event
            }
            if (!restore()) return@event
            if (software >= CareSensAirVersion.V1_5) after(100) { subscribe(REGISTRATION, Stage.REGISTER_SUBSCRIBE) }
            else bondOrSubscribe()
        }
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = event(gatt) {
        if (descriptor.uuid != mCharacteristicConfigDescriptor) return@event
        val uuid = descriptor.characteristic.uuid
        when {
            stage == Stage.REGISTER_SUBSCRIBE && uuid == REGISTRATION -> {
                require(status == BluetoothGatt.GATT_SUCCESS)
                after(100) {
                    val unused = !registrationRejected && !registration.exists() && session == null && existingStart == 0L
                    write(REGISTRATION, CareSensAirProtocol.registerApp(unused), Stage.REGISTER_REPLY)
                }
            }
            stage == Stage.DATA_SUBSCRIBE && uuid == DATA -> {
                require(status == BluetoothGatt.GATT_SUCCESS)
                subscribe(CONTROL, Stage.CONTROL_SUBSCRIBE)
            }
            stage == Stage.CONTROL_SUBSCRIBE && uuid == CONTROL -> {
                require(status == BluetoothGatt.GATT_SUCCESS)
                after(500) {
                    val auth = requireNotNull(CareSensAirProtocol.authentication(software, checkNotNull(verifiedSerial)))
                    write(CONTROL, auth, Stage.AUTH_REPLY)
                }
            }
        }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        event(gatt) {
            val expected = when (stage) {
                Stage.REGISTER_REPLY -> REGISTRATION
                Stage.AUTH_REPLY, Stage.START, Stage.FACTORY, Stage.CLOCK -> CONTROL
                Stage.RECORDS -> DATA
                else -> null
            }
            if (characteristic.uuid == expected && status != BluetoothGatt.GATT_SUCCESS) {
                fail("CareSens Air GATT write failed")
            }
        }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray,
    ) = notification(gatt, characteristic.uuid, value.copyOf())

    @Deprecated("Android notifies through the value snapshot overload on API 33 and later")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
        notification(gatt, characteristic.uuid, characteristic.value?.copyOf() ?: ByteArray(0))

    private fun notification(
        gatt: BluetoothGatt,
        uuid: UUID,
        frame: ByteArray,
        receivedSeconds: Long = nowSeconds(),
    ) = event(gatt) {
        if (verifiedSerial == null) return@event
        when {
            uuid == REGISTRATION && stage == Stage.REGISTER_REPLY && frame.hasHeader(0xC0, 3) -> {
                val reply = requireNotNull(CareSensAirProtocol.parseRegistration(frame))
                if (!reply.accepted) {
                    if (reply.statusCode in 1..127) registrationRejected = true
                    fail("CareSens Air registration failed (${reply.statusCode})")
                } else {
                    persist { registration.createNewFile() }
                    bondOrSubscribe()
                }
            }
            uuid == CONTROL -> control(frame)
            uuid == DATA && stage == Stage.RECORDS -> records(frame, receivedSeconds)
        }
    }

    private fun Link.control(frame: ByteArray) {
        when {
            frame.hasHeader(0xCC, 2) -> {
                endReceived = true
                if (stage == Stage.RECORDS) settleBatch()
                else {
                    removeVerifiedBond()
                    fail("CareSens Air transmitter ended the exchange")
                }
            }
            frame.hasHeader(0xCD, 2) -> {
                acquisitionStatus = "CareSens Air transmitter reported a sequence reset"
                removeVerifiedBond()
                fail("CareSens Air transmitter reset")
            }
            stage == Stage.AUTH_REPLY && frame.hasHeader(0xC0, 1) -> {
                val info = requireNotNull(CareSensAirProtocol.parseApplicationInfo(frame, software))
                if (info.keyCheckResult == 0) {
                    removeVerifiedBond()
                    fail("CareSens Air authentication failed")
                    return
                }
                if (info.qcResult != null && info.qcResult !in setOf(0, 16)) {
                    Log.w(TAG, "CareSens Air transmitter QC flag: ${info.qcResult}")
                }
                syncClock = abs(nowSeconds() - info.deviceTimeSeconds) >= info.adcInterval / 5000
                if (session == null) write(CONTROL, CareSensAirProtocol.requestStartInfo(), Stage.START)
                else requestRecordsOrSync()
            }
            stage == Stage.START && frame.hasHeader(0xC0, 2) -> {
                val info = requireNotNull(CareSensAirProtocol.parseStartInfo(frame, software))
                start = info
                startSeconds = existingStart.takeIf { it > 0 } ?: ((nowSeconds() - info.elapsedSeconds) and 0xFFFFFFFFL)
                write(CONTROL, CareSensAirProtocol.requestFactoryInfo(), Stage.FACTORY)
            }
            stage == Stage.FACTORY && frame.size >= 2 && (frame[0].toInt() and 0xFF) == 0xC2 -> when (val result = factory.accept(frame)) {
                CareSensAirInfoAssembler.Result.Pending -> arm(Stage.FACTORY)
                is CareSensAirInfoAssembler.Result.Rejected -> fail("CareSens Air factory transfer: ${result.failure}")
                is CareSensAirInfoAssembler.Result.Verified -> {
                    val info = checkNotNull(start)
                    val wire = result.payloadWithChecksum()
                    val chunks = result.wireChunkSizes()
                    val packed = checkNotNull(Natives.airBuildManagedFactory(startSeconds, info.eapp, info.vref, wire, chunks))
                    val config = CareSensAirJournal.Config(
                        packed,
                        wire, chunks, historyThrough = existingTail, startSeconds = startSeconds,
                        origin = historyOrigin(),
                    )
                    val opened = openSession(config)
                    setNativeStart(config)
                    persist { journal.saveConfig(config) }
                    storageFailure = null
                    session = opened
                    incompleteHistoryStatus = null
                    requestRecordsOrSync()
                }
            }
            stage == Stage.CLOCK && frame.hasHeader(0xC3, 2) -> requestRecords()
        }
    }

    private fun Link.records(frame: ByteArray, received: Long) {
        val count = CareSensAirProtocol.parseRecordCount(frame)
        if (count != null) {
            batchCount = count
            batchIndex = 0
            if (!askedCount) {
                askedCount = true
                write(DATA, CareSensAirProtocol.requestRecordCount(), Stage.RECORDS)
            }
            if (count == 0 || seenSequences.isNotEmpty()) settleBatch() else arm(Stage.RECORDS)
            return
        }
        val record = CareSensAirProtocol.parseRecord(frame) ?: return
        batchIndex++
        if (record.sequence !in 1..CareSensAirFactoryConfig.MAX_SEQUENCE) return
        val sequence = record.sequence.toInt()
        if (seenSequences.add(sequence)) {
            val activeSession = checkNotNull(session)
            val pending = PendingRecord(frame, received, batchCount, batchIndex, record.sensorTimestampSeconds)
            if (sequence == activeSession.cursor + 1) {
                acceptRecord(pending)
                drainAhead()
            } else if (sequence > activeSession.cursor) {
                ahead[sequence] = pending
            } else if (activeSession.lastSensorTimestamp > 0 &&
                record.sensorTimestampSeconds > activeSession.lastSensorTimestamp + 60
            ) {
                newerClockOnOldSequence = true
            }
        }
        // The count is advisory. Quiescence also completes batches without a C4 reply
        // and allows late/out-of-order frames to arrive before deciding that a gap is real.
        settleBatch(if (batchCount > seenSequences.size) 3_000 else 1_000)
    }

    private fun Link.drainAhead() {
        val activeSession = checkNotNull(session)
        while (true) {
            val next = ahead.remove(activeSession.cursor + 1) ?: return
            acceptRecord(next)
        }
    }

    private fun Link.acceptRecord(record: PendingRecord, allowGap: Boolean = false) {
        val arrival = persist {
            checkNotNull(session).receive(record.frame, record.received, record.count, record.index, allowGap)
        } as CareSensAirSession.Arrival.Accepted
        calculationFailure = null
        acceptedRecord = true
        earlierRecordRequest = 0
        flush(live = false)
        latest = arrival.computed
        val stamp = record.sensorTimestamp
        if (record.received - stamp in 0 until LIVE_REPLAY_WINDOW_SECONDS) lastRecordSeconds = stamp
        else if (stamp < CARESENS_LEGACY_CLOCK_SENTINEL && (record.count <= 1 || record.index >= record.count)) lastRecordSeconds = record.received
        if (latest == null) {
            noteLiveFrameWithoutReading(record.received * 1_000)
            synchronized(this@CareSensAirGattCallback) {
                if (current(gatt) && dataptr != 0L) Natives.airManagedReportError(dataptr, record.received)
            }
        }
    }

    private fun Link.settleBatch(delay: Long = 1_000) {
        arm(Stage.RECORDS)
        batchSettled?.cancel(false)
        batchSettled = after(delay) {
            val activeSession = checkNotNull(session)
            var skippedGap = false
            while (true) {
                val first = ahead.firstEntry() ?: break
                // The first retained sequence may advance between requests. Bound the
                // retries by the unchanged cursor, so a moving retention window cannot stall.
                if (gapFrom == activeSession.cursor) gapAttempts++
                else {
                    gapFrom = activeSession.cursor
                    gapAttempts = 1
                }
                if (gapAttempts < GAP_ATTEMPTS) {
                    flush(live = false)
                    importRecentHistory()
                    fail("CareSens Air record gap; retrying from the last received sequence")
                    return@after
                }
                Log.w(TAG, "CareSens Air raw records ${activeSession.cursor + 1} through ${first.key - 1} unavailable")
                ahead.remove(first.key)
                acceptRecord(first.value, allowGap = true)
                incompleteHistoryStatus = activeSession.incompleteHistoryMessage()
                skippedGap = true
                drainAhead()
            }
            flush(live = true)
            importRecentHistory()
            val lastMeasurement = activeSession.lastMeasurementSeconds
            if (askedCount && batchCount == 0 && !acceptedRecord && !newerClockOnOldSequence && lastMeasurement != null &&
                nowSeconds() - lastMeasurement > EMPTY_RESPONSE_OVERDUE_SECONDS
            ) {
                val earlier = minOf(earlierRecordRequest + 1, activeSession.cursor, MAX_EARLIER_RECORDS)
                if (earlier > earlierRecordRequest) {
                    earlierRecordRequest = earlier
                    Log.i(TAG, "CareSens Air overdue with no new records; requesting from ${activeSession.cursor - earlier}")
                }
            }
            failures = 0
            handshake = when {
                !acceptedRecord && newerClockOnOldSequence -> "CareSens Air transmitter sequence may have reset"
                skippedGap -> checkNotNull(incompleteHistoryStatus)
                endReceived -> "CareSens Air transmitter ended the exchange"
                else -> "CareSens Air managed batch complete"
            }
            if (!acceptedRecord && newerClockOnOldSequence) acquisitionStatus = handshake
            else if (acceptedRecord) acquisitionStatus = null
            if (endReceived) removeVerifiedBond()
            retire()
            scheduleReconnect(60_000L, followRecord = true)
        }
    }

    private fun Link.restore(): Boolean {
        if (session != null) return true
        val restored: CareSensAirSession
        val history = try {
            if (!directory.isDirectory && !directory.mkdirs()) error("Could not open managed storage")
            val saved = journal.loadConfig()
            val config = saved ?: findExistingCheckpoint() ?: return true
            restored = openSession(config)
            val history = restored.recover()
            if (!isActive()) return false
            setNativeStart(config)
            if (saved == null) journal.saveConfig(config)
            lastLivePublishedSequence = maxOf(lastLivePublishedSequence, config.historyThrough, journal.lastLivePublished(config))
            session = restored
            incompleteHistoryStatus = restored.incompleteHistoryMessage()
            storageFailure = null
            history
        } catch (error: CareSensAirSession.CalculationFailure) {
            throw error
        } catch (error: Exception) {
            if (!isActive()) return false
            if (error is CareSensAirJournal.CorruptJournal) {
                val quarantined = runCatching { journal.quarantine() }.isSuccess
                if (quarantined) {
                    storageFailed("CareSens Air isolated a damaged journal; recovering from available records", error)
                    return false
                }
            }
            storageFailed("CareSens Air saved session could not be restored; will retry", error)
            return false
        }
        val now = nowSeconds()
        val pending = restored.replayTail?.takeIf {
            it.output.sequence > lastLivePublishedSequence &&
                now - it.output.timestampSeconds in 0 until LIVE_REPLAY_WINDOW_SECONDS
        }
        val nativeTail = synchronized(this@CareSensAirGattCallback) {
            check(current(gatt) && dataptr != 0L)
            Natives.airManagedExistingTail(dataptr)
        }
        for (computed in history) {
            if (computed.output.sequence > nativeTail || computed === pending) {
                publish(computed, live = computed === pending, historyAlreadyStored = computed.output.sequence <= nativeTail)
            }
        }
        history.lastOrNull { it.output.sequence == nativeTail }?.let {
            historyStartSeconds = minOf(historyStartSeconds, it.output.timestampSeconds)
        }
        importRecentHistory()
        return true
    }

    private fun Link.findExistingCheckpoint(): CareSensAirJournal.Config? =
        synchronized(this@CareSensAirGattCallback) {
            check(current(gatt) && dataptr != 0L)
            existingStart = Natives.airManagedExistingStart(dataptr)
            existingTail = Natives.airManagedExistingTail(dataptr)
            if (existingStart <= 0L) return@synchronized null
            Natives.airManagedLegacyCheckpoint(dataptr)?.let { legacyAirConfig(it, existingStart, existingTail, historyOrigin()) }
        }

    private fun Link.historyOrigin(): CareSensAirJournal.Origin = when {
        journal.hasQuarantine() -> CareSensAirJournal.Origin.JOURNAL_RECOVERY
        existingStart > 0 || existingTail > 0 -> CareSensAirJournal.Origin.MIGRATION
        else -> CareSensAirJournal.Origin.ENROLLMENT
    }

    private fun openSession(config: CareSensAirJournal.Config): CareSensAirSession {
        val engine = try {
            openEngine(config)
        } catch (error: Exception) {
            throw CareSensAirSession.CalculationFailure(error)
        }
        return CareSensAirSession(journal, config, engine)
    }

    private fun CareSensAirSession.incompleteHistoryMessage(): String? {
        val missing = firstMissingRange ?: return null
        val source = when (config.origin) {
            CareSensAirJournal.Origin.ENROLLMENT -> "enrollment"
            CareSensAirJournal.Origin.MIGRATION -> "migration"
            CareSensAirJournal.Origin.JOURNAL_RECOVERY -> "journal recovery"
        }
        return "CareSens Air incomplete raw history during $source (first missing records ${missing.first}–${missing.last})"
    }

    private fun Link.setNativeStart(config: CareSensAirJournal.Config) {
        synchronized(this@CareSensAirGattCallback) {
            check(current(gatt) && dataptr != 0L && Natives.airManagedSetStart(dataptr, config.startSeconds))
            sensorstartmsec = config.startSeconds * 1_000
        }
    }

    private fun Link.flush(live: Boolean) {
        val reading = latest ?: return
        publish(reading, live)
        latest = null
    }

    private fun Link.publish(value: CareSensAirSession.Computed, live: Boolean, historyAlreadyStored: Boolean = false) {
        val output = value.output
        val preservedTail = checkNotNull(session).config.historyThrough
        if (output.sequence <= preservedTail) return
        val timeMillis = output.timestampSeconds * 1_000
        val rate = output.rate.takeIf { it.isFinite() && it <= 99.0 }?.toFloat() ?: Float.NaN
        val response = synchronized(this@CareSensAirGattCallback) {
            check(current(gatt) && dataptr != 0L)
            if (!historyAlreadyStored && output.historySequences.size == 6 && output.historyMgdl.size == 6) {
                val ids = output.historySequences.map { if (it > preservedTail) it else 0 }.toIntArray()
                Natives.airManagedSaveHistory(
                    dataptr, output.sequence, output.timestampSeconds, output.glucoseMgdl, ids, output.historyMgdl.toDoubleArray(),
                )
            }
            Natives.airManagedPublish(
                dataptr, output.sequence, output.timestampSeconds, output.glucoseMgdl.roundToInt(),
                rate, live && output.sequence > lastLivePublishedSequence,
            )
        }
        if (response == 0L) throw StorageFailure(IllegalStateException("native history write failed"))
        historyStartSeconds = minOf(historyStartSeconds, output.timestampSeconds)
        if (response != 1L) {
            check(current(gatt))
            handleGlucoseResult(response, timeMillis)
            lastLivePublishedSequence = output.sequence
            persist { journal.markLivePublished(checkNotNull(session).config, output.sequence) }
        }
    }

    private fun Link.importRecentHistory() {
        if (historyStartSeconds != Long.MAX_VALUE) {
            val from = (historyStartSeconds - 1).coerceAtLeast(0L) * 1_000
            HistorySyncAccess.syncSensorWindowFromNative(SerialNumber, from)
            historyStartSeconds = Long.MAX_VALUE
        }
    }

    private fun Link.requestRecordsOrSync() {
        if (syncClock) write(CONTROL, CareSensAirProtocol.syncTime(nowSeconds()), Stage.CLOCK)
        else requestRecords()
    }

    private fun Link.requestRecords() {
        // The earlier cursor is a wire retry only. The session still rejects consumed sequences.
        val requestCursor = (checkNotNull(session).cursor - earlierRecordRequest).coerceAtLeast(0)
        write(DATA, CareSensAirProtocol.requestRecords(requestCursor.toLong()), Stage.RECORDS)
    }

    private fun Link.discover() {
        arm(Stage.DISCOVERY)
        check(gatt.discoverServices())
    }

    private fun Link.read(uuid: UUID, next: Stage) {
        arm(next)
        check(gatt.readCharacteristic(characteristics.getValue(uuid)))
    }

    private fun Link.bondOrSubscribe() {
        when (gatt.device.bondState) {
            BluetoothDevice.BOND_BONDED -> {
                wrotepass[0] = System.currentTimeMillis()
                after(100) { subscribe(DATA, Stage.DATA_SUBSCRIBE) }
            }
            else -> {
                arm(Stage.BOND, 45_000)
                pairingGatt = gatt
                if (gatt.device.bondState != BluetoothDevice.BOND_BONDING) {
                    after(1_000) { check(gatt.device.createBond()) }
                }
            }
        }
    }

    private fun Link.removeVerifiedBond() {
        if (verifiedSerial == null || !isActive()) return
        val device = gatt.device
        if (device.bondState != BluetoothDevice.BOND_BONDED) return
        try {
            // Android hides removeBond from the public SDK. Recovery can still retry if it is unavailable.
            device.javaClass.getMethod("removeBond").invoke(device)
        } catch (error: Exception) {
            Log.w(TAG, "Could not clear the CareSens Air transmitter bond: ${error.javaClass.simpleName}")
        }
    }

    private fun Link.subscribe(uuid: UUID, next: Stage) {
        val characteristic = characteristics.getValue(uuid)
        if (characteristic.getDescriptor(mCharacteristicConfigDescriptor) == null) {
            fail("CareSens Air notification descriptor missing")
            return
        }
        arm(next)
        check(enableNotification(gatt, characteristic))
    }

    @Suppress("DEPRECATION")
    private fun Link.write(uuid: UUID, payload: ByteArray, next: Stage) {
        val characteristic = characteristics.getValue(uuid)
        arm(next)
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val sent = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, payload, type) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = type
            characteristic.setValue(payload) && gatt.writeCharacteristic(characteristic)
        }
        check(sent)
    }

    private fun Link.arm(next: Stage, delay: Long = 15_000) {
        stage = next
        deadline?.cancel(false)
        deadline = worker.schedule({
            if (isActive() && stage == next) {
                runSafely {
                    if (next == Stage.MTU) discover()
                    else fail("CareSens Air timed out during ${next.name.lowercase()}")
                }
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun Link.after(delay: Long, action: Link.() -> Unit): ScheduledFuture<*> {
        val expected = stage
        return worker.schedule(
            { if (isActive() && stage == expected) runSafely { action() } }, delay, TimeUnit.MILLISECONDS,
        )
    }

    private fun Link.rejectCandidate(message: String) {
        val address = gatt.device.address
        synchronized(this@CareSensAirGattCallback) {
            if (!current(gatt) || dataptr == 0L) return
            rejectedAddresses.add(address)
            if (Natives.getDeviceAddress(dataptr, false) == address) {
                Natives.setDeviceAddress(dataptr, null)
            }
            if (mActiveDeviceAddress == address) clearCandidate()
        }
        fail(message, candidateRejected = true)
    }

    private fun Link.fail(message: String, candidateRejected: Boolean = false) {
        handshake = message
        wrotepass[1] = System.currentTimeMillis()
        Log.w(TAG, message)
        retire()
        if (candidateRejected) scheduleReconnect(5_000L) else reconnectAfterFailure()
    }

    private fun Link.retire() {
        stage = Stage.CLOSED
        deadline?.cancel(false)
        batchSettled?.cancel(false)
        link = null
        pairingGatt = null
        if (current(gatt)) closeGattTransport()
        constatchange[1] = System.currentTimeMillis()
    }

    private fun reconnectAfterFailure() {
        failures = (failures + 1).coerceAtMost(5)
        if (failures == 3 && mBluetoothGatt == null) {
            clearCandidate()
        }
        scheduleReconnect(5_000L shl (failures - 1))
    }

    @Synchronized
    private fun scheduleReconnect(delayMillis: Long, followRecord: Boolean = false) {
        cancelReconnect()
        if (stop || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return
        val now = wallClockMillis()
        val untilNextRecord = (lastRecordSeconds + 299) * 1_000 - now
        val delay = if (followRecord && untilNextRecord > 0) untilNextRecord else delayMillis
        // The URI identifies this particular wake, even if an old broadcast is already in flight.
        val token = Uri.fromParts(RECONNECT_ALARM_SCHEME, UUID.randomUUID().toString(), null)
        reconnectToken = token
        if (Natives.getalarmclock()) {
            val context = Applic.app
            val intent = Intent(context, ConnectReceiver::class.java).setAction(SerialNumber).setData(token)
            val operation = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            reconnectAlarm = DexGattCallback.setalarm(now + delay, operation, SerialNumber)
            if (reconnectAlarm != null) return
            operation.cancel()
        }
        reconnectTask = worker.schedule({ runScheduledReconnect(token) }, delay, TimeUnit.MILLISECONDS)
    }

    fun onReconnectAlarm(token: Uri) = runScheduledReconnect(token)

    private fun runScheduledReconnect(token: Uri) {
        synchronized(this) {
            if (token != reconnectToken) return
            cancelReconnect()
            if (stop || mBluetoothGatt != null || SensorOwnershipRuntime.blocksLocalConnection(SerialNumber)) return
        }
        reconnectTransport(this)
    }

    @Synchronized
    private fun cancelReconnect() {
        reconnectToken = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        reconnectAlarm?.let { operation ->
            Applic.app.getSystemService(AlarmManager::class.java).cancel(operation)
            operation.cancel()
        }
        reconnectAlarm = null
    }

    private class StorageFailure(cause: Exception) : RuntimeException(cause)

    private inline fun <T> persist(action: () -> T): T = try {
        action()
    } catch (error: CareSensAirSession.CalculationFailure) {
        throw error
    } catch (error: Exception) {
        throw StorageFailure(error)
    }

    private fun Link.storageFailed(message: String, error: Exception) {
        storageFailure = message
        sessionFailed(message, error)
    }

    private fun Link.sessionFailed(message: String, error: Exception) {
        session = null
        latest = null
        Log.e(TAG, "$message (${error.javaClass.simpleName})")
        fail(message)
    }

    public override fun getinfo(): String =
        listOfNotNull(storageFailure, calculationFailure, acquisitionStatus, incompleteHistoryStatus)
            .joinToString(". ").ifEmpty { super.getinfo() }

    private fun current(gatt: BluetoothGatt): Boolean = !stop && gatt === mBluetoothGatt
    private fun nowSeconds() = wallClockMillis() / 1_000L
    private fun Link.isActive(): Boolean = link === this && current(gatt) && stage != Stage.CLOSED

    private fun event(gatt: BluetoothGatt, action: Link.() -> Unit) {
        worker.execute {
            val active = link ?: return@execute
            if (active.gatt === gatt && active.isActive()) active.runSafely { active.action() }
        }
    }

    private fun Link.runSafely(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            if (!isActive()) {
                // A record may already be durable even though publishing it on this link failed.
                // Reopen from the journal once the next link verifies its identity.
                session = null
                latest = null
                earlierRecordRequest = 0
                return
            }
            when (error) {
                is StorageFailure -> storageFailed("CareSens Air storage failed; will retry", error)
                is CareSensAirSession.CalculationFailure -> {
                    val message = "CareSens Air calculation failed; will retry"
                    calculationFailure = message
                    sessionFailed(message, error)
                }
                else -> {
                    Log.e(TAG, "Managed session error at ${stage.name}: ${error.javaClass.simpleName}")
                    fail("CareSens Air failed during ${stage.name.lowercase()}")
                }
            }
        }
    }

    companion object {
        const val RECONNECT_ALARM_SCHEME = "caresens-reconnect"
        private const val TAG = "CareSensAirManaged"
        private const val GAP_ATTEMPTS = 2
        private const val MAX_EARLIER_RECORDS = 2
        private const val EMPTY_RESPONSE_OVERDUE_SECONDS = 310L
        private const val LIVE_REPLAY_WINDOW_SECONDS = 330L // maxbluetoothage in native settings.hpp
        private val sharedWorker = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, TAG).apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val SERVICE = uuid("c4de9a20")
        private val SERIAL = uuid("c4de8544")
        private val SOFTWARE = uuid("c4de89ae")
        private val DATA = uuid("c4de9b74")
        private val CONTROL = uuid("c4de9ee4")
        private val REGISTRATION = uuid("c4dec61c")
        private val REQUIRED_CHARACTERISTICS = listOf(SERIAL, SOFTWARE, DATA, CONTROL)

        @JvmStatic
        fun create(serial: String, pointer: Long): CareSensAirGattCallback {
            val key = MessageDigest.getInstance("SHA-256").digest(serial.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val directory = File(Applic.app.noBackupFilesDir, "caresens-air/$key/kotlin-v1")
            return CareSensAirGattCallback(serial, pointer, directory, ::openCareSensAirEngine)
        }

        private fun uuid(prefix: String) = UUID.fromString("$prefix-5a9d-11e9-8647-d663bd873d93")
        private fun ascii(bytes: ByteArray) = String(bytes, Charsets.US_ASCII).trimEnd('\u0000')
    }
}
