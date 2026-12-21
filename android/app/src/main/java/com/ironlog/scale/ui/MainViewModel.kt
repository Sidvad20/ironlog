package com.ironlog.scale.ui

import android.app.Application
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ironlog.scale.ble.ScaleManager
import com.ironlog.scale.ble.ScaleResult
import com.ironlog.scale.ble.ScaleUser
import com.ironlog.scale.body.BodyComposition
import com.ironlog.scale.body.Measurement
import com.ironlog.scale.data.Store
import com.ironlog.scale.drive.IronLog
import com.ironlog.scale.health.HealthWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class UiState(
    val history: List<Measurement> = emptyList(),
    val latest: Measurement? = null,
    val heightCm: Int = 0,
    val birthYear: Int = 0,
    val male: Boolean = true,
    val boundMac: String? = null,
    val hcStatus: Int = HealthConnectClient.SDK_UNAVAILABLE,
    val hcGranted: Boolean = false,
    val saveToHc: Boolean = true,
    val hcMsg: String = "",
    val hcQueue: Int = 0,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val store = Store(app)
    val health = HealthWriter(app)
    private val syncLock = Mutex()

    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()

    val scale = ScaleManager(
        context = app,
        boundMac = { store.boundMac },
        onBind = { mac, fam -> store.boundMac = mac; store.boundFamily = fam.name; refresh() },
        user = {
            store.profile?.let { p ->
                ScaleUser(store.roleId, p.male, p.age, p.heightCm, store.history().lastOrNull()?.weightKg ?: 70.0)
            }
        },
        onResult = ::onScaleResult,
    )

    init {
        refresh()
        viewModelScope.launch { refreshHealth() }
    }

    fun refresh() {
        val h = store.history()
        _ui.update {
            it.copy(
                history = h, latest = it.latest ?: h.lastOrNull(),
                heightCm = store.heightCm, birthYear = store.birthYear, male = store.male,
                boundMac = store.boundMac, saveToHc = store.saveToHealthConnect,
                hcQueue = store.queue(HC).size,
            )
        }
    }

    suspend fun refreshHealth() {
        val status = health.status()
        val granted = status == HealthConnectClient.SDK_AVAILABLE && runCatching { health.hasAll() }.getOrDefault(false)
        _ui.update { it.copy(hcStatus = status, hcGranted = granted) }
    }

    fun saveProfile(heightCm: Int, birthYear: Int, male: Boolean) {
        store.saveProfile(heightCm, birthYear, male)
        refresh()
    }

    fun forgetScale() {
        store.boundMac = null
        store.boundFamily = null
        scale.restart()
        refresh()
    }

    /** Pair with another scale that was seen nearby. */
    fun useScale(mac: String) {
        store.boundMac = mac
        store.boundFamily = null
        scale.restart()
        refresh()
    }

    fun setSaveToHc(on: Boolean) {
        store.saveToHealthConnect = on
        refresh()
    }

    private fun onScaleResult(r: ScaleResult) {
        val m = BodyComposition.measure(r.timeMs, r.weightKg, r.impedance, store.profile, r.scaleBody)
        store.add(m)
        store.enqueue(HC, m.timeMs)
        // Iron Log picks this up when you go back to it, and its own sync takes it to your other devices.
        store.pushWeb(IronLog.entry(m))
        _ui.update { it.copy(latest = m) }
        refresh()
        syncAll()
    }

    fun syncAll() = viewModelScope.launch {
        syncLock.withLock {
            pushHealth()
            refresh()
        }
    }

    private suspend fun pushHealth() {
        if (!store.saveToHealthConnect) return
        val queued = store.queue(HC)
        if (queued.isEmpty()) return
        refreshHealth()
        if (!health.available) {
            _ui.update { it.copy(hcMsg = "Health Connect is not available on this phone.") }
            return
        }
        if (!ui.value.hcGranted && runCatching { health.granted().isEmpty() }.getOrDefault(true)) {
            _ui.update { it.copy(hcMsg = "Allow Health Connect access in Settings to save weigh-ins there.") }
            return
        }
        val items = store.history().filter { it.timeMs in queued }
        var n = 0
        try {
            for (m in items) {
                n += health.write(m)
                store.dequeue(HC, listOf(m.timeMs))
            }
            store.dequeue(HC, queued.filter { t -> items.none { it.timeMs == t } })
            _ui.update { it.copy(hcMsg = "Saved to Health Connect at ${now()}.") }
        } catch (e: Exception) {
            _ui.update { it.copy(hcMsg = "Health Connect did not accept the weigh-in: ${e.message}") }
        }
    }

    override fun onCleared() {
        scale.stop()
    }

    private fun now() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM, h:mm a"))

    companion object {
        const val HC = "hcQueue"
    }
}
