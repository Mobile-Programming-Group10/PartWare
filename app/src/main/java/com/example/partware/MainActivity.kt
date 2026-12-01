package com.example.partware

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.example.partware.ui.parts.PartsRoute
import com.example.partware.ui.parts.PartsViewModel
import com.example.partware.ui.theme.PartWareTheme
import android.graphics.Color
import androidx.activity.SystemBarStyle

/** App entry point. Hosts the Compose UI; inventory logic lives in PartsViewModel. */
class MainActivity : ComponentActivity() {

    private val viewModel: PartsViewModel by viewModels { PartsViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must run before super.onCreate so the splash shows immediately.
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)

        // Keep the splash up while the catalog loads, but never longer than 3 seconds.
        val started = SystemClock.elapsedRealtime()
        splash.setKeepOnScreenCondition {
            viewModel.catalogLoading.value && SystemClock.elapsedRealtime() - started < 3_000
        }

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        setContent {
            PartWareTheme {
                PartWareTheme(darkTheme = false) { // Ignores the app to set in dark mode
                    PartsRoute(viewModel)
                }
            }
        }
    }
}