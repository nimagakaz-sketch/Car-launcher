package com.nimaga.carlauncher

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ObdManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var connected = false
    @Volatile
    private var rpm = 0
    @Volatile
    private var coolant = 0
    @Volatile
    private var speed = 0
    @Volatile
    private var voltage = "--"
    @Volatile
    private var deviceName = ""

    var onUpdate: ((String) -> Unit)? = null

    private fun getAdapter(): BluetoothAdapter? {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun getPairedDevicesJson(): String {
        val array = JSONArray()
        if (!hasBluetoothPermission()) return array.toString()
        val adapter = getAdapter() ?: return array.toString()
        return try {
            val bonded = adapter.bondedDevices.orEmpty()
                .sortedBy { (it.name ?: it.address).lowercase(Locale.getDefault()) }
            for (device in bonded) {
                val obj = JSONObject()
                obj.put("name", device.name ?: "Bluetooth Device")
                obj.put("mac", device.address)
                array.put(obj)
            }
            array.toString()
        } catch (_: SecurityException) {
            array.toString()
        }
    }

    fun startAutoConnect() {
        if (!hasBluetoothPermission()) return
        val savedMac = prefs.getString(KEY_SAVED_MAC, null)
        startWorker(savedMac)
    }

    fun connect(macAddress: String?) {
        if (!macAddress.isNullOrBlank()) {
            prefs.edit().putString(KEY_SAVED_MAC, macAddress.trim()).apply()
        }
        stopWorker()
        startWorker(macAddress?.trim())
    }

    fun disconnect() {
        stopWorker()
        connected = false
        emitStatus()
    }

    fun destroy() {
        stopWorker()
        onUpdate = null
    }

    fun isConnected(): Boolean = connected

    fun getStatusJson(): String {
        return JSONObject().apply {
            put("connected", connected)
            put("rpm", rpm)
            put("coolant", coolant)
            put("speed", speed)
            put("voltage", voltage)
            put("deviceName", deviceName)
        }.toString()
    }

    private fun startWorker(targetMac: String?) {
        if (running.get()) return
        if (!hasBluetoothPermission()) return
        running.set(true)
        workerThread = Thread({
            runLoop(targetMac)
        }, "TS7-OBD-Worker").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopWorker() {
        running.set(false)
        closeSocketQuietly()
        workerThread?.interrupt()
        workerThread = null
    }

    @SuppressLint("MissingPermission")
    private fun findTargetDevice(adapter: BluetoothAdapter, preferredMac: String?): BluetoothDevice? {
        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            return null
        }

        if (!preferredMac.isNullOrBlank()) {
            bonded.firstOrNull { it.address.equals(preferredMac, ignoreCase = true) }?.let {
                return it
            }
        }

        val keywords = listOf("obd", "elm", "vlink", "car", "scan")
        return bonded.firstOrNull { device ->
            val name = (device.name ?: "").lowercase(Locale.getDefault())
            keywords.any { kw -> name.contains(kw) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runLoop(preferredMac: String?) {
        while (running.get()) {
            val adapter = getAdapter()
            if (adapter == null || !adapter.isEnabled || !hasBluetoothPermission()) {
                markDisconnected()
                sleepQuietly(RECONNECT_DELAY_MS)
                continue
            }

            val device = findTargetDevice(adapter, preferredMac)
            if (device == null) {
                markDisconnected()
                sleepQuietly(RECONNECT_DELAY_MS)
                continue
            }

            var socket: BluetoothSocket? = null
            try {
                deviceName = device.name ?: device.address
                try {
                    adapter.cancelDiscovery()
                } catch (_: SecurityException) {
                }

                socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                activeSocket = socket
                socket.connect()

                val input = socket.inputStream
                val output = socket.outputStream

                initElm327(input, output)
                connected = true
                emitStatus()

                while (running.get() && socket.isConnected) {
                    val rpmResp = sendCommand(input, output, "010C")
                    parseRpm(rpmResp)?.let { rpm = it }

                    val coolantResp = sendCommand(input, output, "0105")
                    parseCoolant(coolantResp)?.let { coolant = it }

                    val speedResp = sendCommand(input, output, "010D")
                    parseSpeed(speedResp)?.let { speed = it }

                    val voltResp = sendCommand(input, output, "ATRV")
                    parseVoltage(voltResp)?.let { voltage = it }

                    emitStatus()
                    sleepQuietly(POLL_INTERVAL_MS)
                }
            } catch (_: IOException) {
                markDisconnected()
            } catch (_: SecurityException) {
                markDisconnected()
                break
            } catch (_: Exception) {
                markDisconnected()
            } finally {
                closeSocketQuietly(socket)
                activeSocket = null
            }

            if (running.get()) {
                sleepQuietly(RECONNECT_DELAY_MS)
            }
        }
    }

    private fun initElm327(input: InputStream, output: OutputStream) {
        val initCmds = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")
        for (cmd in initCmds) {
            sendCommand(input, output, cmd)
            sleepQuietly(150)
        }
    }

    @Throws(IOException::class)
    private fun sendCommand(input: InputStream, output: OutputStream, cmd: String): String {
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        return readUntilPrompt(input)
    }

    @Throws(IOException::class)
    private fun readUntilPrompt(input: InputStream): String {
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS
        while (running.get() && System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val b = input.read()
                if (b == -1) throw IOException("Stream closed")
                val c = b.toChar()
                if (c == '>') break
                sb.append(c)
            } else {
                sleepQuietly(20)
            }
        }
        return sb.toString().trim()
    }

    private fun extractHexBytes(raw: String, expectedPrefix: String): List<Int>? {
        val cleaned = raw.replace(Regex("[^0-9A-Fa-f]"), "").uppercase(Locale.US)
        val idx = cleaned.indexOf(expectedPrefix)
        if (idx == -1) return null
        val payload = cleaned.substring(idx + expectedPrefix.length)
        val bytes = mutableListOf<Int>()
        var i = 0
        while (i + 1 < payload.length) {
            val byteVal = payload.substring(i, i + 2).toIntOrNull(16) ?: break
            bytes.add(byteVal)
            i += 2
        }
        return bytes
    }

    private fun parseRpm(raw: String): Int? {
        val bytes = extractHexBytes(raw, "410C") ?: return null
        if (bytes.size < 2) return null
        return ((bytes[0] * 256) + bytes[1]) / 4
    }

    private fun parseCoolant(raw: String): Int? {
        val bytes = extractHexBytes(raw, "4105") ?: return null
        if (bytes.isEmpty()) return null
        return bytes[0] - 40
    }

    private fun parseSpeed(raw: String): Int? {
        val bytes = extractHexBytes(raw, "410D") ?: return null
        if (bytes.isEmpty()) return null
        return bytes[0]
    }

    private fun parseVoltage(raw: String): String? {
        val match = Regex("(\\d+\\.\\d+)").find(raw) ?: return null
        return "${match.groupValues[1]} V"
    }

    private fun markDisconnected() {
        val wasConnected = connected
        connected = false
        if (wasConnected) {
            emitStatus()
        }
    }

    private fun emitStatus() {
        onUpdate?.invoke(getStatusJson())
    }

    private fun closeSocketQuietly(socket: BluetoothSocket? = activeSocket) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val PREFS_NAME = "ts7_launcher_prefs"
        private const val KEY_SAVED_MAC = "obd_mac"
        private const val POLL_INTERVAL_MS = 1200L
        private const val RECONNECT_DELAY_MS = 4000L
        private const val COMMAND_TIMEOUT_MS = 2000L
    }
}
