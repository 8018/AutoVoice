package com.autovoice.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.autovoice.business.climate.ClimateAction
import com.autovoice.business.climate.ClimateAction.*
import com.autovoice.business.climate.ClimateCommandEncoder
import com.autovoice.business.climate.ClimateState
import com.autovoice.business.vehicle.toDigitsString

@Composable
internal fun ClimatePanel(state: ClimateState, send: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    fun dispatch(action: ClimateAction) = send(ClimateCommandEncoder.encode(action))

    CockpitCard(
        borderColor = if (state.power) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (state.power) AutoVoiceColors.StatusActive
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    ),
            )
            Text(
                text = "模拟空调",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(if (expanded) "收起" else "展开控制")
            }
            Switch(checked = state.power, onCheckedChange = { dispatch(Toggle("power", state.power)) })
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = listOf("mode", "fan", "circulation", "airflow").joinToString(" · ") { state.describe(it) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Stepper("主驾", state.driver.toDigitsString() + " °C", state.driver > 16, state.driver < 32) {
                    dispatch(DriverTemperature(it, state.sync))
                }
                Stepper("副驾", state.passenger.toDigitsString() + " °C", state.passenger > 16, state.passenger < 32) {
                    dispatch(PassengerTemperature(it))
                }
                Stepper("风量", "${state.fan} 档", state.fan > 1, state.fan < 7) { dispatch(Fan(it)) }
            }
            Options {
                FilterChip(state.sync, { dispatch(Toggle("sync", state.sync)) }, { Text("双区同步") }, shape = CircleShape)
                FilterChip(state.frontDefrost, { dispatch(Toggle("front_defrost", state.frontDefrost)) }, { Text("前挡除雾") }, shape = CircleShape)
                FilterChip(state.rearDefrost, { dispatch(Toggle("rear_defrost", state.rearDefrost)) }, { Text("后挡除雾") }, shape = CircleShape)
            }
            Options {
                ClimateState.modes.forEach { (key, label) ->
                    FilterChip(state.mode == key, { dispatch(Option("mode", key)) }, { Text(label) }, shape = CircleShape)
                }
            }
            Options {
                mapOf("inside" to "内循环", "outside" to "外循环").forEach { (key, label) ->
                    FilterChip(state.circulation == key, { dispatch(Option("circulation", key)) }, { Text(label) }, shape = CircleShape)
                }
            }
            Options {
                val directions = state.airflow.split("_")
                mapOf("face" to "吹脸", "feet" to "吹脚", "glass" to "吹窗").forEach { (key, label) ->
                    val selected = key in directions
                    FilterChip(
                        selected = selected,
                        onClick = { dispatch(Airflow(directions, key)) },
                        label = { Text(label) },
                        enabled = !selected || directions.size > 1,
                        shape = CircleShape,
                    )
                }
            }
        }
        if (state.lastCommand.isNotBlank()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = state.lastCommand,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = state.feedback,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun Options(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun Stepper(label: String, value: String, less: Boolean, more: Boolean, change: (Int) -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .semantics { isTraversalGroup = true },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            FilledTonalButton(
                onClick = { change(-1) },
                enabled = less,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            ) { Text("−", fontWeight = FontWeight.Bold) }
            Text(
                text = value,
                modifier = Modifier.padding(horizontal = 14.dp),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            FilledTonalButton(
                onClick = { change(1) },
                enabled = more,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            ) { Text("+", fontWeight = FontWeight.Bold) }
        }
    }
}
