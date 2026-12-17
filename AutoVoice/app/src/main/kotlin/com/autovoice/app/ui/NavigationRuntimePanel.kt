package com.autovoice.app.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.autovoice.app.ExternalRouteAction
import com.autovoice.app.navigation.NavigationRuntime
import com.autovoice.app.navigation.NavigationRuntimeUi
import com.autovoice.voicebusiness.navigation.MapAlongCategory
import com.autovoice.voicebusiness.navigation.MapViewAction

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NavigationRuntimePanel(
    state: NavigationRuntimeUi,
    runtime: NavigationRuntime,
    edit: ((NavigationRuntimeUi, Int?) -> Unit)? = null,
    editExternal: ((NavigationRuntimeUi, ExternalRouteAction) -> Unit)? = null,
) {
    var confirmForget by remember(state.externalKey) { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var confirmStop by remember(state.snapshot.active?.identity) { mutableStateOf(false) }
    val context = LocalContext.current
    val snapshot = state.snapshot
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.sdkConfigured && !state.embeddedEnabled) {
            OutlinedButton(onClick = { showPrivacy = true }) { Text("启用高德内嵌导航") }
        } else if (!state.sdkConfigured) {
            Text("导航由高德地图执行", style = MaterialTheme.typography.bodySmall)
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (snapshot.starting != null) {
            TextButton(onClick = runtime::reconcile) { Text("刷新导航状态") }
        }
        val external = state.externalTrip
        if (external != null && state.externalKey != null && !state.embeddedEnabled) {
            Text("上次发给高德的路线", style = MaterialTheme.typography.titleMedium)
            Text((external.waypoints + external.destination).joinToString(" → ") { it.name })
            Text("高德未回传进度，请核对已过站点。确认修改后会重新发起路线。", style = MaterialTheme.typography.bodySmall)
            if (editExternal != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { editExternal(state, ExternalRouteAction.ADD) }) { Text("添加途经点") }
                if (external.waypoints.isNotEmpty()) {
                    TextButton(onClick = { editExternal(state, ExternalRouteAction.DELETE) }) { Text("删除途经点") }
                }
                TextButton(onClick = { confirmForget = true }) { Text("清除行程记录") }
            }
        }
        val active = snapshot.active
        if (active != null) {
            Text(active.trip?.let { "前往${it.destination.name}" } ?: "导航进行中", style = MaterialTheme.typography.titleMedium)
            NavigationProgress(state)
            val waypoints = active.trip?.waypoints.orEmpty()
            if (waypoints.isNotEmpty()) {
                Text("途经 " + waypoints.joinToString(" → ") { it.name })
                if (edit != null && snapshot.stopping == null) {
                    TextButton(onClick = { edit(state, null) }) { Text("删除途经点") }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { runtime.setMapVisible(true) }) { Text("查看地图") }
                TextButton(onClick = { confirmStop = true }, enabled = snapshot.stopping == null) { Text("结束导航") }
                if (snapshot.stopping != null) TextButton(onClick = runtime::reconcile) { Text("刷新导航状态") }
            }
            if (snapshot.stopping == null) {
                Text("沿途搜索", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MapAlongCategory.entries.forEach { category ->
                        TextButton(onClick = { runtime.search(category) }) { Text(category.label) }
                    }
                }
            }
            snapshot.search?.let { search ->
                search.results?.forEachIndexed { i, stop ->
                    val extra = stop.extraMeters?.let { "预计绕行${NavigationRuntime.distance(it)}" } ?: "绕行距离未知"
                    Text("${i + 1}. ${stop.target.name} · $extra")
                    if (edit != null && snapshot.stopping == null) {
                        TextButton(onClick = { edit(state, i) }) { Text("添加为途经点") }
                    }
                }
                TextButton(onClick = { runtime.cancelSearch() }) { Text("放弃沿途搜索") }
            }
        }
    }
    if (confirmForget && editExternal != null) AlertDialog(
        onDismissRequest = { confirmForget = false },
        title = { Text("清除行程记录？") },
        text = { Text("清除后无法继续修改这条路线，高德地图中的导航不受影响。") },
        confirmButton = {
            TextButton(onClick = { confirmForget = false; editExternal(state, ExternalRouteAction.FORGET) }) {
                Text("确认清除")
            }
        },
        dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("取消") } },
    )
    if (showPrivacy) AlertDialog(
        onDismissRequest = { showPrivacy = false },
        title = { Text("高德内嵌导航") },
        text = {
            Column {
                Text("开启后，AutoVoice 将使用高德地图、定位、搜索和导航 SDK。高德将处理定位、行程和设备信息，用于规划路线、沿途搜索及实时导航。")
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://lbs.amap.com/pages/privacy/"))) }
                }) { Text("查看高德隐私政策") }
            }
        },
        confirmButton = {
            Button(onClick = { showPrivacy = false; runtime.enableEmbedded() }) { Text("同意并启用") }
        },
        dismissButton = { TextButton(onClick = { showPrivacy = false }) { Text("继续使用高德地图") } },
    )
    if (confirmStop) AlertDialog(
        onDismissRequest = { confirmStop = false },
        title = { Text("结束导航？") },
        text = { Text("AutoVoice 将向高德发送结束请求。") },
        confirmButton = { Button(onClick = { confirmStop = false; runtime.report(runtime.requestStop(state.snapshot)) }) { Text("结束导航") } },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("继续导航") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmbeddedNavigationMap(state: NavigationRuntimeUi, runtime: NavigationRuntime) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val current = remember(runtime, context) {
        runtime.createMapView(context)
    }
    BackHandler { runtime.setMapVisible(false) }
    DisposableEffect(lifecycle, current) {
        val observer = LifecycleEventObserver { _, event ->
            if (current != null) when (event) {
                Lifecycle.Event.ON_RESUME -> runtime.resumeMapView(current)
                Lifecycle.Event.ON_PAUSE -> runtime.pauseMapView(current)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (current != null) runtime.releaseMapView(current)
        }
    }
    var gain by remember { mutableStateOf(100f) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow {
            TextButton(onClick = { runtime.setMapVisible(false) }) { Text("返回语音首页") }
            TextButton(onClick = { runtime.report(runtime.requestStop(state.snapshot)) }) { Text("结束导航") }
        }
        state.snapshot.active?.trip?.destination?.let { Text(it.name, style = MaterialTheme.typography.titleLarge) }
        NavigationProgress(state)
        state.message?.let { Text(it) }
        if (current != null) {
            AndroidView(factory = { current }, modifier = Modifier.fillMaxWidth().height(320.dp))
        } else Text("地图暂时无法显示，请返回后重试")
        if (state.snapshot.stopping == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                mapOf(
                    "放大" to MapViewAction.ZOOM_IN, "缩小" to MapViewAction.ZOOM_OUT,
                    "全程" to MapViewAction.OVERVIEW, "路况" to MapViewAction.TRAFFIC, "卫星" to MapViewAction.SATELLITE,
                ).forEach { (label, action) ->
                    TextButton(onClick = { runtime.report(runtime.mapAction(action)) }) { Text(label) }
                }
                TextButton(onClick = { runtime.report(runtime.mute(true)) }) { Text("静音导航") }
                TextButton(onClick = { runtime.report(runtime.mute(false)) }) { Text("恢复播报") }
            }
            Text("导航播报音量")
            Slider(
                value = gain, valueRange = 0f..100f,
                onValueChange = { gain = it },
                onValueChangeFinished = { runtime.report(runtime.volume(gain.toInt())) },
            )
        }
    }
}

@Composable
private fun NavigationProgress(state: NavigationRuntimeUi) {
    val progress = state.freshProgress
    val distance = progress?.meters?.let(NavigationRuntime::distance)
    val duration = progress?.seconds?.let(NavigationRuntime::duration)
    Text(listOfNotNull(distance?.let { "剩余$it" }, duration?.let { "还要$it" })
        .joinToString(" · ").ifBlank { "剩余时间和里程暂时未知" })
}
