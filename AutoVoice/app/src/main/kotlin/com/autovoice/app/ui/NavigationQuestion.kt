package com.autovoice.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import com.autovoice.voicebusiness.navigation.SavedPlaceKind
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.dp
import com.autovoice.app.MainViewModel
import com.autovoice.app.navigation.NavigationPanel
import com.autovoice.navigation.Step

/** Keep the exact rendered object in every callback, even across a concurrent recomposition. */
@Composable
internal fun NavigationQuestion(panel: NavigationPanel, model: MainViewModel, allowSave: Boolean = false) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(12.dp).drawWithContent {
            drawContent()
            model.navigationDrawn(panel)
        }) {
            Text(panel.prompt)
            val planId = panel.target?.takeIf {
                panel.step == Step.ROUTES && model.uiState.value.navigationPanel === panel
            }
            panel.options.forEachIndexed { index, (id, label) ->
                val summary = planId?.let { model.navigationRuntime.routeSummary(it, id) }
                FilledTonalButton(onClick = { model.navigationClick(panel, id) }) {
                    Column {
                        Text("${index + 1}. $label")
                        summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (allowSave && panel.step == Step.CHOOSE_STOP) Row {
                    SavedPlaceKind.entries.forEach { kind ->
                        TextButton(onClick = { model.saveNavigationCandidate(panel, id, kind) }) {
                            Text("设为${kind.label}")
                        }
                    }
                }
            }
            panel.confirm?.let { label ->
                Button(onClick = { model.navigationClick(panel, label) }) { Text(label) }
            }
            TextButton(onClick = { model.navigationClick(panel, null) }) { Text(panel.cancelLabel) }
        }
    }
}
