package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Explicit dev-only run. Never select a destination or open an external map. */
class NavigationTimingTest {
    @Test fun devTextCandidates() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("devNavigation") == "true")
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
                check(model.uiState.value.navigationPanel == null)
                delay(1500)
                withContext(Dispatchers.Main) {
                    check(model.submitText("导航到上海虹桥机场T2航站楼")) { model.uiState.value.textInputError.orEmpty() }
                }
                val ui = withTimeout(40000) { model.uiState.first { it.navigationPanel?.options?.isNotEmpty() == true } }
                val panel = checkNotNull(ui.navigationPanel)
                android.util.Log.i("DevNavTiming", "candidates=${panel.options.size}")
                check(panel.options.any { it.second.contains("T2", true) || it.second.contains("2号航站楼") })
                delay(6000)
                withContext(Dispatchers.Main) { model.navigationClick(panel, null) }
                delay(1500)
            }
        } finally {
            runner.runOnMainSync { activity.finish() }
        }
    }
}
