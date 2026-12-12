package com.libresensor.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.libresensor.app.data.SensorConfig
import com.libresensor.app.protocol.Gen2Crypto
import com.libresensor.app.protocol.Gen2Parser
import com.libresensor.app.protocol.Gen2Session
import com.libresensor.app.protocol.Reading
import com.libresensor.app.util.toHex
import java.util.UUID

/**
 * Direct BLE transport for a Libre 2+ Gen2 sensor.
 *
 * Flow:
 *   connect -> discover FDE3 -> enable F001 notifications -> write 0x20
 *   -> receive 14-byte challenge -> write 19-byte Gen2 auth request
 *   -> receive 7+18 byte auth response -> enable F002 notifications
 *   -> receive 46-byte encrypted frames -> decrypt -> parse.
 */
class LibreBleClient(
    private val context: Context,
    private val config: SensorConfig,
    private val callback: Callback
) {

    interface Callback {
        fun onStatus(message: String)
        fun onReadings(readings: List<Reading>)
        fun onDisconnected(reason: String)
    }

    private enum class State {
        IDLE, CONNECTING, CONNECTED, WAIT_CHALLENGE, WAIT_AUTH_RESPONSE, AUTHENTICATED, STREAMING
    }

    private enum class PendingDescriptor { LOGIN, DATA }
    private enum class PendingWrite { CHALLENGE, AUTH }

    private val serviceUuid = UUID.fromString("0000fde3-0000-1000-8000-00805f9b34fb")
    private val loginUuid = UUID.fromString("0000f001-0000-1000-8000-00805f9b34fb")
    private val dataUuid = UUID.fromString("0000f002-0000-1000-8000-00805f9b34fb")
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val bluetoothManager =
        context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var gatt: BluetoothGatt? = null
    private var state = State.IDLE
    private var session: Gen2Session? = null
    private var loginChar: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var pendingDescriptor: PendingDescriptor? = null
    private var pendingWrite: PendingWrite? = null
    private var authPart1: ByteArray? = null
    private var authPart2: ByteArray? = null
    private val packet = ByteArray(46)
    private var pack1 = false
    private var pack2 = false
    private var framesLogged = 0

    private val handler = Handler(Looper.getMainLooper())
    private val SCAN_TIMEOUT_MS = 65_000L
    private var scanner: BluetoothLeScanner? = null
    @Volatile
    private var scanning = false

    @Volatile
    private var connecting = false
    private var scanSeenCount = 0

    @SuppressLint("MissingPermission")
    fun connect() {
        if (connecting || scanning) return

        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            callback.onStatus("Bluetooth is off")
            callback.onDisconnected("Bluetooth is off")
            return
        }

        val targetAddress = preferredFallbackAddress(config.address)
        if (targetAddress.isNotBlank()) {
            fallbackConnect(adapter)
            return
        }

        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            callback.onStatus("BLE scanner unavailable; using stored address")
            fallbackConnect(adapter)
            return
        }

        scanner = leScanner
        scanning = true
        connecting = false
        scanSeenCount = 0
        state = State.CONNECTING
        callback.onStatus("Scanning for Libre 2+ advertisement")
        try {
            leScanner.startScan(
                null,
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build(),
                scanCallback
            )
            handler.removeCallbacks(scanTimeout)
            handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
        } catch (e: Exception) {
            callback.onStatus("Scan failed: ${e.message ?: e.javaClass.simpleName}")
            stopScan()
            fallbackConnect(adapter)
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        stopScan()
        connecting = false
        state = State.IDLE
        val current = gatt
        gatt = null
        try {
            current?.disconnect()
            current?.close()
        } catch (_: Exception) {
        }
    }

    private fun preferredFallbackAddress(address: String): String {
        val parts = address.split(":")
        if (parts.size != 6) return address
        val first = parts.first().toIntOrNull(16) ?: return address
        val last = parts.last().toIntOrNull(16) ?: return address
        // BLE static random addresses have top two MSB bits = 11 (0xC0..0xFF).
        // If a previously saved address is byte-reversed, flip it.
        return if ((first and 0xC0) != 0xC0 && (last and 0xC0) == 0xC0) {
            reverseAddress(address)
        } else {
            address
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackConnect(adapter: android.bluetooth.BluetoothAdapter) {
        if (connecting) return
        val targetAddress = preferredFallbackAddress(config.address)
        val device = try {
            adapter.getRemoteDevice(targetAddress)
        } catch (e: IllegalArgumentException) {
            callback.onStatus("Invalid BLE address $targetAddress")
            callback.onDisconnected("Invalid BLE address")
            return
        } catch (e: SecurityException) {
            callback.onStatus("Bluetooth permission missing")
            callback.onDisconnected("Bluetooth permission missing")
            return
        }
        connecting = true
        connectToDevice(device)
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        state = State.CONNECTING
        val name = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        callback.onStatus(
            "Connecting to ${device.address}${if (name != null) " ($name)" else ""}"
        )
        gatt = try {
            device.connectGatt(
                context.applicationContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: SecurityException) {
            connecting = false
            state = State.IDLE
            callback.onStatus("Bluetooth permission missing")
            callback.onDisconnected("Bluetooth permission missing")
            return
        }
        if (gatt == null) {
            connecting = false
            state = State.IDLE
            callback.onStatus("connectGatt returned null")
            callback.onDisconnected("connectGatt returned null")
        }
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        val active = scanner
        scanner = null
        if (scanning) {
            scanning = false
            try {
                active?.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }
    }

    private fun reverseAddress(address: String): String =
        address.split(":").reversed().joinToString(":")

    private val scanTimeout = Runnable {
        if (connecting) return@Runnable
        stopScan()
        val adapter = bluetoothManager.adapter
        if (adapter != null && adapter.isEnabled) {
            callback.onStatus(
                "No sensor advertisement after seeing $scanSeenCount BLE devices; " +
                        "the sensor may still be warming up (up to 60 min). Trying stored address."
            )
            fallbackConnect(adapter)
        } else {
            callback.onStatus("Bluetooth is off")
            callback.onDisconnected("Bluetooth is off")
        }
    }

    private val scanCallback = object : ScanCallback() {

        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (connecting) return
            val record = result.scanRecord
            val uuids = record?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
            val name = try {
                result.device.name
            } catch (_: SecurityException) {
                null
            } ?: record?.deviceName
            val address = result.device.address
            val matchesService = uuids.any {
                it.equals(serviceUuid.toString(), ignoreCase = true)
            }
            val matchesAddress = address.equals(config.address, ignoreCase = true) ||
                    address.equals(reverseAddress(config.address), ignoreCase = true)
            val matchesName = name?.uppercase()?.startsWith("ABBOTT") == true

            scanSeenCount++

            if (matchesService || matchesAddress || matchesName) {
                callback.onStatus(
                    "Found sensor advertisement: $address ${name ?: "unnamed"} " +
                            "RSSI ${result.rssi} uuids=$uuids"
                )
                connecting = true
                stopScan()
                connectToDevice(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            callback.onStatus("Scan failed: $errorCode")
            stopScan()
            val adapter = bluetoothManager.adapter
            if (adapter != null && adapter.isEnabled) {
                fallbackConnect(adapter)
            } else {
                callback.onStatus("Bluetooth is off")
                callback.onDisconnected("Bluetooth is off")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@LibreBleClient.gatt) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connecting = false
                    stopScan()
                    state = State.CONNECTED
                    callback.onStatus("Connected; discovering services")
                    if (!gatt.discoverServices()) {
                        fail("discoverServices failed")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    connecting = false
                    stopScan()
                    state = State.IDLE
                    this@LibreBleClient.gatt = null
                    try {
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    callback.onDisconnected("GATT disconnected (status $status)")
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@LibreBleClient.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("service discovery failed (status $status)")
                return
            }
            val service = gatt.getService(serviceUuid)
            if (service == null) {
                fail("FDE3 service not found")
                return
            }
            val login = service.getCharacteristic(loginUuid)
            val data = service.getCharacteristic(dataUuid)
            if (login == null || data == null) {
                fail("F001/F002 characteristics not found")
                return
            }
            loginChar = login
            dataChar = data
            callback.onStatus("Enabling F001 notifications")
            enableNotifications(login, PendingDescriptor.LOGIN)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (gatt !== this@LibreBleClient.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("descriptor write failed (status $status)")
                return
            }
            when (pendingDescriptor) {
                PendingDescriptor.LOGIN -> {
                    pendingDescriptor = null
                    state = State.WAIT_CHALLENGE
                    callback.onStatus("F001 notifications enabled; requesting challenge")
                    val login = loginChar ?: run {
                        fail("F001 missing")
                        return
                    }
                    pendingWrite = PendingWrite.CHALLENGE
                    writeCharacteristic(login, byteArrayOf(0x20))
                }

                PendingDescriptor.DATA -> {
                    pendingDescriptor = null
                    state = State.STREAMING
                    callback.onStatus("Authenticated; streaming")
                }

                null -> Unit
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== this@LibreBleClient.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("characteristic write failed (status $status)")
                return
            }
            // State was already advanced before the write. Do not downgrade it
            // if the notification arrived before this write callback.
            when (pendingWrite) {
                PendingWrite.CHALLENGE, PendingWrite.AUTH -> pendingWrite = null
                null -> Unit
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== this@LibreBleClient.gatt) return
            handleCharacteristicChanged(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (gatt !== this@LibreBleClient.gatt) return
            val value = characteristic.value ?: return
            handleCharacteristicChanged(characteristic, value)
        }
    }

    @Synchronized
    private fun handleCharacteristicChanged(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        when (characteristic.uuid) {
            loginUuid -> handleLoginNotification(value)
            dataUuid -> handleDataNotification(value)
            else -> callback.onStatus("Unexpected notification from ${characteristic.uuid}")
        }
    }

    @Synchronized
    private fun handleLoginNotification(value: ByteArray) {
        when (state) {
            State.WAIT_CHALLENGE -> {
                if (value.size != 14) {
                    fail("expected 14-byte challenge, got ${value.size}")
                    return
                }
                val newSession = Gen2Session(config.uid, config.rootSlot)
                val request = newSession.buildBleAuthRequest(
                    0x1F,
                    config.provisioning,
                    value,
                    Gen2Session.random7()
                )
                if (request == null) {
                    fail("could not build BLE auth request")
                    return
                }
                session = newSession
                authPart1 = null
                authPart2 = null
                state = State.WAIT_AUTH_RESPONSE
                pendingWrite = PendingWrite.AUTH
                callback.onStatus("Challenge received; authenticating")
                val login = loginChar ?: run {
                    fail("F001 missing")
                    return
                }
                writeCharacteristic(login, request)
            }

            State.WAIT_AUTH_RESPONSE -> {
                when (value.size) {
                    7 -> authPart1 = value
                    18 -> authPart2 = value
                    else -> {
                        callback.onStatus("Unexpected auth response length ${value.size}")
                        return
                    }
                }
                val first = authPart1
                val second = authPart2
                if (first == null || second == null) return

                val response = ByteArray(25)
                first.copyInto(response, 0)
                second.copyInto(response, 7)
                val activeSession = session
                if (activeSession == null || !activeSession.acceptAuthResponse(Gen2Crypto.BLE, response)) {
                    fail("BLE authentication failed")
                    return
                }
                authPart1 = null
                authPart2 = null
                state = State.AUTHENTICATED
                val data = dataChar ?: run {
                    fail("F002 missing")
                    return
                }
                callback.onStatus("BLE authentication succeeded; enabling F002")
                enableNotifications(data, PendingDescriptor.DATA)
            }

            else -> callback.onStatus("F001 notification in state $state")
        }
    }

    @Synchronized
    private fun handleDataNotification(value: ByteArray) {
        if (state != State.STREAMING) {
            callback.onStatus("F002 notification in state $state")
            return
        }
        when (value.size) {
            20 -> {
                value.copyInto(packet, 0)
                pack1 = true
                pack2 = false
            }

            18 -> {
                if (pack1) {
                    value.copyInto(packet, 20)
                    pack2 = true
                }
            }

            8 -> {
                if (pack1 && pack2) {
                    value.copyInto(packet, 38)
                    pack1 = false
                    pack2 = false
                    processFrame(packet.copyOf())
                }
            }

            else -> callback.onStatus("Unexpected F002 packet length ${value.size}")
        }
    }

    private fun processFrame(frame: ByteArray) {
        val activeSession = session ?: run {
            callback.onStatus("No active Gen2 session")
            return
        }
        val decrypted = activeSession.decryptBleFrame(frame) ?: run {
            callback.onStatus("Frame decryption failed")
            return
        }
        if (decrypted.size < 46) {
            callback.onStatus("Decrypted frame too short (${decrypted.size})")
            return
        }
        val storedCrc = (decrypted[44].toInt() and 0xFF) or
                ((decrypted[45].toInt() and 0xFF) shl 8)
        val computedCrc = Gen2Crypto.crc16(decrypted.copyOfRange(2, 44))
        if (storedCrc != computedCrc) {
            callback.onStatus(
                "Frame CRC mismatch (stored=$storedCrc, computed=$computedCrc)"
            )
            return
        }
        if (framesLogged < 3) {
            callback.onStatus("Frame: ${decrypted.toHex()}")
            framesLogged++
        }
        // The parser works on the 44-byte plain payload (sequence and CRC
        // stripped), matching the documented Gen2 BLE layout.
        val plainPayload = decrypted.copyOfRange(2, 46)
        val readings = Gen2Parser.parse(plainPayload, System.currentTimeMillis(), config.uidHex)
        if (readings.isEmpty()) {
            callback.onStatus("Frame contained no readings")
            return
        }
        callback.onReadings(readings)
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(
        characteristic: BluetoothGattCharacteristic,
        tag: PendingDescriptor
    ) {
        val currentGatt = gatt ?: return
        if (!currentGatt.setCharacteristicNotification(characteristic, true)) {
            fail("setCharacteristicNotification failed")
            return
        }
        val descriptor = characteristic.getDescriptor(cccdUuid)
        if (descriptor == null) {
            fail("CCCD descriptor missing")
            return
        }
        pendingDescriptor = tag
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = currentGatt.writeDescriptor(
                descriptor,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
            if (result != BluetoothGatt.GATT_SUCCESS) {
                fail("writeDescriptor failed ($result)")
            }
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            if (!currentGatt.writeDescriptor(descriptor)) {
                fail("writeDescriptor failed")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        val currentGatt = gatt ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = currentGatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            if (result != BluetoothGatt.GATT_SUCCESS) {
                fail("writeCharacteristic failed ($result)")
            }
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            if (!currentGatt.writeCharacteristic(characteristic)) {
                fail("writeCharacteristic failed")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun fail(reason: String) {
        stopScan()
        connecting = false
        state = State.IDLE
        callback.onStatus("Error: $reason")
        val current = gatt
        gatt = null
        try {
            current?.disconnect()
            current?.close()
        } catch (_: Exception) {
        }
        callback.onDisconnected(reason)
    }
}
