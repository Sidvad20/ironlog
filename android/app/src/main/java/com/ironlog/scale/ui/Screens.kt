package com.ironlog.scale.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.HealthConnectClient
import com.ironlog.scale.ble.Phase
import com.ironlog.scale.ble.ScaleState
import com.ironlog.scale.body.Measurement
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Accent = Color(0xFFFF6B2C)

@Composable
fun IronTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent, onPrimary = Color.Black, background = Color.Black, surface = Color(0xFF111111),
            surfaceContainer = Color(0xFF161616), surfaceVariant = Color(0xFF1E1E1E),
        ),
        content = content,
    )
}

private fun fmt(v: Double, places: Int = 1) = "%.${places}f".format(Locale.US, v)
private val dayFmt = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a")
private fun whenText(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(dayFmt)

@Composable
private fun Section(title: String? = null, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun Muted(text: String) = Text(text, color = Color(0xFFAAAAAA), style = MaterialTheme.typography.bodyMedium)

// ------------------------------------------------------------------ Weigh

@Composable
fun WeighScreen(
    ui: UiState, scale: ScaleState, hasBle: Boolean,
    askBle: () -> Unit, enableBluetooth: () -> Unit, retry: () -> Unit, goSettings: () -> Unit,
    done: () -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
        Text("Weigh", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

        if (ui.heightCm == 0) Section("Set up your profile") {
            Muted("Body fat needs your height, birth year and sex. Weight works without them.")
            Button(onClick = goSettings) { Text("Open settings") }
        }

        Section {
            val live = scale.live
            val status = when {
                !hasBle -> "Bluetooth permission is needed to find the scale."
                scale.error != null -> scale.error
                scale.phase == Phase.CONNECTING -> "Connecting to the scale…"
                scale.phase == Phase.CONNECTED -> "Connected. Stay on the scale until it finishes."
                ui.boundMac == null -> "Step on the scale to pair it."
                scale.phase == Phase.SCANNING && live == null -> "Step on the scale."
                live != null && !live.stable -> "Measuring… stand still, barefoot for body fat."
                scale.phase == Phase.SCANNING -> "Ready for the next weigh-in."
                else -> "Bluetooth is paused."
            }
            Muted(status)
            Text(
                live?.takeIf { it.weightKg > 0 }?.let { fmt(it.weightKg, 2) + " kg" } ?: "– – kg",
                fontSize = 56.sp, fontWeight = FontWeight.Black, color = if (live?.stable == true) Accent else Color.White,
            )
            if (live != null && live.unit != com.ironlog.scale.ble.WeightUnit.KG) Muted("Scale shows ${live.shownOnScale}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hasBle) Button(onClick = askBle) { Text("Allow Bluetooth") }
                else if (scale.error?.contains("off") == true) Button(onClick = enableBluetooth) { Text("Turn on Bluetooth") }
                else if (scale.error != null) OutlinedButton(onClick = retry) { Text("Try again") }
            }
        }

        ui.latest?.let { m -> ResultCard(m, ui) }

        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Button(onClick = done, modifier = Modifier.fillMaxWidth()) { Text("Back to Iron Log") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultCard(m: Measurement, ui: UiState) {
    Section("Last weigh-in · ${whenText(m.timeMs)}") {
        Text(fmt(m.weightKg, 2) + " kg", fontSize = 34.sp, fontWeight = FontWeight.Black)
        val stats = statsOf(m)
        if (stats.isEmpty()) Muted("Weight only.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            stats.forEach { (label, value) ->
                Column(Modifier.width(92.dp)) {
                    Muted(label)
                    Text(value, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
            }
        }
        if (m.fatPct == null && m.impedance <= 0 && ui.heightCm > 0) Muted("No body fat this time: the scale did not measure impedance. Stand barefoot on the metal pads.")
        if (ui.hcMsg.isNotEmpty()) Muted(ui.hcMsg)
        Muted("Saved to Iron Log's Weight tab.")
    }
}

fun statsOf(m: Measurement): List<Pair<String, String>> = buildList {
    m.bmi?.let { add("BMI" to fmt(it)) }
    m.fatPct?.let { add("Body fat" to fmt(it) + " %") }
    m.fatKg?.let { add("Fat mass" to fmt(it) + " kg") }
    m.musclePct?.let { add("Muscle" to fmt(it) + " %") }
    m.waterPct?.let { add("Water" to fmt(it) + " %") }
    m.proteinPct?.let { add("Protein" to fmt(it) + " %") }
    m.boneKg?.let { add("Bone" to fmt(it) + " kg") }
    m.leanKg?.let { add("Lean mass" to fmt(it) + " kg") }
    m.visceral?.let { add("Visceral fat" to fmt(it)) }
    m.bmrKcal?.let { add("BMR" to fmt(it, 0) + " kcal") }
    m.bodyAge?.let { add("Body age" to "$it") }
    m.obesityPct?.let { add("Obesity" to fmt(it) + " %") }
}

// ------------------------------------------------------------------ Settings

@Composable
fun SettingsScreen(ui: UiState, scale: ScaleState, vm: MainViewModel, askHealth: () -> Unit, openHealthConnect: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
        Text("Scale settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

        var height by remember(ui.heightCm) { mutableStateOf(if (ui.heightCm > 0) ui.heightCm.toString() else "") }
        var year by remember(ui.birthYear) { mutableStateOf(if (ui.birthYear > 0) ui.birthYear.toString() else "") }
        var male by remember(ui.male) { mutableStateOf(ui.male) }
        var saved by remember { mutableStateOf(false) }
        Section("Your profile") {
            Muted("Used to work out body fat, muscle and the rest from the scale's impedance reading.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(height, { height = it; saved = false }, label = { Text("Height, cm") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                OutlinedTextField(year, { year = it; saved = false }, label = { Text("Birth year") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(male, { male = true; saved = false }, { Text("Male") })
                FilterChip(!male, { male = false; saved = false }, { Text("Female") })
            }
            val h = height.toIntOrNull()
            val y = year.toIntOrNull()
            val nowYear = java.time.Year.now().value
            val ok = h != null && h in 90..230 && y != null && y in (nowYear - 99)..(nowYear - 6)
            Button(enabled = ok, onClick = { vm.saveProfile(h!!, y!!, male); saved = true }) { Text(if (saved) "Saved" else "Save profile") }
        }

        Section("Scale") {
            if (ui.boundMac == null) Muted("No scale paired yet. Step on your scale with this screen open and the app pairs with it.")
            else {
                Muted("Paired with ${ui.boundMac}.")
                OutlinedButton(onClick = vm::forgetScale) { Text("Forget this scale") }
            }
            if (scale.otherScales.isNotEmpty()) Muted("Ignoring ${scale.otherScales.size} other scale(s) nearby.")
        }

        Section("Health Connect") {
            when (ui.hcStatus) {
                HealthConnectClient.SDK_AVAILABLE -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Save weigh-ins to Health Connect")
                            Muted("Weight, body fat, lean mass, bone mass, body water and BMR.")
                        }
                        Switch(ui.saveToHc, vm::setSaveToHc)
                    }
                    if (!ui.hcGranted) Button(onClick = askHealth) { Text("Allow Health Connect access") }
                    else Muted("Access allowed.")
                    if (ui.hcQueue > 0) Muted("${ui.hcQueue} weigh-in(s) waiting to be saved.")
                    if (ui.hcMsg.isNotEmpty()) Muted(ui.hcMsg)
                }
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> {
                    Muted("Health Connect needs an update before this app can use it.")
                    Button(onClick = openHealthConnect) { Text("Update Health Connect") }
                }
                else -> Muted("Health Connect is not available on this phone. It is built into Android 14 and later, and is an app from the Play Store on Android 9 to 13.")
            }
        }

        var showLog by remember { mutableStateOf(false) }
        Section("Bluetooth details") {
            Muted("For troubleshooting a scale that does not show up or reads wrong.")
            TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide" else "Show") }
            if (showLog) {
                if (scale.lastRaw.isNotEmpty()) Text("Last ad: ${scale.lastRaw}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                HorizontalDivider()
                scale.log.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
