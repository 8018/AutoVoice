package com.autovoice.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.autovoice.business.navigation.NavigationPanel
import com.autovoice.navigation.Step
import com.autovoice.business.navigation.SavedPlaceKind

/** Keep the exact rendered object in every callback, even across a concurrent recomposition. */
@Composable
internal fun NavigationQuestion(
    panel: NavigationPanel,
    summaries: Map<String, String>,
    onDrawn: (NavigationPanel) -> Unit,
    onClick: (NavigationPanel, String?) -> Unit,
    onSave: ((NavigationPanel, String, SavedPlaceKind) -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
                .drawWithContent {
                    drawContent()
                    onDrawn(panel)
                },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = panel.prompt,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            panel.options.forEachIndexed { index, (id, label) ->
                val summary = summaries[id]
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    FilledTonalButton(
                        onClick = { onClick(panel, id) },
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${index + 1}. $label", fontWeight = FontWeight.Medium)
                            summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    if (onSave != null && panel.step == Step.CHOOSE_STOP) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SavedPlaceKind.entries.forEach { kind ->
                                TextButton(
                                    onClick = { onSave(panel, id, kind) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                ) {
                                    Text("设为${kind.label}", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                panel.confirm?.let { label ->
                    Button(
                        onClick = { onClick(panel, label) },
                        shape = CircleShape,
                    ) { Text(label) }
                }
                TextButton(
                    onClick = { onClick(panel, null) },
                    shape = CircleShape,
                ) { Text(panel.cancelLabel) }
            }
        }
    }
}
