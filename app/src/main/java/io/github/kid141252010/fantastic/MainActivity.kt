package io.github.kid141252010.fantastic

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.ui.AppShell
import io.github.kid141252010.fantastic.ui.theme.GlasmioFantasticTheme
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.localization.AppText

class MainActivity : ComponentActivity() {
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as FantasticApp
        AppText.refresh(app)
        app.onAppLanguageChanged()
        // 播放通知需要这个权限（Android 13+），拒绝了也能播放，只是没有通知栏控件。
        if (Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            val fontSnapshot by app.fonts.snapshot.collectAsStateWithLifecycle()
            GlasmioFantasticTheme(app.prefs, fontSnapshot) {
                // Surface 提供跟随深浅色的文字颜色，否则没指定颜色的 Text 在深色模式下是黑字
                Surface(color = MaterialTheme.colorScheme.background) {
                    AppShell(app)
                }
            }
        }
    }
}
