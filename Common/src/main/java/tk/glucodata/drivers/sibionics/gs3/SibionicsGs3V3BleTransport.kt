package tk.glucodata.drivers.sibionics.gs3

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.sibionics.SibionicsConstants

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class SibionicsGs3V3BleTransport(
    serial: String,
) : SuperGattCallback(serial, 0L, SibionicsConstants.SENSOR_GEN), SibionicsGs3V3Transport {

    private data class QueuedWrite(val bytes: ByteArray, val onWritten: (Boolean) -> Unit)

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }

    private val handlerThread = HandlerThread("SibionicsGs3V3-$serial").also { it.start() }
    private val handler = Handler(handlerThread.looper)
    private val lock = Any()

    private val txQueue = ArrayDeque<QueuedWrite>()
    private var currentWrite: QueuedWrite? = null
    private var txInFlight = false
    private var subscribed = false
    private var writeChar: BluetoothGattCharacteristic? = null

    @Volatile private var notificationCallback: ((ByteArray) -> Unit)? = null
    @Volatile private var connected = false
    private var closed = false

    private val connectDeadline = Runnable {
        if (stop || closed || connected) return@Runnable
        val gatt = mBluetoothGatt ?: return@Runnable
        failConnection(gatt)
    }

    override fun getService() = SibionicsConstants.SERVICE_FF30

    override fun connect(address: String, onNotification: (ByteArray) -> Unit) {
        notificationCallback = onNotification
        handler.post {
            if (stop) return@post
            synchronized(lock) {
                txQueue.clear()
                currentWrite = null
                txInFlight = false
                subscribed = false
                writeChar = null
            }
            val context = Applic.app ?: return@post
            val adapter = runCatching {
                (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            }.getOrNull() ?: return@post
            val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return@post
            mActiveDeviceAddress = address
            mActiveBluetoothDevice = device
            val cb = this
            if (stop) return@post
            mBluetoothGatt = device.connectGatt(Applic.app, cb.useAutoConnect(), cb, BluetoothDevice.TRANSPORT_LE)
            handler.removeCallbacks(connectDeadline)
            handler.postDelayed(connectDeadline, CONNECT_TIMEOUT_MS)
        }
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        noteFirstGattCallback("onConnectionStateChange", gatt)
        super.onConnectionStateChange(gatt, status, newState)
        if (!acceptConnectionAttemptCallback(gatt, newState)) return
        handler.post {
            if (stop) return@post
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        connected = false
                        handler.removeCallbacks(connectDeadline)
                        failConnection(gatt)
                    } else {
                        connected = true
                        handler.removeCallbacks(connectDeadline)
                        // The queue is already reset for this attempt in connect(). The link starts
                        // its session before the GATT connects, so the auth frame can be queued here;
                        // clearing it would drop that write and leave the link's writeInFlight stuck.
                        runCatching { gatt.discoverServices() }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    handler.removeCallbacks(connectDeadline)
                    failConnection(gatt)
                }
            }
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (gatt !== mBluetoothGatt || stop) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failConnection(gatt)
            return
        }
        val service = gatt.getService(SibionicsConstants.SERVICE_FF30)
        if (service == null) {
            failConnection(gatt)
            return
        }
        val notifyChar = service.getCharacteristic(SibionicsConstants.CHAR_NOTIFY_FF31)
        if (notifyChar == null) {
            failConnection(gatt)
            return
        }
        val writeCharacteristic = service.getCharacteristic(SibionicsConstants.CHAR_WRITE_FF32)
        if (writeCharacteristic == null) {
            failConnection(gatt)
            return
        }
        synchronized(lock) { writeChar = writeCharacteristic }
        handler.post { subscribe(gatt, notifyChar) }
    }

    private fun subscribe(gatt: BluetoothGatt, notifyChar: BluetoothGattCharacteristic) {
        val descriptor = notifyChar.getDescriptor(SibionicsConstants.CCCD)
        if (descriptor == null || !gatt.setCharacteristicNotification(notifyChar, true)) {
            failConnection(gatt)
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val wrote = runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)
        if (!wrote) failConnection(gatt)
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (gatt !== mBluetoothGatt) return
        if (descriptor.uuid != SibionicsConstants.CCCD ||
            descriptor.characteristic?.uuid != SibionicsConstants.CHAR_NOTIFY_FF31
        ) return
        handler.post {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                synchronized(lock) { subscribed = true }
                pump()
            } else {
                failConnection(gatt)
            }
        }
    }

    override fun write(bytes: ByteArray, onWritten: (Boolean) -> Unit) {
        val copy = bytes.copyOf()
        handler.post {
            val rejected = synchronized(lock) {
                if (stop) true else {
                    txQueue.addLast(QueuedWrite(copy, onWritten))
                    false
                }
            }
            if (rejected) onWritten(false) else pump()
        }
    }

    /** Called on the transport handler; only one command write is ever in flight. */
    private fun pump() {
        val next = synchronized(lock) {
            if (stop || txInFlight || !subscribed) null
            else {
                val gatt = mBluetoothGatt
                val characteristic = writeChar
                val item = txQueue.removeFirstOrNull()
                if (gatt == null || characteristic == null || item == null) null
                else {
                    txInFlight = true
                    currentWrite = item
                    Triple(gatt, characteristic, item)
                }
            }
        } ?: return
        val (gatt, characteristic, item) = next
        try {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = item.bytes
            if (!gatt.writeCharacteristic(characteristic)) {
                clearFailedWrite()
                item.onWritten(false)
                pump()
            }
        } catch (t: Throwable) {
            clearFailedWrite()
            item.onWritten(false)
            pump()
        }
    }

    private fun clearFailedWrite() {
        synchronized(lock) {
            txInFlight = false
            currentWrite = null
        }
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt !== mBluetoothGatt) return
        handler.post {
            val completed = synchronized(lock) {
                val item = currentWrite
                currentWrite = null
                txInFlight = false
                item
            }
            completed?.onWritten(status == BluetoothGatt.GATT_SUCCESS)
            pump()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        forwardNotification(gatt, characteristic.value ?: ByteArray(0))
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        forwardNotification(gatt, value)
    }

    private fun forwardNotification(gatt: BluetoothGatt, value: ByteArray) {
        if (gatt !== mBluetoothGatt) return
        val callback = notificationCallback ?: return
        val copy = value.copyOf()
        handler.post { callback(copy) }
    }

    override fun disconnect() {
        connected = false
        handler.removeCallbacks(connectDeadline)
        stop = true
        closeGattTransport()
        handler.post { failPendingWrites() }
    }

    // Single-use: after close() the inherited stop flag keeps this instance from reconnecting.
    override fun close() {
        val shouldQuit = synchronized(lock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!shouldQuit) return
        stop = true
        disconnect()
        handlerThread.quitSafely()
    }

    /** Fail the writes for this connection and release its GATT handle, but never a stale one. */
    private fun failConnection(gatt: BluetoothGatt) {
        connected = false
        handler.removeCallbacks(connectDeadline)
        failPendingWrites()
        if (gatt === mBluetoothGatt) closeGattTransport()
    }

    private fun failPendingWrites() {
        val callbacks = synchronized(lock) {
            val pending = mutableListOf<(Boolean) -> Unit>()
            currentWrite?.let { pending.add(it.onWritten) }
            txQueue.forEach { pending.add(it.onWritten) }
            txQueue.clear()
            currentWrite = null
            txInFlight = false
            subscribed = false
            writeChar = null
            pending
        }
        callbacks.forEach { callback -> runCatching { callback(false) } }
    }
}
