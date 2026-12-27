package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Explicit dev-only run. Uses the installed DEV app and real public news searches. */
class NewsDeviceTest {
    @Test fun devNewsQueries() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("devNews") == "true")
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
                delay(1500)
                for (query in listOf("北京新闻", "深圳新闻", "今天有什么新闻")) {
                    val old = model.uiState.value.admittedTurn
                    withContext(Dispatchers.Main) { check(model.submitText(query)) }
                    val ui = withTimeout(60000) {
                        model.uiState.first {
                            it.admittedTurn != null && it.admittedTurn != old &&
                                it.documentComplete && !it.lastReplyText.isNullOrBlank()
                        }
                    }
                    val reply = checkNotNull(ui.lastReplyText)
                    android.util.Log.i("DevNews", "$query ${ui.admittedTurn} chars=${reply.length}")
                    check(reply.length >= 20 && !reply.contains("不支持") && !reply.contains("没搜到"))
                    if (query.startsWith("今天")) check(!reply.startsWith("昨天"))
                    else check(reply.contains(query.take(2)))
                    // Let long news playback finish before the next interaction.
                    delay(70000)
                }
            }
        } finally {
            runner.runOnMainSync { activity.finish() }
        }
    }
}
