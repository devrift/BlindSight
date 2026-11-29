package com.example.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * BLE bridge to the BlindSight glasses firmware (Nordic UART Service).
 *
 * Two jobs, matching the firmware side:
 *  1. RECEIVE reflex events: the glasses notify {"t":"reflex","rule":"..."}
 *     on every obstacle decision, so the PHONE can speak/act on them through
 *     the user's own earphones - audio from the phone with zero Wi-Fi.
 *  2. PROVISION: write {"ssid":..,"pass":..,"ip":..,"port":..} to the RX
 *     characteristic while the phone stays on its own network (fixes the
 *     captive-portal complaint where joining the ESP32 AP killed the
 *     phone's data).
 *
 * Honesty rules, enforced by the state machine below:
 *  - [LinkState.Connected] is only reported once the CCCD descriptor write has
 *    actually succeeded, i.e. once notifications can really arrive. Discovering
 *    the service is not enough.
 *  - Every failure carries a human sentence in [lastError] so the UI can speak
 *    it. A silent "Failed" is useless to a blind user.
 *  - No state is invented: there is no simulated link and no optimistic
 *    "connected" before the radio agrees.
 */
@SuppressLint("MissingPermission")
class GlassesBleClient(private val context: Context, private val scope: CoroutineScope) {

    enum class LinkState { Idle, Scanning, Connecting, Connected, Failed }

    /** Outcome of a provisioning write, so the UI can say what really happened. */
    enum class ProvisionState { Idle, Sending, Accepted, Rejected }

    data class ReflexEvent(val rule: String, val atMs: Long)

    private val _state = MutableStateFlow(LinkState.Idle)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val _lastEvent = MutableStateFlow<ReflexEvent?>(null)
    val lastEvent: StateFlow<ReflexEvent?> = _lastEvent.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _provisionState = MutableStateFlow(ProvisionState.Idle)
    val provisionState: StateFlow<ProvisionState> = _provisionState.asStateFlow()

    /** Negotiated ATT payload size; 20 bytes until the MTU request completes. */
    private val _mtu = MutableStateFlow(DEFAULT_ATT_PAYLOAD)
    val mtu: StateFlow<Int> = _mtu.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var scanTimeoutJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    private var userAskedToDisconnect = false

    companion object {
        private const val TAG = "GlassesBle"
        const val DEVICE_NAME = "BlindSight-Glasses"
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val REQUESTED_MTU = 517
        private const val DEFAULT_ATT_PAYLOAD = 20
        private const val MAX_RECONNECT_ATTEMPTS = 3

        /**
         * Permissions the scan genuinely needs on this Android version.
         *
         * On API 31+ BLUETOOTH_SCAN/CONNECT are enough because the manifest
         * declares neverForLocation. On API 30 and below the platform only
         * delivers BLE scan results when a location permission is granted -
         * asking for nothing (the old behaviour) made the scan return zero
         * results with no error at all.
         */
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }

    private val bleScanner
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
            ?.adapter?.bluetoothLeScanner

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name
            if (name != DEVICE_NAME) return
            runCatching { bleScanner?.stopScan(this) }
            scanTimeoutJob?.cancel()
            connectTo(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
            // Code 1 = already started, 2 = internal error, 3 = feature
            // unsupported, 4 = out of hardware resources.
            _lastError.value = when (errorCode) {
                1 -> "A Bluetooth scan is already running. Wait a moment and try again."
                2 -> "Bluetooth reported an internal error. Toggle Bluetooth off and on."
                3 -> "This phone does not support Bluetooth Low Energy scanning."
                4 -> "Bluetooth is out of resources. Close other Bluetooth apps and retry."
                else -> "Bluetooth scan failed (code $errorCode)."
            }
            _state.value = LinkState.Failed
        }
    }

    private fun connectTo(device: BluetoothDevice) {
        userAskedToDisconnect = false
        _state.value = LinkState.Connecting
        // The GATT handle MUST be kept: without it the link can never be closed,
        // provisioning can never write, and disconnect() does nothing.
        val handle = runCatching {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (handle == null) {
            _lastError.value = "Android refused to open a Bluetooth link to the glasses."
            _state.value = LinkState.Failed
            return
        }
        gatt = handle

        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch(Dispatchers.Main) {
            delay(CONNECT_TIMEOUT_MS)
            if (_state.value == LinkState.Connecting) {
                _lastError.value = "The glasses did not answer the connection request in " +
                    "${CONNECT_TIMEOUT_MS / 1000} seconds. Are they powered on and within a few metres?"
                closeGatt()
                _state.value = LinkState.Failed
            }
        }
    }

    private fun closeGatt() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        val g = gatt ?: return
        gatt = null
        rxChar = null
        runCatching { g.disconnect() }
        runCatching { g.close() }
    }

    private fun fail(reason: String) {
        Log.w(TAG, reason)
        _lastError.value = reason
        _state.value = LinkState.Failed
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        fail(describeGattStatus(status))
                        closeGatt()
                        scheduleReconnect()
                        return
                    }
                    // Ask for a big MTU first: the provisioning JSON is around
                    // 90 bytes and the default ATT payload is only 20, which the
                    // ESP32 BLE stack may deliver as a truncated final chunk.
                    val asked = runCatching { g.requestMtu(REQUESTED_MTU) }.getOrDefault(false)
                    if (!asked) {
                        Log.w(TAG, "MTU request rejected; continuing with default payload")
                        runCatching { g.discoverServices() }
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasConnected = _state.value == LinkState.Connected
                    closeGatt()
                    _mtu.value = DEFAULT_ATT_PAYLOAD
                    if (userAskedToDisconnect) {
                        _state.value = LinkState.Idle
                        return
                    }
                    if (wasConnected) {
                        // An unexpected drop is an event the user must hear about,
                        // not a silent return to "off".
                        fail(
                            "The glasses link dropped" +
                                if (status != BluetoothGatt.GATT_SUCCESS) {
                                    " (${describeGattStatus(status)})"
                                } else {
                                    ""
                                } + ". Warnings from the glasses have stopped."
                        )
                        scheduleReconnect()
                    } else {
                        _state.value = LinkState.Idle
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            _mtu.value = if (status == BluetoothGatt.GATT_SUCCESS) {
                (mtu - 3).coerceAtLeast(DEFAULT_ATT_PAYLOAD)
            } else {
                DEFAULT_ATT_PAYLOAD
            }
            Log.i(TAG, "MTU payload now ${_mtu.value} bytes")
            // Proceed either way: a small MTU still works, the firmware just
            // reassembles the provisioning message from several writes.
            runCatching { g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Could not read the glasses' Bluetooth services (${describeGattStatus(status)}).")
                closeGatt()
                scheduleReconnect()
                return
            }
            val svc = g.getService(SERVICE_UUID)
            if (svc == null) {
                fail("Connected, but this device is not running BlindSight glasses firmware.")
                closeGatt()
                return
            }
            val rx = svc.getCharacteristic(RX_UUID)
            val tx = svc.getCharacteristic(TX_UUID)
            if (rx == null) {
                fail("The glasses have no setup channel, so Wi-Fi details cannot be sent.")
                closeGatt()
                return
            }
            if (tx == null) {
                fail("The glasses have no warning channel, so obstacle alerts cannot arrive.")
                closeGatt()
                return
            }
            rxChar = rx
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                fail("The glasses warning channel cannot be subscribed to.")
                closeGatt()
                return
            }
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            val written = g.writeDescriptor(cccd)
            if (!written) {
                fail("Android refused to subscribe to the glasses warnings. Retry in a moment.")
                closeGatt()
                return
            }
            // Deliberately NOT Connected yet: onDescriptorWrite decides.
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Subscribing to the glasses warnings failed (${describeGattStatus(status)}).")
                closeGatt()
                scheduleReconnect()
                return
            }
            reconnectAttempts = 0
            _lastError.value = null
            _state.value = LinkState.Connected
            Log.i(TAG, "connected and subscribed to glasses warnings")
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != RX_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                _provisionState.value = ProvisionState.Accepted
            } else {
                _provisionState.value = ProvisionState.Rejected
                fail("Sending the Wi-Fi details to the glasses failed (${describeGattStatus(status)}).")
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid != TX_UUID) return
            @Suppress("DEPRECATION")
            val msg = String(characteristic.value ?: ByteArray(0), Charsets.UTF_8)
            handleGlassesMessage(msg)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != TX_UUID) return
            handleGlassesMessage(String(value, Charsets.UTF_8))
        }
    }

    private fun handleGlassesMessage(msg: String) {
        Log.i(TAG, "glasses event: $msg")
        if (msg.isBlank()) return
        // "saved" is the firmware's acknowledgement that it stored the Wi-Fi
        // details and is about to restart. Say so instead of leaving the user
        // guessing why the link just vanished.
        if (msg.contains("saved")) {
            _lastError.value = null
            return
        }
        val rule = parseReflexRule(msg)
        if (rule != null) {
            _lastEvent.value = ReflexEvent(rule, System.currentTimeMillis())
        }
    }

    /** Human wording for the GATT status codes people actually hit. */
    private fun describeGattStatus(status: Int): String = when (status) {
        8 -> "Bluetooth link timed out"
        19 -> "the glasses went out of range or lost power"
        22 -> "the glasses ended the link"
        34 -> "Bluetooth is congested; try again"
        133 -> "Android Bluetooth error 133 - toggle Bluetooth off and on, then retry"
        147 -> "Bluetooth is blocked by another app"
        257 -> "the request was not allowed"
        else -> "Bluetooth status $status"
    }

    private fun scheduleReconnect() {
        if (userAskedToDisconnect) return
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            _lastError.value = "Stopped retrying after $MAX_RECONNECT_ATTEMPTS attempts. " +
                "Tap Connect when the glasses are back in range."
            return
        }
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.Main) {
            reconnectAttempts += 1
            val waitMs = 2_000L * reconnectAttempts
            Log.i(TAG, "reconnect attempt $reconnectAttempts in ${waitMs}ms")
            delay(waitMs)
            if (!userAskedToDisconnect && _state.value != LinkState.Connected) {
                connect()
            }
        }
    }

    /**
     * Minimal pull of {"t":"reflex","rule":"..."} without a JSON dependency.
     * Returns null when the message carries no rule, so nothing is invented.
     */
    private fun parseReflexRule(msg: String): String? {
        val key = "\"rule\":\""
        val s = msg.indexOf(key)
        if (s < 0) return null
        val start = s + key.length
        var end = start
        while (end < msg.length) {
            val ch = msg[end]
            if (ch == '\\' && end + 1 < msg.length) {
                end += 2
                continue
            }
            if (ch == '"') break
            end++
        }
        if (end <= start || end >= msg.length) return null
        return msg.substring(start, end)
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
            .ifBlank { null }
    }

    fun connect() {
        if (_state.value == LinkState.Scanning || _state.value == LinkState.Connecting) return
        userAskedToDisconnect = false
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            fail("This phone has no Bluetooth adapter.")
            return
        }
        if (!adapter.isEnabled) {
            fail("Bluetooth is switched off. Turn Bluetooth on, then tap Connect again.")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            fail("Bluetooth is on but scanning is unavailable. Toggle Bluetooth off and on.")
            return
        }
        _lastError.value = null
        _state.value = LinkState.Scanning
        scope.launch(Dispatchers.Main) {
            runCatching { scanner.startScan(scanCallback) }
                .onFailure { fail("Could not start the Bluetooth scan: ${it.message}") }
        }
        // Bound the scan, then report honestly instead of spinning forever.
        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch(Dispatchers.Main) {
            delay(SCAN_TIMEOUT_MS)
            if (_state.value == LinkState.Scanning) {
                runCatching { scanner.stopScan(scanCallback) }
                fail(
                    "No glasses found in ${SCAN_TIMEOUT_MS / 1000} seconds. " +
                        "Check that they are powered on and that Bluetooth permission was granted."
                )
            }
        }
    }

    /**
     * Sends Wi-Fi + edge-server details to the glasses.
     *
     * The payload is chunked to the negotiated MTU because the ESP32 BLE stack
     * can hand a long write to the sketch as separate pieces; the firmware
     * reassembles until it sees a closing brace.
     *
     * @return true when the write was handed to the radio. The real outcome
     *         arrives on [provisionState] / [lastError].
     */
    fun provision(ssid: String, password: String, edgeIp: String, edgePort: Int): Boolean {
        val char = rxChar
        val g = gatt
        if (char == null || g == null || _state.value != LinkState.Connected) {
            _provisionState.value = ProvisionState.Rejected
            fail("Not connected to the glasses. Tap Connect first, then send the setup details.")
            return false
        }
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) {
            _provisionState.value = ProvisionState.Rejected
            fail("A Wi-Fi network name is required.")
            return false
        }
        if (cleanSsid.length > 32) {
            _provisionState.value = ProvisionState.Rejected
            fail("That Wi-Fi name is longer than 32 characters, which the glasses cannot store.")
            return false
        }
        if (password.length > 63) {
            _provisionState.value = ProvisionState.Rejected
            fail("That Wi-Fi password is longer than 63 characters, which WPA2 does not allow.")
            return false
        }
        val cleanIp = edgeIp.trim()
        if (!cleanIp.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
            _provisionState.value = ProvisionState.Rejected
            fail("That does not look like an IP address for the Pi, for example 192.168.1.100.")
            return false
        }
        if (edgePort < 1 || edgePort > 65535) {
            _provisionState.value = ProvisionState.Rejected
            fail("The Pi port must be between 1 and 65535.")
            return false
        }

        val json = "{\"ssid\":\"${escapeForJson(cleanSsid)}\"," +
            "\"pass\":\"${escapeForJson(password)}\"," +
            "\"ip\":\"$cleanIp\"," +
            "\"port\":$edgePort}"
        val bytes = json.toByteArray(Charsets.UTF_8)
        val chunkSize = _mtu.value.coerceAtLeast(DEFAULT_ATT_PAYLOAD)

        _provisionState.value = ProvisionState.Sending
        Log.i(TAG, "provisioning glasses: ${bytes.size} bytes in " +
            "${(bytes.size + chunkSize - 1) / chunkSize} chunk(s), ssid=$cleanSsid, pi=$cleanIp:$edgePort")

        var offset = 0
        while (offset < bytes.size) {
            val end = (offset + chunkSize).coerceAtMost(bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            @Suppress("DEPRECATION")
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            char.value = slice
            @Suppress("DEPRECATION")
            val queued = g.writeCharacteristic(char)
            if (!queued) {
                _provisionState.value = ProvisionState.Rejected
                fail("Android would not send the setup details to the glasses. Try again.")
                return false
            }
            offset = end
            // GATT allows one outstanding operation at a time; a short gap keeps
            // the stack from rejecting the next write with a busy error.
            if (offset < bytes.size) {
                runCatching { Thread.sleep(60) }
            }
        }
        return true
    }

    /** Keeps a quote or backslash in a network name from breaking the payload. */
    private fun escapeForJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"")

    fun disconnect() {
        userAskedToDisconnect = true
        reconnectJob?.cancel()
        scanTimeoutJob?.cancel()
        runCatching { bleScanner?.stopScan(scanCallback) }
        closeGatt()
        _provisionState.value = ProvisionState.Idle
        _state.value = LinkState.Idle
    }
}
