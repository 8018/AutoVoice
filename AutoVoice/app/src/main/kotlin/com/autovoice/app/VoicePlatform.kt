package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Context
import android.content.Intent as AndroidIntent
import android.net.Uri
import com.autovoice.business.navigation.PreparedNavigationUri

internal interface ModeRepository {
    fun load(): DemoMode
    fun save(mode: DemoMode)
}

internal class PreferencesModeRepository(private val context: Context) : ModeRepository {
    /** 恢复在线/离线选择；旧版本保存的 DEMO_DEV 自动迁移为当前构建的在线环境。 */
    override fun load(): DemoMode {
        val name = runCatching {
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
        }.getOrNull()
        return runCatching { DemoMode.valueOf(name ?: "") }.getOrDefault(DemoMode.DEMO_FULL)
    }

    /** 持久化当前模式（Task 58：重启/安装后保持选择，防云端链静默失联）。 */
    override fun save(mode: DemoMode) {
        runCatching {
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, mode.name)
                .apply()
        }
    }

    private companion object {
        const val PREFS_NAME = "autovoice_settings"
        const val KEY_MODE = "demo_mode"
    }
}

internal fun interface NavigationLauncher {
    fun prepare(uri: String): PreparedNavigationUri
}

internal class AndroidNavigationLauncher(private val context: Context) : NavigationLauncher {
    override fun prepare(uri: String): PreparedNavigationUri {
        val intent = AndroidIntent(AndroidIntent.ACTION_VIEW, Uri.parse(uri))
            .setPackage(com.autovoice.app.navigation.AmapExitPolicy.PACKAGE)
            .addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK)
        return PreparedNavigationUri {
            try {
                context.startActivity(intent)
                true
            } catch (_: android.content.ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
