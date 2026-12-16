package com.autovoice.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.autovoice.business.climate.ClimateState
import com.autovoice.business.vehicle.toDigitsString
import com.autovoice.app.ui.ClimateAction.*

@Composable
internal fun ClimatePanel(state: ClimateState, send: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    fun dispatch(action: ClimateAction) = send(ClimateCommandEncoder.encode(action))

    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("模拟空调", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "展开控制") }
                Switch(checked = state.power, onCheckedChange = { dispatch(Toggle("power", state.power)) })
            }
            Text(listOf("mode", "fan", "circulation", "airflow").joinToString(" · ") { state.describe(it) },
                style = MaterialTheme.typography.bodyMedium)
            if (expanded) {
                Stepper("主驾", state.driver.toDigitsString() + " °C", state.driver > 16, state.driver < 32) {
                    dispatch(DriverTemperature(it, state.sync))
                }
                Stepper("副驾", state.passenger.toDigitsString() + " °C", state.passenger > 16, state.passenger < 32) {
                    dispatch(PassengerTemperature(it))
                }
                Stepper("风量", "${state.fan} 档", state.fan > 1, state.fan < 7) { dispatch(Fan(it)) }
                Options {
                    FilterChip(state.sync, { dispatch(Toggle("sync", state.sync)) }, { Text("双区同步") })
                    FilterChip(state.frontDefrost, { dispatch(Toggle("front_defrost", state.frontDefrost)) }, { Text("前挡除雾") })
                    FilterChip(state.rearDefrost, { dispatch(Toggle("rear_defrost", state.rearDefrost)) }, { Text("后挡除雾") })
                }
                Options {
                    ClimateState.modes.forEach { (key, label) ->
                        FilterChip(state.mode == key, { dispatch(Option("mode", key)) }, { Text(label) })
                    }
                }
                Options {
                    mapOf("inside" to "内循环", "outside" to "外循环").forEach { (key, label) ->
                        FilterChip(state.circulation == key, { dispatch(Option("circulation", key)) }, { Text(label) })
                    }
                }
                Options {
                    val directions = state.airflow.split("_")
                    mapOf("face" to "吹脸", "feet" to "吹脚", "glass" to "吹窗").forEach { (key, label) ->
                        val selected = key in directions
                        FilterChip(selected, {
                            dispatch(Airflow(directions, key))
                        }, { Text(label) }, enabled = !selected || directions.size > 1)
                    }
                }
            }
            if (state.lastCommand.isNotBlank()) {
                HorizontalDivider()
                Text(state.lastCommand, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(state.feedback, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun Options(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content)
}

@Composable
private fun Stepper(label: String, value: String, less: Boolean, more: Boolean, change: (Int) -> Unit) {
    Row(Modifier.semantics { isTraversalGroup = true }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        FilledTonalButton({ change(-1) }, enabled = less) { Text("−") }
        Text(value, Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.titleMedium)
        FilledTonalButton({ change(1) }, enabled = more) { Text("+") }
    }
}
