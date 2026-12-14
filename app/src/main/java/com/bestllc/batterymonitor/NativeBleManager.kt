package com.bestllc.batterymonitor

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("MissingPermission")
class NativeBleManager(
    private val context: Context,
    private val onRequestPermissions: () -> Unit,
    private val onRequestEnableBt: () -> Unit,
    private val onScanDeviceFound: (mac: String, name: String, rssi: Int, isJbd: Boolean) -> Unit,
    private val onSlotStateChanged: (slotKey: String, state: String, mac: String, name: String) -> Unit,
    private val onSlotBytesReceived: (slotKey: String, hexBytes: String) -> Unit
) {
    companion object {
        val UUID_JBD_SERVICE: UUID = UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb")
        val UUID_JBD_RX_NOTIFY: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
        val UUID_JBD_TX_WRITE: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val PARCEL_JBD_SERVICE: ParcelUuid = ParcelUuid(UUID_JBD_SERVICE)
        private val HEX_ARRAY: CharArray = "0123456789ABCDEF".toCharArray()
    }

    private data class SlotConnection(
        val slotKey: String,
        val mac: String,
        var deviceName: String = "",
        var gatt: BluetoothGatt? = null,
        var txChar: BluetoothGattCharacteristic? = null,
        var rxChar: BluetoothGattCharacteristic? = null,
        var isReady: Boolean = false,
        var readyFallbackRunnable: Runnable? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = ConcurrentHashMap<String, SlotConnection>()
    private var isScanning = false
    private var lastScanStartedAt = 0L

    private val autoStopScanRunnable = Runnable { stopScan() }

    private val bluetoothAdapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val mac = dev.address ?: return
            val rawName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                ?: dev.name?.takeIf { it.isNotBlank() }
                ?: ""

            val uuids = result.scanRecord?.serviceUuids.orEmpty()
            val hasFf00 = uuids.any { it == PARCEL_JBD_SERVICE }
            val lower = rawName.lowercase()
            val looksLikeBms = hasFf00 ||
                lower.contains("lifepo") ||
                lower.contains("xiaoxiang") ||
                lower.contains("jbd") ||
                lower.contains("mehrpow") ||
                lower.contains("smart") ||
                lower.contains("bms") ||
                lower.contains("12v") ||
                lower.contains("100ah") ||
                lower.startsWith("dp-") ||
                lower.startsWith("sp")

            if (rawName.isBlank() && !hasFf00) return

            val displayName = if (rawName.isNotBlank()) rawName else "JBD-BMS (${mac.takeLast(5)})"
            onScanDeviceFound(mac.uppercase(), displayName, result.rssi, looksLikeBms)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (item in results) {
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, item)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
        }
    }

    fun startScan() {
        mainHandler.post {
            if (!hasBlePermissions()) {
                onRequestPermissions()
                return@post
            }
            val adapter = bluetoothAdapter
            if (adapter == null || !adapter.isEnabled) {
                onRequestEnableBt()
                return@post
            }
            val now = System.currentTimeMillis()
            if (isScanning && (now - lastScanStartedAt) < 3500L) {
                return@post
            }
            val scanner = adapter.bluetoothLeScanner ?: return@post
            if (isScanning) {
                try { scanner.stopScan(scanCallback) } catch (_: Exception) {}
                isScanning = false
            }

            try {
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(null, settings, scanCallback)
                isScanning = true
                lastScanStartedAt = now
                mainHandler.removeCallbacks(autoStopScanRunnable)
                mainHandler.postDelayed(autoStopScanRunnable, 24_000L)
            } catch (_: Exception) {
                isScanning = false
            }
        }
    }

    fun stopScan() {
        mainHandler.post {
            mainHandler.removeCallbacks(autoStopScanRunnable)
            if (!isScanning) return@post
            isScanning = false
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Exception) {}
        }
    }

    fun connectMac(slotKey: String, mac: String) {
        mainHandler.post {
            val cleanMac = mac.trim().uppercase()
            if (!BluetoothAdapter.checkBluetoothAddress(cleanMac)) {
                onSlotStateChanged(slotKey, "disconnected", cleanMac, "")
                return@post
            }
            if (!hasBlePermissions()) {
                onRequestPermissions()
                onSlotStateChanged(slotKey, "disconnected", cleanMac, "")
                return@post
            }
            val adapter = bluetoothAdapter
            if (adapter == null || !adapter.isEnabled) {
                onRequestEnableBt()
                onSlotStateChanged(slotKey, "disconnected", cleanMac, "")
                return@post
            }

            teardownSlotInternal(slotKey, notifyDisconnected = false)

            val device: BluetoothDevice = try {
                adapter.getRemoteDevice(cleanMac)
            } catch (_: Exception) {
                onSlotStateChanged(slotKey, "disconnected", cleanMac, "")
                return@post
            }

            val conn = SlotConnection(
                slotKey = slotKey,
                mac = cleanMac,
                deviceName = device.name ?: ""
            )
            slots[slotKey] = conn
            onSlotStateChanged(slotKey, "connecting", cleanMac, conn.deviceName)

            val gattCallback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    mainHandler.post {
                        val active = slots[slotKey]
                        if (active == null || active.gatt !== gatt) {
                            try { gatt.close() } catch (_: Exception) {}
                            return@post
                        }
                        if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                            active.deviceName = gatt.device?.name ?: active.deviceName
                            mainHandler.postDelayed({
                                if (slots[slotKey]?.gatt === gatt) {
                                    try {
                                        gatt.discoverServices()
                                    } catch (_: Exception) {
                                        teardownSlotInternal(slotKey, notifyDisconnected = true)
                                    }
                                }
                            }, 180L)
                        } else {
                            teardownSlotInternal(slotKey, notifyDisconnected = true)
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    mainHandler.post {
                        val active = slots[slotKey] ?: return@post
                        if (active.gatt !== gatt || status != BluetoothGatt.GATT_SUCCESS) {
                            teardownSlotInternal(slotKey, notifyDisconnected = true)
                            return@post
                        }
                        val svc = gatt.getService(UUID_JBD_SERVICE)
                        val rx = svc?.getCharacteristic(UUID_JBD_RX_NOTIFY)
                        val tx = svc?.getCharacteristic(UUID_JBD_TX_WRITE)
                        if (svc == null || rx == null || tx == null) {
                            teardownSlotInternal(slotKey, notifyDisconnected = true)
                            return@post
                        }

                        active.rxChar = rx
                        active.txChar = tx

                        try {
                            gatt.setCharacteristicNotification(rx, true)
                            val cccd = rx.getDescriptor(UUID_CCCD)
                            if (cccd != null) {
                                val fallback = Runnable {
                                    markSlotReady(slotKey, gatt)
                                }
                                active.readyFallbackRunnable = fallback
                                mainHandler.postDelayed(fallback, 850L)

                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                                } else {
                                    @Suppress("DEPRECATION")
                                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                    @Suppress("DEPRECATION")
                                    gatt.writeDescriptor(cccd)
                                }
                            } else {
                                markSlotReady(slotKey, gatt)
                            }
                        } catch (_: Exception) {
                            markSlotReady(slotKey, gatt)
                        }
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    mainHandler.post {
                        if (descriptor.uuid == UUID_CCCD) {
                            markSlotReady(slotKey, gatt)
                        }
                    }
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    if (characteristic.uuid == UUID_JBD_RX_NOTIFY && value.isNotEmpty()) {
                        onSlotBytesReceived(slotKey, bytesToHex(value))
                    }
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        val bytes = characteristic.value ?: return
                        if (characteristic.uuid == UUID_JBD_RX_NOTIFY && bytes.isNotEmpty()) {
                            onSlotBytesReceived(slotKey, bytesToHex(bytes))
                        }
                    }
                }
            }

            conn.gatt = try {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (_: Exception) {
                teardownSlotInternal(slotKey, notifyDisconnected = true)
                null
            }
        }
    }

    private fun markSlotReady(slotKey: String, gatt: BluetoothGatt) {
        val active = slots[slotKey] ?: return
        if (active.gatt !== gatt || active.isReady) return
        active.readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        active.readyFallbackRunnable = null
        active.isReady = true
        onSlotStateChanged(slotKey, "connected", active.mac, active.deviceName)
    }

    fun disconnectSlot(slotKey: String) {
        mainHandler.post {
            teardownSlotInternal(slotKey, notifyDisconnected = true)
        }
    }

    fun disconnectAll() {
        mainHandler.post {
            stopScan()
            val keys = slots.keys.toList()
            for (k in keys) {
                teardownSlotInternal(k, notifyDisconnected = true)
            }
        }
    }

    private fun teardownSlotInternal(slotKey: String, notifyDisconnected: Boolean) {
        val removed = slots.remove(slotKey)
        removed?.readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        try { removed?.gatt?.disconnect() } catch (_: Exception) {}
        try { removed?.gatt?.close() } catch (_: Exception) {}
        if (notifyDisconnected) {
            onSlotStateChanged(slotKey, "disconnected", removed?.mac ?: "", removed?.deviceName ?: "")
        }
    }

    fun writeHex(slotKey: String, hexPayload: String, forceWithResponse: Boolean): Boolean {
        val payload = hexToBytes(hexPayload)
        if (payload.isEmpty()) return false

        if (Looper.myLooper() == Looper.getMainLooper()) {
            return performWriteOnMainThread(slotKey, payload, forceWithResponse)
        }

        val okRef = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                okRef.set(performWriteOnMainThread(slotKey, payload, forceWithResponse))
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        return okRef.get()
    }

    private fun performWriteOnMainThread(
        slotKey: String,
        payload: ByteArray,
        forceWithResponse: Boolean
    ): Boolean {
        val active = slots[slotKey] ?: return false
        val gatt = active.gatt ?: return false
        val tx = active.txChar ?: return false
        if (!active.isReady) return false

        val props = tx.properties
        val supportsNoResp = (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val supportsWithResp = (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0

        val writeType = when {
            forceWithResponse && supportsWithResp -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            supportsNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(tx, payload, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                tx.writeType = writeType
                @Suppress("DEPRECATION")
                tx.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(tx)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_ARRAY[v ushr 4]
            chars[i * 2 + 1] = HEX_ARRAY[v and 0x0F]
        }
        return String(chars)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        val len = clean.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
