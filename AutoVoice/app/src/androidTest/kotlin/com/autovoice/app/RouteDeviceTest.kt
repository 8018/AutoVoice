package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Intent
import com.autovoice.app.navigation.AmapExitService
import com.autovoice.business.navigation.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Explicit dev-only run. Explicit test on an idle phone. Opens AMap. */
class RouteDeviceTest {
    @Test fun externalPreview() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("devMapPreview") == "true")
        check(BuildConfig.DEBUG && BuildConfig.ONLINE_CONFIG_ASSET == "demo-dev.json")
        val runner = InstrumentationRegistry.getInstrumentation()
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val points = listOf(NavigationTarget("测试站甲", 38.85, 115.48), NavigationTarget("测试站乙", 38.87, 115.56),
            NavigationTarget("测试站丙", 34.76, 113.779), NavigationTarget("测试站丁", 28.2, 112.98))
        try {
            runBlocking {
                withTimeout(45000) { AmapExitService.enabled.first { it } }
                val only = args.getString("viaCount")?.toInt()
                for (size in 1..4) {
                    if (only != null && only != size) continue
                    val started = System.currentTimeMillis()
                    val trip = NavigationTrip(NavigationTarget("测试终点", 22.609, 114.029), points.take(size))
                    withContext(Dispatchers.Main) {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(
                            NavigationHandoff.handoffUri(trip))).setPackage("com.autonavi.minimap"))
                        check(AmapExitService.requestStart(trip.waypoints.map { it.name } + trip.destination.name) { true })
                    }
                    delay(16000)
                    val stages = activity.getSharedPreferences("amap_start_events", 0).all.values
                        .filterIsInstance<String>().filter { (it.substringBefore(" ").toLongOrNull() ?: 0) >= started }
                    val sent = stages.any { it.endsWith("FIRST_SENT") || it.endsWith("RETRY_SENT") }
                    withContext(Dispatchers.Main) { AmapExitService.requestStop() }
                    delay(7500)
                    check(sent) { "No verified tap for $size stops: $stages" }
                }
            }
        } finally { runner.runOnMainSync { activity.finish() } }
    }

    @Test fun devRoute() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("devRoute") == "true")
        check(BuildConfig.DEBUG && BuildConfig.ONLINE_CONFIG_ASSET == "demo-dev.json")
        val runner = InstrumentationRegistry.getInstrumentation()
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            runBlocking {
                val model = withTimeout(30000) {
                    withContext(Dispatchers.Main) {
                        while (activity.runtime == null) delay(100)
                        activity.runtime!!.model
                    }
                }
                withTimeout(60000) { model.uiState.first { it.assemblyReady && it.mode == DemoMode.DEMO_FULL } }
                withTimeout(45000) { com.autovoice.app.navigation.AmapExitService.enabled.first { it } }
                delay(2000)
                suspend fun send(text: String) {
                    withContext(Dispatchers.Main) { check(model.submitText(text)) }
                    delay(2000)
                }
                suspend fun waitPanel() = withTimeout(35000) {
                    model.uiState.first { it.navigationPanel?.let { p -> p.confirm != null || p.options.isNotEmpty() } == true }
                }.navigationPanel!!
                suspend fun confirm(expected: List<String>) {
                    var p = waitPanel()
                    if (p.confirm == null) {
                        android.util.Log.i("RouteProbe", "choices=${p.options.map { it.second }}")
                        withContext(Dispatchers.Main) { model.navigationClick(p, p.options.first().first) }
                        delay(1500)
                        p = waitPanel()
                    }
                    delay(900)
                    var last = -1
                    for (name in expected) {
                        val next = p.prompt.indexOf(name, last + 1)
                        check(next > last) { "Route order mismatch" }
                        last = next
                    }
                    val start = System.currentTimeMillis()
                    android.util.Log.i("RouteProbe", "preview=${p.prompt}")
                    val key = checkNotNull(p.confirm)
                    withContext(Dispatchers.Main) { model.navigationClick(p, key) }
                    delay(18000)
                    val events = activity.getSharedPreferences("amap_start_events", 0).all.values
                        .filterIsInstance<String>().filter { (it.substringBefore(" ").toLongOrNull() ?: 0) >= start }
                    check(events.any { it.endsWith("FIRST_SENT") || it.endsWith("RETRY_SENT") }) { events }
                }
                send("导航到深圳北站途经保定爱情广场和郑州东站")
                confirm(listOf("爱情广场","郑州东站","深圳北站"))
                if (InstrumentationRegistry.getArguments().getString("edits") == "true") {
                    suspend fun foreground() {
                        withContext(Dispatchers.Main) {
                            activity.startActivity(Intent(activity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                        }
                        delay(1200)
                    }
                    foreground()
                    send("爱情广场后添加途经点东湖")
                    if (model.uiState.value.navigationPanel?.step == com.autovoice.navigation.Step.NEED_STOP) {
                        send("保定东湖公园")
                    }
                    confirm(listOf("爱情广场","东湖","郑州东站","深圳北站"))
                    foreground()
                    send("删除途经点一")
                    confirm(listOf("东湖","郑州东站","深圳北站"))
                }
                send("退出导航")
                delay(9500)
                check(!model.uiState.value.lastReplyText.orEmpty().contains("未连接"))
            }
        } finally {
            runner.runOnMainSync { activity.finish() }
        }
    }
}
