package com.scooterlab.bletoolkit.protocol

import android.bluetooth.BluetoothGattCharacteristic
import com.scooterlab.bletoolkit.ble.GattClient
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Standard Nordic UART Service -- this is what Ninebot/Xiaomi scooters expose their custom
 *  serial protocol through. If a device doesn't have this service, this session layer can't
 *  talk to it; fall back to the generic GATT inspector to see what it actually exposes. */
object NordicUart {
    val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e") // app writes here
    val TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e") // app subscribes here
}

sealed class SessionStatus {
    data object NotStarted : SessionStatus()
    data object LookingForUartService : SessionStatus()
    data object AwaitingInit : SessionStatus()
    data object AwaitingPairingButtonPress : SessionStatus()
    data object Authenticated : SessionStatus()
    data class Failed(val reason: String) : SessionStatus()
}

/** Live progress during [SessionStatus.AwaitingPairingButtonPress] -- without this the UI has no
 *  way to show the difference between "actively retrying, plenty of time left" and "stuck",
 *  which is exactly what reads as broken even though it's just waiting on a physical button
 *  press. */
data class PairingProgress(val attempt: Int, val remainingMs: Long, val totalMs: Long)

/**
 * Orchestrates the Ninebot BLE-UART handshake and register read/write on top of [GattClient],
 * using [NbCrypto] for the session cipher. See [GattClient] for why Android forces this to be
 * fully sequential, and [NbCrypto]'s class doc for why this is a close port rather than a
 * from-scratch reimplementation.
 */
class NinebotSession(private val gatt: GattClient, private val scope: CoroutineScope) {
    private val crypto = NbCrypto()
    private val appKey = ByteArray(16).also { SecureRandom().nextBytes(it) }

    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private var receiveBuffer = ByteArray(0)
    private val inbox = Channel<NbPacket>(capacity = Channel.BUFFERED)
    private var collectJob: Job? = null

    private val _status = MutableStateFlow<SessionStatus>(SessionStatus.NotStarted)
    val status: StateFlow<SessionStatus> = _status

    private val _pairingProgress = MutableStateFlow<PairingProgress?>(null)
    /** Non-null only while [status] is [SessionStatus.AwaitingPairingButtonPress]; drive a
     *  countdown/progress bar from this instead of guessing from elapsed wall-clock time. */
    val pairingProgress: StateFlow<PairingProgress?> = _pairingProgress

    /** Finds the Nordic UART characteristics among already-discovered services. */
    private fun bindCharacteristics(): Boolean {
        val service = gatt.services.value.find { it.uuid == NordicUart.SERVICE_UUID } ?: return false
        rxChar = service.getCharacteristic(NordicUart.RX_UUID) ?: return false
        txChar = service.getCharacteristic(NordicUart.TX_UUID) ?: return false
        return true
    }

    /** Runs the full INIT/PING/PAIR handshake. Suspends (potentially for a while) if the
     *  scooter needs its power button pressed to confirm a brand-new pairing -- that's not a
     *  bug, it's the same physical-presence check the official app relies on. */
    suspend fun start(deviceName: String?, pairingWaitMs: Long = 90_000): SessionStatus {
        _status.value = SessionStatus.LookingForUartService
        gatt.note("Looking for the Nordic UART service...")
        if (!bindCharacteristics()) {
            return fail("Nordic UART service (6e400001-...) not found on this device. This session layer only speaks the Ninebot BLE-UART protocol; use the GATT Inspector for anything else.")
        }
        gatt.note("Found it. Subscribing to notifications...")

        crypto.setName((deviceName ?: "Unnamed").encodeToByteArray())
        collectJob = scope.launch { collectNotifications() }
        gatt.setNotificationsEnabled(txChar!!, true)

        _status.value = SessionStatus.AwaitingInit
        gatt.note("Requesting a session key (INIT)...")
        val initResp = request(NbPacket(NbDeviceId.PC, NbDeviceId.ES_BLE, NbCommand.INIT, 0))
            ?: return fail("No response to INIT -- scooter may not support this protocol, or is already connected elsewhere (Ninebot BLE typically allows one controller connection at a time).")
        if (initResp.data.size < 16) return fail("INIT response too short (${initResp.data.size} bytes); unexpected firmware variant.")
        val receivedKey = initResp.data.copyOfRange(0, 16)
        val receivedSerial = initResp.data.copyOfRange(16, initResp.data.size)
        crypto.setBleData(receivedKey)
        gatt.note("Got a session key. Sending our app key (PING)...")

        val pingResp = request(NbPacket(NbDeviceId.PC, NbDeviceId.ES_BLE, NbCommand.PING, 0, appKey))
            ?: return fail("No response to PING after key exchange.")

        if (pingResp.dataIndex == 0) {
            // Not paired yet: the scooter needs its power button pressed to confirm.
            _status.value = SessionStatus.AwaitingPairingButtonPress
            gatt.note("Scooter doesn't recognize this app yet -- it needs the power/light button pressed on the scooter itself to confirm pairing, same as first-time setup in the official app. Waiting...")
            val deadline = System.currentTimeMillis() + pairingWaitMs
            var pairedViaPing = false
            var paired = false
            var attempt = 0
            while (!paired && System.currentTimeMillis() < deadline) {
                attempt += 1
                val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
                _pairingProgress.value = PairingProgress(attempt, remainingMs, pairingWaitMs)
                send(NbPacket(NbDeviceId.PC, NbDeviceId.ES_BLE, NbCommand.PAIR, 0, receivedSerial))
                val resp = withTimeoutOrNull(1500) { inbox.receive() }
                if (resp != null) {
                    if (resp.command == NbCommand.PING && resp.dataIndex == 1) {
                        pairedViaPing = true; paired = true
                    } else if (resp.command == NbCommand.PAIR && resp.dataIndex == 1) {
                        paired = true
                    }
                }
                if (!paired) delay(500)
            }
            _pairingProgress.value = null
            if (!paired) {
                return fail(
                    "Timed out waiting for pairing confirmation. Press and hold the scooter's " +
                        "power/light button right when you tap “Run auth handshake”, " +
                        "then retry -- the window is about ${pairingWaitMs / 1000}s.",
                )
            }
            gatt.note("Pairing confirmed.")
            if (pairedViaPing) crypto.setAppData(appKey)
        }

        // Final PAIR, per the reference client -- committed even if the PING leg already paired.
        request(NbPacket(NbDeviceId.PC, NbDeviceId.ES_BLE, NbCommand.PAIR, 0, receivedSerial))

        gatt.note("Authenticated -- session is live.")
        _status.value = SessionStatus.Authenticated
        return SessionStatus.Authenticated
    }

    private fun fail(reason: String): SessionStatus.Failed {
        gatt.noteError("Failed: $reason")
        _pairingProgress.value = null
        val failed = SessionStatus.Failed(reason)
        _status.value = failed
        return failed
    }

    /** Reassembles BLE-UART notification fragments into decrypted [NbPacket]s, mirroring
     *  `NinebotClient._read_callback` in the Python reference. */
    private suspend fun collectNotifications() {
        gatt.notifications.collect { (uuid, bytes) ->
            if (uuid != NordicUart.TX_UUID) return@collect
            receiveBuffer = if (bytes.size >= 2 && bytes[0] == NbMagic.BYTES[0] && bytes[1] == NbMagic.BYTES[1]) {
                bytes
            } else {
                receiveBuffer + bytes
            }
            if (receiveBuffer.size < 9) return@collect // not enough to safely attempt a decrypt yet
            val decrypted = try {
                crypto.decrypt(receiveBuffer)
            } catch (t: Throwable) {
                return@collect // mid-reassembly; wait for the next fragment
            }
            val totalLen = (receiveBuffer[2].toInt() and 0xFF) + 7
            when {
                decrypted.size == totalLen -> {
                    NbPacket.unpack(decrypted)?.let { inbox.trySend(it) }
                }
                decrypted.size > totalLen -> {
                    receiveBuffer = ByteArray(0) // malformed/desynced; drop and wait for a fresh frame
                }
                // else: still short, keep accumulating
            }
        }
    }

    private suspend fun send(packet: NbPacket) {
        val rx = rxChar ?: return
        val msg = crypto.encrypt(packet.pack())
        var offset = 0
        while (offset < msg.size) {
            val len = minOf(20, msg.size - offset)
            val chunk = msg.copyOfRange(offset, offset + len)
            val writeType = if (rx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            gatt.writeCharacteristic(rx, chunk, writeType)
            offset += len
        }
    }

    /** Sends [packet] and waits (with a bounded number of resends) for the matching reply. */
    private suspend fun request(packet: NbPacket, timeoutMs: Long = 5000): NbPacket? {
        val expectedReply = if (packet.command == NbCommand.READ) NbCommand.READ_ACK else packet.command
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            send(packet)
            val attemptDeadline = minOf(deadline, System.currentTimeMillis() + 1500)
            while (System.currentTimeMillis() < attemptDeadline) {
                val remaining = attemptDeadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val resp = withTimeoutOrNull(remaining) { inbox.receive() } ?: break
                val dataIndexOk = packet.command.value > 0x5 || resp.dataIndex == packet.dataIndex
                if (resp.source == packet.target && resp.target == packet.source &&
                    resp.command == expectedReply && dataIndexOk
                ) {
                    return resp
                }
                // Not the packet we wanted (could be a stray/duplicate) -- keep waiting this attempt.
            }
        }
        return null
    }

    /** Reads one register, looping over `indexLen` words and concatenating, like the reference. */
    suspend fun readRegister(desc: RegisterDescriptor): Result<String> {
        if (_status.value != SessionStatus.Authenticated) {
            return Result.failure(IllegalStateException("Session not authenticated yet"))
        }
        val target = NinebotRegisters.targetDeviceId(desc.target)
        val bytes = ArrayList<Byte>(desc.indexLen * desc.readLen)
        for (i in 0 until desc.indexLen) {
            val resp = request(
                NbPacket(NbDeviceId.PC, target, NbCommand.READ, desc.indexStart + i, byteArrayOf(desc.readLen.toByte())),
            ) ?: return Result.failure(RuntimeException("Timed out reading ${desc.label} (word ${i + 1}/${desc.indexLen})"))
            bytes.addAll(resp.data.toList())
        }
        return try {
            Result.success(desc.decode(bytes.toByteArray()))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /** Writes a little-endian 16-bit value to a writable register's first word. */
    suspend fun writeRegisterLe16(desc: RegisterDescriptor, value: Int): Result<Unit> {
        if (!desc.writable) return Result.failure(IllegalArgumentException("${desc.label} is not marked writable"))
        if (_status.value != SessionStatus.Authenticated) {
            return Result.failure(IllegalStateException("Session not authenticated yet"))
        }
        val target = NinebotRegisters.targetDeviceId(desc.target)
        val payload = byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())
        val resp = request(NbPacket(NbDeviceId.PC, target, NbCommand.WRITE, desc.indexStart, payload))
            ?: return Result.failure(RuntimeException("Timed out writing ${desc.label}"))
        return if (resp.command == NbCommand.WRITE_ACK) Result.success(Unit) else Result.failure(RuntimeException("Unexpected reply to write: ${resp.command}"))
    }

    fun close() {
        collectJob?.cancel()
        inbox.close()
    }
}
