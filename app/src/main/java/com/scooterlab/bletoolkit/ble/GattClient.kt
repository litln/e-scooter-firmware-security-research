package com.scooterlab.bletoolkit.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeout

val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data object Connecting : ConnectionState()
    data object Connected : ConnectionState()
    data object DiscoveringServices : ConnectionState()
    data object Ready : ConnectionState()
    data class Failed(val reason: String) : ConnectionState()
}

data class OpResult(val status: Int, val value: ByteArray? = null) {
    val ok: Boolean get() = status == BluetoothGatt.GATT_SUCCESS
}

/**
 * Sequential, coroutine-friendly wrapper around [BluetoothGatt].
 *
 * Android's GATT API is callback-based and only tolerates ONE outstanding request
 * (read/write/discover/MTU/etc.) at a time per connection -- issuing a second one before the
 * first's callback fires silently corrupts state on a lot of OEM Bluetooth stacks. [opMutex]
 * below serializes every call through this client for that reason; don't bypass it by reaching
 * into [gatt] directly from UI code.
 */
class GattClient(
    private val context: Context,
    private val device: BluetoothDevice,
) {
    private var gatt: BluetoothGatt? = null
    private val opMutex = Mutex()
    private val connectDeferred = CompletableDeferred<Boolean>()
    private var pendingOp: CompletableDeferred<OpResult>? = null
    private val closed = AtomicBoolean(false)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state

    private val _services = MutableStateFlow<List<BluetoothGattService>>(emptyList())
    val services: StateFlow<List<BluetoothGattService>> = _services

    private val _log = MutableSharedFlow<GattLogEntry>(replay = 256)
    val log = _log.asSharedFlow()

    /** Live notify/indicate payloads, keyed by characteristic UUID, most recent first consumer-side. */
    private val _notifications = MutableSharedFlow<Pair<UUID, ByteArray>>(replay = 0, extraBufferCapacity = 64)
    val notifications = _notifications.asSharedFlow()

    private fun emit(direction: LogDirection, message: String, bytes: ByteArray? = null) {
        _log.tryEmit(GattLogEntry(System.currentTimeMillis(), direction, message, bytes))
    }

    /** Lets a protocol layer built on top of this client (see [com.scooterlab.bletoolkit.protocol.NinebotSession])
     *  narrate its own higher-level steps into the same Log tab as the raw GATT ops above, so the
     *  log reads as a story ("asked for a session key, got one, now waiting on you") instead of
     *  just hex dumps. */
    fun note(message: String) = emit(LogDirection.INFO, message)
    fun noteError(message: String) = emit(LogDirection.ERROR, message)

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _state.value = ConnectionState.Connected
                    emit(LogDirection.INFO, "Connected (status=${gattStatusDescription(status)})")
                    if (!connectDeferred.isCompleted) connectDeferred.complete(true)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    _state.value = if (status == BluetoothGatt.GATT_SUCCESS) {
                        ConnectionState.Disconnected
                    } else {
                        ConnectionState.Failed("Disconnected, status=${gattStatusDescription(status)}")
                    }
                    emit(LogDirection.INFO, "Disconnected (status=${gattStatusDescription(status)})")
                    if (!connectDeferred.isCompleted) connectDeferred.complete(false)
                    pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status)) }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            _services.value = g.services.orEmpty()
            emit(LogDirection.INFO, "Service discovery complete: ${gattStatusDescription(status)}, ${g.services?.size ?: 0} services")
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status)) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val value = characteristic.value
            emit(LogDirection.RX, "READ ${characteristic.uuid} -> ${gattStatusDescription(status)}", value)
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status, value)) }
        }

        // API 33+ overload with the value delivered directly (characteristic.value is unreliable there).
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            emit(LogDirection.RX, "READ ${characteristic.uuid} -> ${gattStatusDescription(status)}", value)
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status, value)) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            emit(LogDirection.INFO, "WRITE ${characteristic.uuid} ack -> ${gattStatusDescription(status)}")
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status)) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value ?: ByteArray(0)
            emit(LogDirection.RX, "NOTIFY ${characteristic.uuid}", value)
            _notifications.tryEmit(characteristic.uuid to value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            emit(LogDirection.RX, "NOTIFY ${characteristic.uuid}", value)
            _notifications.tryEmit(characteristic.uuid to value)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            emit(LogDirection.INFO, "Descriptor write ${descriptor.uuid} -> ${gattStatusDescription(status)}")
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status)) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            emit(LogDirection.INFO, "MTU changed to $mtu (${gattStatusDescription(status)})")
            pendingOp?.let { if (!it.isCompleted) it.complete(OpResult(status)) }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(timeoutMs: Long = 15_000): ConnectionState {
        _state.value = ConnectionState.Connecting
        emit(LogDirection.INFO, "Connecting to ${device.address}...")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        return try {
            withTimeout(timeoutMs) { connectDeferred.await() }
            if (_state.value is ConnectionState.Connected) {
                discoverServices()
                requestMtu(247)
                _state.value = ConnectionState.Ready
            }
            _state.value
        } catch (t: Throwable) {
            _state.value = ConnectionState.Failed("Connect timed out or errored: ${t.message}")
            _state.value
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun discoverServices(): OpResult = runOp {
        _state.value = ConnectionState.DiscoveringServices
        gatt?.discoverServices() ?: false
    }

    @SuppressLint("MissingPermission")
    suspend fun requestMtu(mtu: Int): OpResult = runOp { gatt?.requestMtu(mtu) ?: false }

    @SuppressLint("MissingPermission")
    suspend fun readCharacteristic(characteristic: BluetoothGattCharacteristic): OpResult = runOp {
        emit(LogDirection.TX, "READ request ${characteristic.uuid}")
        gatt?.readCharacteristic(characteristic) ?: false
    }

    @SuppressLint("MissingPermission")
    suspend fun writeCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
    ): OpResult = runOp {
        emit(LogDirection.TX, "WRITE ${characteristic.uuid}", value)
        val g = gatt ?: return@runOp false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(characteristic, value, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(characteristic)
        }
    }

    /** Enables (or disables) notifications/indications and writes the matching CCCD value. */
    @SuppressLint("MissingPermission")
    suspend fun setNotificationsEnabled(characteristic: BluetoothGattCharacteristic, enabled: Boolean): OpResult {
        val g = gatt ?: return OpResult(BluetoothGatt.GATT_FAILURE)
        g.setCharacteristicNotification(characteristic, enabled)
        val cccd = characteristic.getDescriptor(CCCD_UUID) ?: return OpResult(BluetoothGatt.GATT_FAILURE)
        val value = if (!enabled) {
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        } else if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        return runOp {
            emit(LogDirection.TX, "Write CCCD ${characteristic.uuid} enabled=$enabled")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
    }

    /** Runs [action]; waits for the matching callback via [pendingOp], serialized by [opMutex]. */
    private suspend fun runOp(action: () -> Boolean): OpResult = opMutex.withLock {
        val deferred = CompletableDeferred<OpResult>()
        pendingOp = deferred
        val accepted = action()
        if (!accepted) {
            emit(LogDirection.ERROR, "Operation rejected locally by Android BLE stack before it reached the device")
            return@withLock OpResult(BluetoothGatt.GATT_FAILURE)
        }
        try {
            withTimeout(10_000) { deferred.await() }
        } catch (t: Throwable) {
            emit(LogDirection.ERROR, "Operation timed out waiting for callback: ${t.message}")
            OpResult(BluetoothGatt.GATT_FAILURE)
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        if (closed.compareAndSet(false, true)) {
            emit(LogDirection.INFO, "Closing GATT connection")
            gatt?.disconnect()
            gatt?.close()
            gatt = null
            _state.value = ConnectionState.Disconnected
        }
    }
}
