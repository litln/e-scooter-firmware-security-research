//
// Port of BobMcGlobus/ha-ninebot's protocol_v2.py -- the Encryption2 handshake and VCU register
// map for newer Segway-Ninebot vehicles (Max G3 and similar kick scooters). Licensed under the
// GNU Affero General Public License v3.0 or later -- see /LICENSE and /NOTICE.md.
//
// Mirrors NinebotSession.kt's shape (a SessionStatus-style sealed class, a StateFlow<status>,
// PairingProgress, readRegister/writeRegisterLe16 returning Result<...>) deliberately, so the UI
// can drive either session through near-identical calls -- see NinebotStatusTab.kt's auto-
// fallback. These vehicles usually still advertise the classic Nordic UART service but never
// answer on it; the real giveaway that a scooter needs this class instead of [NinebotSession] is
// exactly the symptom the legacy path reports: "No response to INIT", with the GATT write itself
// acknowledged.
//
package com.scooterlab.bletoolkit.protocol

import android.bluetooth.BluetoothGattCharacteristic
import com.scooterlab.bletoolkit.ble.ConnectionState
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

object NinebotV2Gatt {
    val GENERIC_ACCESS_SERVICE: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    val DEVICE_NAME_CHAR: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
}

/** Per-generation GATT identifiers. The two generations differ in more than the keystream: the
 *  second sync byte and the preferred GATT service change too. A frame with the wrong sync byte
 *  is invisible -- the vehicle's parser never recognises it and stays silent. */
data class NinebotGenerationV2(
    val sync2: Byte,
    val gen2Keystream: Boolean,
    val serviceUuid: UUID,
    val writeUuid: UUID,
    val notifyUuid: UUID,
)

object NinebotGenerationsV2 {
    /** 0x5AB5, zero keystream, Ninebot's own service -- newer models (Max G3 and similar). */
    val GEN3 = NinebotGenerationV2(
        sync2 = 0xB5.toByte(),
        gen2Keystream = false,
        serviceUuid = UUID.fromString("6e400001-0000-0000-006e-696e65626f74"),
        writeUuid = UUID.fromString("6e400002-0000-0000-006e-696e65626f74"),
        notifyUuid = UUID.fromString("6e400004-0000-0000-006e-696e65626f74"),
    )

    /** 0x5AA5, FW_DATA keystream, classic Nordic UART -- E125S and older. */
    val GEN2 = NinebotGenerationV2(
        sync2 = 0xA5.toByte(),
        gen2Keystream = true,
        serviceUuid = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
        writeUuid = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
        notifyUuid = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
    )

    /** Tried in this order (newer generation first, matching this app's target hardware). */
    val ALL: List<Pair<String, NinebotGenerationV2>> = listOf("gen3" to GEN3, "gen2" to GEN2)
}

const val SYNC1_V2: Byte = 0x5A
const val BT_ID_V2: Byte = 0x3E

// Handshake-level board targets; separate from the VCU/BMS data-board targets used once
// authenticated (see [NinebotRegistersV2]).
const val BOARD_BLE_V2 = 0x04
const val BOARD_BLE_CLASSIC_V2 = 0x21 // classic-numbered BLE board; some vehicles answer here

enum class NbCommandV2(val value: Int) {
    READ(0x01),
    WRITE(0x02),
    WRITE_NO_REPLY(0x03),
    READ_RESP(0x04),
    WRITE_RESP(0x05),
    PRE_COMM(0x5B),
    SET_PWD(0x5C),
    AUTH(0x5D),
}

data class NbFrameV2(val target: Int, val command: Int, val index: Int, val payload: ByteArray)

fun buildFrameV2(target: Int, command: Int, index: Int, payload: ByteArray = ByteArray(0), sync2: Byte = 0xA5.toByte()): ByteArray {
    val out = ByteArray(7 + payload.size)
    out[0] = SYNC1_V2
    out[1] = sync2
    out[2] = (payload.size and 0xFF).toByte()
    out[3] = BT_ID_V2
    out[4] = (target and 0xFF).toByte()
    out[5] = (command and 0xFF).toByte()
    out[6] = (index and 0xFF).toByte()
    System.arraycopy(payload, 0, out, 7, payload.size)
    return out
}

/** Decode a plaintext reply. Replies carry the source board where requests carry BT_ID, so the
 *  field at offset 3 is just interpreted as "who answered" instead of "who to". */
fun parseFrameV2(plaintext: ByteArray): NbFrameV2? {
    if (plaintext.size < 7 || plaintext[0] != SYNC1_V2) return null
    val sync2 = plaintext[1]
    if (sync2 != 0xA5.toByte() && sync2 != 0xB5.toByte()) return null
    val length = plaintext[2].toInt() and 0xFF
    if (plaintext.size < 7 + length) return null
    return NbFrameV2(
        target = plaintext[3].toInt() and 0xFF,
        command = plaintext[5].toInt() and 0xFF,
        index = plaintext[6].toInt() and 0xFF,
        payload = plaintext.copyOfRange(7, 7 + length),
    )
}

sealed class SessionStatusV2 {
    data object NotStarted : SessionStatusV2()
    data object LookingForService : SessionStatusV2()
    data object ExchangingChallenge : SessionStatusV2()
    data object AwaitingPairingButtonPress : SessionStatusV2()
    data object Authenticating : SessionStatusV2()
    data object Authenticated : SessionStatusV2()
    data class Failed(val reason: String) : SessionStatusV2()
}

/**
 * Orchestrates the Encryption2 handshake (PRE_COMM / SET_PWD / AUTH) and register read/write on
 * top of [GattClient], using [NbCryptoV2] for the session cipher. See [NinebotSession] for the
 * legacy-protocol equivalent this mirrors, and [NbCryptoV2]'s doc comment for why this is a
 * close port rather than a from-scratch reimplementation.
 */
class NinebotSessionV2(
    private val gatt: GattClient,
    private val scope: CoroutineScope,
    private val context: android.content.Context? = null,
) {
    private var crypto = NbCryptoV2()
    private var generation: String? = null
    private var board: Int = BOARD_BLE_V2
    private var sync2: Byte = 0xA5.toByte()
    private var writeChar: BluetoothGattCharacteristic? = null
    private val writeCharsByGen = mutableMapOf<String, BluetoothGattCharacteristic>()
    private val notifyChars = mutableListOf<BluetoothGattCharacteristic>()

    private var serial: String? = null
    private var authParam: ByteArray = ByteArray(16)
    private var password: ByteArray? = null

    private var receiveBuffer = ByteArray(0)
    private val inbox = Channel<NbFrameV2>(capacity = Channel.BUFFERED)
    private var collectJob: Job? = null
    private var undecryptable = 0 // replies seen during SET_PWD that decrypted with the wrong
    // key -- i.e. the vehicle is actively talking back, just not to us (see setPassword()).
    private val recentTx = mutableListOf<ByteArray>() // last few frames we sent, for echoLength()

    /** True while the native GATT link is actually open. Checked on every SET_PWD poll so a
     *  vehicle that drops the connection (because it isn't going to pair) fails fast instead of
     *  spending the rest of pairingWaitMs writing into a dead connection -- see setPassword(). */
    private fun isConnected(): Boolean =
        gatt.state.value.let { it is ConnectionState.Connected || it is ConnectionState.Ready || it is ConnectionState.DiscoveringServices }

    // -- password persistence ---------------------------------------------------------------
    // Real clients (the official app, XioDash) do the SET_PWD/button-press ceremony once and
    // keep the resulting password forever after, which is what lets them "just connect" on
    // every later open instead of re-pairing. Without this, every run of this app looked like a
    // brand-new first-time pairing attempt to the vehicle -- which a vehicle that already holds
    // someone else's password will never accept (see setPassword()'s fail reasons). Keyed by
    // serial, not MAC: a BLE MAC can rotate, the vehicle's own serial doesn't.
    private val prefs: android.content.SharedPreferences? by lazy {
        context?.getSharedPreferences("ninebot_v2_passwords", android.content.Context.MODE_PRIVATE)
    }

    private fun loadSavedPassword(serialNumber: String): ByteArray? {
        if (serialNumber.isEmpty()) return null
        val hex = prefs?.getString(serialNumber, null) ?: return null
        return try {
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().takeIf { it.size == 16 }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun savePassword(serialNumber: String, pwd: ByteArray) {
        if (serialNumber.isEmpty()) return
        prefs?.edit()?.putString(serialNumber, pwd.joinToString("") { "%02x".format(it) })?.apply()
    }

    private fun forgetSavedPassword(serialNumber: String) {
        if (serialNumber.isEmpty()) return
        prefs?.edit()?.remove(serialNumber)?.apply()
    }

    private val _status = MutableStateFlow<SessionStatusV2>(SessionStatusV2.NotStarted)
    val status: StateFlow<SessionStatusV2> = _status

    private val _pairingProgress = MutableStateFlow<PairingProgress?>(null)
    val pairingProgress: StateFlow<PairingProgress?> = _pairingProgress

    private fun findChar(service: UUID, char: UUID): BluetoothGattCharacteristic? {
        val svc = gatt.services.value.find { it.uuid == service } ?: return null
        return svc.getCharacteristic(char)
    }

    /** Subscribes to every notify characteristic under either generation's service, and records
     *  each generation's write characteristic (when present) for [preComm] to try. Web
     *  Bluetooth-style "only pre-declared services are visible" doesn't apply on Android -- any
     *  service the device actually exposes shows up in [GattClient.services] once discovered. */
    private suspend fun bindCharacteristics(): Boolean {
        var any = false
        for ((gen, spec) in NinebotGenerationsV2.ALL) {
            findChar(spec.serviceUuid, spec.writeUuid)?.let {
                writeCharsByGen[gen] = it
                any = true
            }
            findChar(spec.serviceUuid, spec.notifyUuid)?.let { notifyChar ->
                if (notifyChars.none { it.uuid == notifyChar.uuid }) {
                    notifyChars.add(notifyChar)
                    gatt.setNotificationsEnabled(notifyChar, true)
                }
            }
        }
        return any
    }

    /** Runs the three-phase Encryption2 handshake. May suspend (up to [pairingWaitMs]) if the
     *  vehicle needs its power button pressed to confirm a brand-new pairing, exactly like the
     *  legacy protocol's own pairing-button wait. */
    suspend fun start(deviceName: String?, pairingWaitMs: Long = 90_000): SessionStatusV2 {
        _status.value = SessionStatusV2.LookingForService
        gatt.note("Looking for the Ninebot custom service or Nordic UART (Encryption2)...")
        if (!bindCharacteristics()) {
            return fail("Neither the Ninebot custom service (6e400001-0000-...) nor Nordic UART is visible for Encryption2.")
        }
        collectJob = scope.launch { collectNotifications() }
        gatt.note("Found it. Reading the vehicle name (it is also the encryption key)...")

        var name = deviceName ?: ""
        try {
            findChar(NinebotV2Gatt.GENERIC_ACCESS_SERVICE, NinebotV2Gatt.DEVICE_NAME_CHAR)?.let { nameChar ->
                val result = gatt.readCharacteristic(nameChar)
                val value = result.value
                if (result.ok && value != null) {
                    val gattName = String(value, Charsets.US_ASCII).trimEnd('\u0000').trim()
                    if (gattName.isNotEmpty()) name = gattName
                }
            }
        } catch (_: Throwable) {
            // Advisory only -- the advertised name still works as a fallback.
        }

        _status.value = SessionStatusV2.ExchangingChallenge
        gatt.note("Requesting the pairing challenge (PRE_COMM)...")
        val response = preComm(name)
            ?: return fail(
                "Vehicle never answered the Encryption2 handshake on any generation/board " +
                    "combination tried (0x5AB5 over the Ninebot service, 0x5AA5 over Nordic " +
                    "UART; boards 0x04 and 0x21). Make sure it is switched on and the official " +
                    "Segway-Ninebot app is not connected.",
            )
        if (response.payload.size < 30) {
            return fail("Short PRE_COMM response (${response.payload.size} bytes) -- cannot read the authentication parameters.")
        }

        authParam = response.payload.copyOfRange(0, 16)
        serial = String(response.payload.copyOfRange(16, 30), Charsets.US_ASCII).trimEnd('\u0000').trim()
        val hasStoredPassword = response.index != 0
        if (password == null) {
            // A password this app registered on an earlier run/launch -- real clients (the
            // official app, XioDash) do the SET_PWD/button-press ceremony once and keep reusing
            // the result, which is what "just connects" without a fresh login every time. See
            // loadSavedPassword()'s doc comment.
            loadSavedPassword(serial.orEmpty())?.let {
                password = it
                gatt.note("Using a password saved from a previous pairing with this vehicle.")
            }
        }
        gatt.note(
            "Got a challenge from ${if (generation == "gen3") "the Ninebot service" else "Nordic UART"}; " +
                "serial ${serial.takeUnless { it.isNullOrEmpty() } ?: "(unknown)"}. Stored pairing reported: $hasStoredPassword.",
        )

        crypto.setAuth(authParam)
        crypto.startSn()
        receiveBuffer = ByteArray(0)
        drain()

        val existingPassword = password
        if (!(existingPassword != null && hasStoredPassword)) {
            crypto.setKey(name.encodeToByteArray(), authParam)
            val failure = setPassword(pairingWaitMs, hasStoredPassword)
            if (failure != null) return failure
        }

        _status.value = SessionStatusV2.Authenticating
        gatt.note("Sending AUTH...")
        val payload = padRight(serial.orEmpty().encodeToByteArray(), 14)
        crypto.setKey(password!!, authParam)
        // Some models won't answer AUTH until the password is re-asserted this session, even
        // when PRE_COMM already reported a stored one -- the upstream project's own decrypted
        // capture of the official app on a real device shows three ignored AUTH attempts before
        // SET_PWD, then the next AUTH answered. Budget enough cycles for that, not just one retry.
        val maxAuthCycles = 4
        var auth: NbFrameV2? = null
        for (cycle in 0 until maxAuthCycles) {
            if (!isConnected()) {
                return fail(
                    "The vehicle closed the connection during authentication. It is most likely " +
                        "still linked to another client and refusing this session.",
                )
            }
            auth = request(board, NbCommandV2.AUTH.value, 0, payload, NbCommandV2.AUTH.value, 4000)
            if (auth != null || cycle == maxAuthCycles - 1) break
            if (!isConnected()) {
                return fail(
                    "The vehicle closed the connection during authentication. It is most likely " +
                        "still linked to another client and refusing this session.",
                )
            }
            gatt.note("AUTH unanswered (attempt ${cycle + 1}/$maxAuthCycles); re-asserting the password and retrying...")
            request(board, NbCommandV2.SET_PWD.value, 0, password!!, NbCommandV2.SET_PWD.value, 8000)
            crypto.setKey(password!!, authParam)
        }
        if (auth == null) {
            return fail(
                "Vehicle did not answer authentication after $maxAuthCycles attempts, with or " +
                    "without re-asserting the password. The usual cause is a wrong pairing " +
                    "password -- a frame the vehicle cannot authenticate is dropped silently " +
                    "rather than refused.",
            )
        }
        if (auth.index != 1) {
            password = null // force a fresh pairing next time
            forgetSavedPassword(serial.orEmpty()) // it's not valid anymore; don't keep offering it
            return fail("Vehicle rejected authentication -- the stored pairing is no longer valid. Reconnect and confirm pairing on the vehicle again.")
        }
        savePassword(serial.orEmpty(), password!!) // so the next connection can skip SET_PWD entirely
        gatt.note("Authenticated -- session is live.")
        _status.value = SessionStatusV2.Authenticated
        return SessionStatusV2.Authenticated
    }

    /** Tries every (generation, board) combination this link actually exposes a write
     *  characteristic for, in order, until one answers PRE_COMM. A vehicle answers only when the
     *  sync byte, the keystream and the GATT channel all match its generation -- every wrong
     *  combination fails the same silent way, so the sweep tries the real ones rather than
     *  mixing them. */
    private suspend fun preComm(name: String): NbFrameV2? {
        val boards = listOf(BOARD_BLE_V2, BOARD_BLE_CLASSIC_V2)
        for ((gen, spec) in NinebotGenerationsV2.ALL) {
            val wChar = writeCharsByGen[gen] ?: continue
            for (b in boards) {
                generation = gen
                board = b
                writeChar = wChar
                sync2 = spec.sync2
                crypto = NbCryptoV2(spec.gen2Keystream)
                crypto.resetSn()
                crypto.setKey(name.encodeToByteArray(), if (spec.gen2Keystream) NbCryptoV2.FW_DATA else null)
                gatt.note("PRE_COMM try: $gen (sync 5A${"%02X".format(sync2)}, board 0x${"%02X".format(b)})")
                drain()
                val resp = request(b, NbCommandV2.PRE_COMM.value, 0, ByteArray(0), NbCommandV2.PRE_COMM.value, 2500)
                if (resp != null) return resp
            }
        }
        return null
    }

    /** Registers a session password, waiting for the user to confirm on the vehicle. Returns
     *  null on success, or the [SessionStatusV2.Failed] to propagate on failure. */
    private suspend fun setPassword(pairingWaitMs: Long, alreadyPaired: Boolean): SessionStatusV2.Failed? {
        val newPassword = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val deadline = System.currentTimeMillis() + pairingWaitMs
        var notified = false
        undecryptable = 0
        _status.value = SessionStatusV2.AwaitingPairingButtonPress
        var attempt = 0
        while (true) {
            attempt += 1
            // The vehicle drops the link when it isn't going to pair -- writing on regardless
            // just produces a wall of confusing GATT-disconnected errors until the deadline
            // eventually arrives. Bail the moment it happens.
            if (!isConnected()) {
                _pairingProgress.value = null
                return fail("The vehicle closed the connection during pairing. It is most likely still linked to another client and refusing to pair.")
            }
            val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
            _pairingProgress.value = PairingProgress(attempt, remainingMs, pairingWaitMs)
            val resp = request(board, NbCommandV2.SET_PWD.value, 0, newPassword, NbCommandV2.SET_PWD.value, 2500)
            if (resp != null && resp.index == 1) {
                password = newPassword
                gatt.note("Pairing confirmed on the vehicle.")
                _pairingProgress.value = null
                return null
            }
            if (resp == null && undecryptable > 0) {
                // The vehicle did answer, just encrypted with a key we don't have -- it's still
                // bound to another client and is talking to us with that client's password.
                // Waiting cannot fix this, so don't wait out the rest of the deadline to say so.
                _pairingProgress.value = null
                return fail("The vehicle answered the pairing request but encrypted its reply with a key we do not have, so it is still bound to another client. Unlink it in the Segway-Ninebot app and try again.")
            }
            if (!notified && !alreadyPaired) {
                gatt.note(
                    "Scooter doesn't recognize this app yet -- it needs the power button " +
                        "pressed on the scooter itself to confirm pairing, same as first-time " +
                        "setup in the official app. Waiting...",
                )
                notified = true
            }
            if (System.currentTimeMillis() >= deadline) {
                _pairingProgress.value = null
                return if (alreadyPaired) {
                    fail("The vehicle refuses to register a new pairing because it is still linked to another client. Unlink it in the Segway-Ninebot app and try again.")
                } else {
                    fail("Pairing was not confirmed on the vehicle. Press its power button once while this app is connecting, then retry -- the window is about ${pairingWaitMs / 1000}s.")
                }
            }
            delay(500)
        }
    }

    private fun fail(reason: String): SessionStatusV2.Failed {
        gatt.noteError("Failed: $reason")
        _pairingProgress.value = null
        val failed = SessionStatusV2.Failed(reason)
        _status.value = failed
        return failed
    }

    private fun drain() {
        while (true) {
            if (inbox.tryReceive().isFailure) break
        }
    }

    /** How many leading bytes of [raw] echo a frame we just sent, or 0. Some vehicles
     *  (protocol_v2.py notes this on an E110SE) send back the frames they take in, ours included
     *  -- with writes cut to 20 bytes that can come back as a whole sent frame, or as a cut-off
     *  start of one followed by the next real frame's sync bytes. Decrypting an echo with our own
     *  key succeeds (it's exactly what we just encrypted), which is harmless; a *partial* echo
     *  straddling a chunk boundary does not decrypt, and -- critically -- during [setPassword]
     *  that gets misread as "the vehicle replied with a key we don't have, so it's bound to
     *  another client", a false positive this exists to rule out. Matching only a few header
     *  bytes would not do: the header is the same for every frame of a given length. */
    private fun echoLength(raw: ByteArray): Int {
        for (sent in recentTx) {
            var common = 0
            val n = minOf(sent.size, raw.size)
            while (common < n && sent[common] == raw[common]) common += 1
            val looksLikeSync = common + 1 < raw.size &&
                raw[common] == SYNC1_V2 &&
                (raw[common + 1] == 0xA5.toByte() || raw[common + 1] == 0xB5.toByte())
            if (common == sent.size || (common >= 9 && looksLikeSync)) return common
        }
        return 0
    }

    /** Reassembles notification fragments into decrypted frames, same sync-byte scan as
     *  protocol_v2.py's `_on_notify`. */
    private suspend fun collectNotifications() {
        gatt.notifications.collect { (uuid, bytes) ->
            if (notifyChars.none { it.uuid == uuid }) return@collect
            receiveBuffer += bytes

            while (true) {
                var start = -1
                for (marker in byteArrayOf(0xA5.toByte(), 0xB5.toByte())) {
                    val idx = indexOfPair(receiveBuffer, SYNC1_V2, marker)
                    if (idx >= 0 && (start < 0 || idx < start)) start = idx
                }
                if (start < 0) {
                    receiveBuffer = if (receiveBuffer.isNotEmpty()) receiveBuffer.copyOfRange(receiveBuffer.size - 1, receiveBuffer.size) else receiveBuffer
                    return@collect
                }
                if (start > 0) receiveBuffer = receiveBuffer.copyOfRange(start, receiveBuffer.size)
                if (receiveBuffer.size < 3) return@collect

                val total = (receiveBuffer[2].toInt() and 0xFF) + 13 // 7 header/plaintext bytes + 6 tail
                if (receiveBuffer.size < total) return@collect

                val raw = receiveBuffer.copyOfRange(0, total)
                receiveBuffer = receiveBuffer.copyOfRange(total, receiveBuffer.size)

                val echo = echoLength(raw)
                if (echo > 0) {
                    receiveBuffer = raw.copyOfRange(echo, raw.size) + receiveBuffer
                    gatt.note("Ignoring the vehicle's echo of our own frame ($echo bytes).")
                    continue
                }

                val (plaintext, decStatus) = crypto.decrypt(raw)
                if (decStatus != NbCryptoV2.SUCCESS) {
                    // A reply we cannot decrypt is indistinguishable from no reply at all unless
                    // we say so -- during SET_PWD it means the vehicle is answering with a
                    // password we don't hold (bound to another client). See setPassword().
                    undecryptable += 1
                    continue
                }
                val frame = parseFrameV2(plaintext) ?: continue
                inbox.trySend(frame)
            }
        }
    }

    private suspend fun send(plaintext: ByteArray) {
        val wc = writeChar ?: return
        val data = crypto.encrypt(plaintext)
        recentTx.add(data)
        while (recentTx.size > 4) recentTx.removeAt(0)
        // Chunked to 20 bytes like NinebotSession.kt's send() -- AUTH (27 bytes) / SET_PWD (29
        // bytes) both exceed the minimum ATT MTU, so some fragmentation is unavoidable. The
        // vehicle is expected to reassemble.
        var offset = 0
        while (offset < data.size) {
            val len = minOf(20, data.size - offset)
            val chunk = data.copyOfRange(offset, offset + len)
            val writeType = if (wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            gatt.writeCharacteristic(wc, chunk, writeType)
            offset += len
        }
    }

    /** Sends one frame and waits (no resend) for the matching reply -- matches protocol_v2.py's
     *  `_request`, which relies on the caller re-invoking it (see [preComm]'s sweep,
     *  [setPassword]'s polling loop) rather than resending internally. */
    private suspend fun request(target: Int, command: Int, index: Int, payload: ByteArray, expect: Int, timeoutMs: Long = 3000): NbFrameV2? {
        drain()
        send(buildFrameV2(target, command, index, payload, sync2))
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val frame = withTimeoutOrNull(remaining) { inbox.receive() } ?: break
            if (frame.command == expect) return frame
        }
        return null
    }

    /** Reads one register on [RegisterDescriptorV2.board] (defaults to the VCU, 0x16). Distinct
     *  from [board], the handshake board: once authenticated, register reads/writes target the
     *  vehicle's data boards, not the BLE board PRE_COMM/SET_PWD/AUTH went to. */
    suspend fun readRegister(desc: RegisterDescriptorV2): Result<String> {
        if (_status.value != SessionStatusV2.Authenticated) {
            return Result.failure(IllegalStateException("Session not authenticated yet"))
        }
        val resp = request(desc.board, NbCommandV2.READ.value, desc.index, byteArrayOf(desc.length.toByte()), NbCommandV2.READ_RESP.value, 3000)
            ?: return Result.failure(RuntimeException("Timed out reading ${desc.label}"))
        return try {
            Result.success(desc.decode(resp.payload.copyOfRange(0, minOf(desc.length, resp.payload.size))))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun writeRegisterLe16(desc: RegisterDescriptorV2, value: Int): Result<Unit> {
        if (!desc.writable) return Result.failure(IllegalArgumentException("${desc.label} is not writable"))
        if (_status.value != SessionStatusV2.Authenticated) {
            return Result.failure(IllegalStateException("Session not authenticated yet"))
        }
        val payload = byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())
        val resp = request(desc.board, NbCommandV2.WRITE.value, desc.index, payload, NbCommandV2.WRITE_RESP.value, 3000)
            ?: return Result.failure(RuntimeException("Timed out writing ${desc.label}"))
        return if (resp.command == NbCommandV2.WRITE_RESP.value) {
            Result.success(Unit)
        } else {
            Result.failure(RuntimeException("Unexpected reply to write: 0x${"%02X".format(resp.command)}"))
        }
    }

    fun close() {
        collectJob?.cancel()
        inbox.close()
    }
}

private fun indexOfPair(bytes: ByteArray, b0: Byte, b1: Byte): Int {
    for (i in 0 until bytes.size - 1) {
        if (bytes[i] == b0 && bytes[i + 1] == b1) return i
    }
    return -1
}

private fun padRight(bytes: ByteArray, len: Int): ByteArray {
    val out = ByteArray(len)
    System.arraycopy(bytes, 0, out, 0, minOf(len, bytes.size))
    return out
}
