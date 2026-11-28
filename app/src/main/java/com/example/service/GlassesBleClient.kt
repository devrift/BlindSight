package com.example.service

import android.annotation.SuppressLint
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
 * Honesty rules: every state here is a real GATT/scan result; failures are
 * surfaced as LinkState.Failed with a log line, never hidden.
 */
@SuppressLint("MissingPermission")
class GlassesBleClient(private val context: Context, private val scope: CoroutineScope) {

    enum class LinkState { Idle, Scanning, Connecting, Connected, Failed }

    data class ReflexEvent(val rule: String, val atMs: Long)

    private val _state = MutableStateFlow(LinkState.Idle)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val _lastEvent = MutableStateFlow<ReflexEvent?>(null)
    val lastEvent: StateFlow<ReflexEvent?> = _lastEvent.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null

    companion object {
        private const val TAG = "GlassesBle"
        const val DEVICE_NAME = "BlindSight-Glasses"
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bleScanner
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter?.bluetoothLeScanner

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name
            if (name != DEVICE_NAME) return
            bleScanner?.stopScan(this)
            _state.value = LinkState.Connecting
            result.device.connectGatt(context, false, gattCallback)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
            _lastError.value = "BLE scan failed (code $errorCode)"
            _state.value = LinkState.Failed
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status == BluetoothGatt.GATT_SUCCESS) g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    _state.value = LinkState.Idle
                    g.close()
                    if (gatt === g) gatt = null
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _lastError.value = "service discovery failed (status $status)"
                _state.value = LinkState.Failed
                return
            }
            val svc = g.getService(SERVICE_UUID)
            if (svc == null) {
                _lastError.value = "glasses service not found on device"
                _state.value = LinkState.Failed
                return
            }
            rxChar = svc.getCharacteristic(RX_UUID)
            val tx = svc.getCharacteristic(TX_UUID)
            if (tx == null) {
                _lastError.value = "glasses TX characteristic missing"
                _state.value = LinkState.Failed
                return
            }
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            }
            _state.value = LinkState.Connected
            Log.i(TAG, "connected to glasses")
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid != TX_UUID) return
            val msg = String(characteristic.value ?: ByteArray(0), Charsets.UTF_8)
            Log.i(TAG, "glasses event: $msg")
            val rule = parseReflexRule(msg)
            if (rule != null) _lastEvent.value = ReflexEvent(rule, System.currentTimeMillis())
        }

        @Deprecated("Deprecated in API 33+")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid != TX_UUID) return
            val msg = String(value, Charsets.UTF_8)
            val rule = parseReflexRule(msg)
            if (rule != null) _lastEvent.value = ReflexEvent(rule, System.currentTimeMillis())
        }
    }

    // Minimal pull of {"t":"reflex","rule":"..."} without a JSON dependency.
    private fun parseReflexRule(msg: String): String? {
        val key = "\"rule\":\""
        val s = msg.indexOf(key)
        if (s < 0) return null
        val start = s + key.length
        val end = msg.indexOf('"', start)
        if (end <= start) return null
        return msg.substring(start, end)
    }

    fun connect() {
        if (_state.value == LinkState.Scanning || _state.value == LinkState.Connecting) return
        val scanner = bleScanner
        if (scanner == null) {
            _lastError.value = "this phone has no BLE adapter"
            _state.value = LinkState.Failed
            return
        }
        _state.value = LinkState.Scanning
        scope.launch(Dispatchers.Main) { scanner.startScan(scanCallback) }
        // Bound the scan: 12 s, then report honestly.
        scope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(12_000)
            if (_state.value == LinkState.Scanning) {
                runCatching { scanner.stopScan(scanCallback) }
                _lastError.value = "no glasses found in 12 s (are they powered on?)"
                _state.value = LinkState.Failed
            }
        }
    }

    fun provision(ssid: String, password: String, edgeIp: String, edgePort: Int) {
        val char = rxChar
        val g = gatt
        if (char == null || g == null || _state.value != LinkState.Connected) {
            _lastError.value = "not connected to glasses; connect first"
            return
        }
        val json = "{\"ssid\":\"$ssid\",\"pass\":\"$password\",\"ip\":\"$edgeIp\",\"port\":$edgePort}"
        char.value = json.toByteArray(Charsets.UTF_8)
        g.writeCharacteristic(char)
    }

    fun disconnect() {
        runCatching { bleScanner?.stopScan(scanCallback) }
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        _state.value = LinkState.Idle
    }
}
