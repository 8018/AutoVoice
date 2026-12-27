package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.autovoice.app.health.ProcessComponentHealth
import com.autovoice.voicecore.health.Lifecycle
import com.autovoice.voicecore.DemoConfig
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSessionTest {
    @TempDir lateinit var directory: File

    @Test fun `failed startup recovers into an offline session and releases on clear`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val application = object : Application() {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getExternalFilesDir(type: String?) = directory
            override fun getPackageName() = "com.autovoice.app.test"
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
        }
        val assets = mutableListOf<String>()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                MainViewModel(application) { _, asset, _, _ ->
                    assets += asset
                    check(asset == "demo-offline.json") { "Unavailable online configuration" }
                    val config = DemoConfig.fromJson(File("src/${BuildConfig.FLAVOR}/assets", asset).readText())
                    if (BuildConfig.FLAVOR == "iflytek") {
                        config.copy(local = config.local.copy(asr = DemoConfig.LOCAL_ASR_FAKE))
                    } else config
                } as T
        }
        try {
            val vm = ViewModelProvider(store, factory)[MainViewModel::class.java]
            assertEquals(BuildConfig.AMAP_ANDROID_KEY.isNotBlank(), vm.uiState.value.embedded.sdkConfigured)
            assertSame(vm, ViewModelProvider(store, factory)[MainViewModel::class.java])
            runCurrent()
            assertFalse(vm.uiState.value.assemblyReady)
            assertFalse(vm.submitText("打开车窗"))
            vm.setWeakNetwork(true)
            vm.onForeground()
            vm.setMode(DemoMode.DEMO_OFFLINE)
            runCurrent()
            val offline = withContext(Dispatchers.Default) {
                withTimeout(10_000) { vm.uiState.first { it.assemblyReady } }
            }
            assertEquals(DemoMode.DEMO_OFFLINE, offline.mode)
            assertTrue(offline.weakNetwork)
            assertFalse(offline.engineReady)
            assertFalse(vm.submitText("打开车窗"))
            assertNotNull(vm.uiState.value.textInputError)
            vm.setMode(DemoMode.DEMO_OFFLINE)
            runCurrent()
            assertEquals(listOf(BuildConfig.ONLINE_CONFIG_ASSET, "demo-offline.json"), assets)
            vm.onBackground()
            assertFalse(vm.uiState.value.recording)
            vm.setMode(DemoMode.DEMO_FULL)
            withContext(Dispatchers.Default) {
                withTimeout(10_000) {
                    vm.uiState.first { it.mode == DemoMode.DEMO_FULL &&
                        it.componentHealth.components["config"]?.lifecycle == Lifecycle.FAILED }
                }
            }
            assertFalse(vm.uiState.value.assemblyReady)
            assertFalse(vm.submitText("打开车窗"))
        } finally {
            try {
                store.clear()
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(10_000) {
                        ProcessComponentHealth.registry.snapshot.first {
                            it.components["config"]?.lifecycle == Lifecycle.RELEASED
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }
}
