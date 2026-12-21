package com.ironlog.scale.ble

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
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDateTime

enum class Phase { OFF, SCANNING, CONNECTING, CONNECTED }

data class ScaleState(
    val phase: Phase = Phase.OFF,
    val live: ScaleFrame? = null,
    val liveMac: String? = null,
    val lastRaw: String = "",
    val log: List<String> = emptyList(),
    val otherScales: Set<String> = emptySet(),
    val error: String? = null,
    /** When the paired scale was last heard from, in ms. 0 = not this session. */
    val lastSeenMs: Long = 0,
)

/** A finished weigh-in, straight from the scale, before body composition is worked out. */
data class ScaleResult(val mac: String, val family: Family, val timeMs: Long, val weightKg: Double, val impedance: Double, val scaleBody: ScaleBody?)

/** User details that connected (OKOK) scales need before they will measure body fat. */
data class ScaleUser(val roleId: Long, val male: Boolean, val age: Int, val heightCm: Int, val lastWeightKg: Double)

/**
 * Finds the scale, follows the weigh-in, and reports one [ScaleResult] per weigh-in.
 * Broadcast scales are read from their advertisements; OKOK and OKOK Cloud scales are connected to over GATT.
 */
@SuppressLint("MissingPermission")
class ScaleManager(
    private val context: Context,
    private val boundMac: () -> String?,
    private val onBind: (mac: String, family: Family) -> Unit,
    private val user: () -> ScaleUser?,
    private val onResult: (ScaleResult) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val _state = MutableStateFlow(ScaleState())
    val state: StateFlow<ScaleState> = _state.asStateFlow()

    private var scanning = false
    private var wanted = false
    private var gatt: BluetoothGatt? = null
    private var gattFamily: Family? = null
    private var gattProductId = 0L
    private val assembler = ScaleProtocol.V11Assembler()
    private val ops = ArrayDeque<(BluetoothGatt) -> Boolean>()

    // A weigh-in that is stable but may still get its impedance.
    private var pending: ScaleResult? = null
    private var pendingKey: String? = null
    private val doneKeys = LinkedHashMap<String, Long>()
    private val flush = Runnable { pending?.let { finish(it, pendingKey!!) } }

    private fun log(line: String) = _state.update {
        val t = java.time.LocalTime.now().withNano(0)
        it.copy(log = (listOf("$t  $line") + it.log).take(60))
    }

    fun start() {
        wanted = true
        val a = adapter
        if (a == null || !a.isEnabled) {
            _state.update { it.copy(phase = Phase.OFF, error = "Bluetooth is off.") }
            return
        }
        _state.update { it.copy(error = null) }
        if (gatt == null) startScan()
    }

    fun stop() {
        wanted = false
        stopScan()
        if (gatt != null) log("Disconnected from the scale")
        closeGatt()
        _state.update { it.copy(phase = Phase.OFF, live = null) }
    }

    /** After the paired scale changes: drop the old connection and the list of other scales, then listen again if we were. */
    fun restart() {
        val was = wanted
        stop()
        _state.update { it.copy(otherScales = emptySet(), lastSeenMs = 0) }
        if (was) start()
    }

    private fun startScan() {
        if (scanning) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { scanner.startScan(null, settings, scanCb) }
            .onSuccess {
                scanning = true
                _state.update { it.copy(phase = Phase.SCANNING) }
                log("Looking for the scale")
            }
            .onFailure { e -> _state.update { it.copy(error = "Could not start Bluetooth scan: ${e.message}") } }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val bytes = result.scanRecord?.bytes ?: return
            val frame = ScaleProtocol.parseAdvertisement(bytes) ?: return
            val mac = result.device.address
            val bound = boundMac()
            if (bound != null && !bound.equals(mac, ignoreCase = true)) {
                _state.update { it.copy(otherScales = it.otherScales + mac) }
                return
            }
            if (bound == null) {
                if (frame.weightKg <= 0) return
                onBind(mac, frame.family)
                log("Paired with scale $mac (${frame.family})")
            }
            val raw = ScaleProtocol.manufacturerPayloads(bytes).joinToString(" | ") { ScaleProtocol.hex(it) }
            if (raw != _state.value.lastRaw) log("Ad ${frame.family}: $raw")
            _state.update { it.copy(live = frame, liveMac = mac, lastRaw = raw, lastSeenMs = System.currentTimeMillis()) }

            if (!frame.family.needsConnection) {
                if (frame.stable && frame.weightKg > 0) {
                    val key = "$mac/${frame.seq}"
                    stableReading(ScaleResult(mac, frame.family, System.currentTimeMillis(), frame.weightKg, frame.impedance, null), key,
                        complete = frame.impedance > 0 || !frame.canMeasureFat)
                }
            } else if (frame.weightKg > 0 && gatt == null) {
                gattProductId = frame.productId
                connect(result.device, frame.family)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            _state.update { it.copy(error = "Bluetooth scan failed (code $errorCode). Turn Bluetooth off and on, then try again.") }
        }
    }

    /** A stable weight. Finish now if it is complete, or wait a few seconds for the impedance to follow. */
    private fun stableReading(r: ScaleResult, key: String, complete: Boolean) = main.post {
        val now = System.currentTimeMillis()
        doneKeys.entries.removeAll { now - it.value > 120_000 }
        if (doneKeys.containsKey(key)) return@post
        // The same weigh-in, now with more detail, replaces the one waiting.
        if (pending != null && pendingKey != key) finish(pending!!, pendingKey!!)
        val keep = pending?.takeIf { pendingKey == key }
        pending = if (keep != null) r.copy(timeMs = keep.timeMs) else r
        pendingKey = key
        main.removeCallbacks(flush)
        if (complete) finish(pending!!, key) else main.postDelayed(flush, 5000)
    }

    private fun finish(r: ScaleResult, key: String) {
        main.removeCallbacks(flush)
        pending = null
        pendingKey = null
        if (doneKeys.containsKey(key)) return
        doneKeys[key] = System.currentTimeMillis()
        log("Weigh-in: ${r.weightKg} kg, impedance ${r.impedance} Ω" + if (r.scaleBody != null) ", body values from scale" else "")
        onResult(r)
    }

    // ---------------------------------------------------------------- GATT

    private fun connect(device: BluetoothDevice, family: Family) {
        stopScan()
        gattFamily = family
        _state.update { it.copy(phase = Phase.CONNECTING) }
        log("Connecting to ${device.address}")
        gatt = device.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        main.removeCallbacksAndMessages(null)
        ops.clear()
        runCatching { gatt?.disconnect(); gatt?.close() }
        gatt = null
    }

    private fun next(g: BluetoothGatt) {
        while (ops.isNotEmpty()) {
            if (ops.removeFirst()(g)) return
        }
    }

    private fun subscribe(g: BluetoothGatt, service: java.util.UUID, ch: java.util.UUID): Boolean {
        val c = g.getService(service)?.getCharacteristic(ch) ?: return false
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(ScaleProtocol.CCCD) ?: return false
        val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else {
            @Suppress("DEPRECATION") run { d.value = value; g.writeDescriptor(d) }
        }
    }

    private fun write(g: BluetoothGatt, bytes: ByteArray): Boolean {
        val c = g.getService(ScaleProtocol.SERVICE_FFF0)?.getCharacteristic(ScaleProtocol.CHAR_WRITE_FFF2) ?: return false
        log("Sending profile: ${ScaleProtocol.hex(bytes)}")
        return if (Build.VERSION.SDK_INT >= 33)
            g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else {
            @Suppress("DEPRECATION") run { c.value = bytes; c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; g.writeCharacteristic(c) }
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    _state.update { it.copy(phase = Phase.CONNECTED) }
                    log("Connected")
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("Disconnected")
                    pending?.let { finish(it, pendingKey!!) }
                    closeGatt()
                    _state.update { it.copy(phase = Phase.OFF) }
                    if (wanted) main.postDelayed({ if (wanted && gatt == null) startScan() }, 1500)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt) return@post
                ops.clear()
                ops += { subscribe(it, ScaleProtocol.SERVICE_FFF0, ScaleProtocol.CHAR_NOTIFY_FFF1) }
                if (gattFamily == Family.OKOK_CLOUD) {
                    ops += { subscribe(it, ScaleProtocol.SERVICE_BODY_COMPOSITION, ScaleProtocol.CHAR_BODY_MEASUREMENT) }
                } else {
                    val u = user()
                    if (u != null) ops += {
                        write(it, if (gattFamily == Family.OKOK_V10)
                            ScaleProtocol.userInfoV10(u.roleId, u.male, u.age, u.heightCm, LocalDateTime.now())
                        else ScaleProtocol.userInfoV11(u.roleId, u.male, u.age, u.heightCm, u.lastWeightKg, System.currentTimeMillis() / 1000))
                    }
                }
                next(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post { if (g == gatt) next(g) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post { if (g == gatt) next(g) }
        }

        @Deprecated("Used below Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val v = c.value ?: return
            if (Build.VERSION.SDK_INT < 33) handle(g, c.uuid, v.copyOf())
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handle(g, c.uuid, value)
        }
    }

    private fun handle(g: BluetoothGatt, uuid: java.util.UUID, v: ByteArray) = main.post {
        if (g != gatt) return@post
        log("Data ${uuid.toString().substring(4, 8)}: ${ScaleProtocol.hex(v)}")
        val mac = g.device.address
        val frame = when (gattFamily) {
            Family.OKOK_CLOUD -> ScaleProtocol.parseCloudFrame(v, final = uuid != ScaleProtocol.CHAR_NOTIFY_FFF1, productId = gattProductId)
            else -> assembler.feed(v)
        } ?: return@post
        _state.update { it.copy(live = frame, liveMac = mac) }
        if (frame.stable && frame.weightKg > 0) {
            val t = frame.time?.toEpochMilli()?.takeIf { kotlin.math.abs(it - System.currentTimeMillis()) < 24 * 3600_000L }
                ?: System.currentTimeMillis()
            val key = "$mac/${frame.time ?: frame.weightKg}"
            stableReading(
                ScaleResult(mac, frame.family, t, frame.weightKg, frame.impedance, frame.scaleBody), key,
                complete = frame.impedance > 0 || frame.scaleBody != null || !frame.canMeasureFat,
            )
        }
    }
}
