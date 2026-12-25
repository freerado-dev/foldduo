package com.duoopen

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowMetricsCalculator
import com.duoopen.overlay.FoldOverlayService
import com.duoopen.settings.DuoSettings
import com.duoopen.shell.LogAngles
import com.duoopen.ui.FoldDuoScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(this@MainActivity).windowLayoutInfo(this@MainActivity).collect { info ->
                    info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()?.let(::learnFold)
                }
            }
        }
        // Log access is only granted while this screen is in front.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                kotlinx.coroutines.delay(400)
                FoldOverlayService.instance?.startAngleFeed()
            }
        }
        if (savedInstanceState == null && LogAngles.permitted(this) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { FoldDuoScreen() }
    }

    /** Which side of the display the crease splits; the overlay can't ask for it itself. */
    private fun learnFold(feature: FoldingFeature) {
        val splitsX = feature.orientation == FoldingFeature.Orientation.VERTICAL
        val window = WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(this).bounds
        DuoSettings.update { it.copy(foldSplitsLong = splitsX == (window.width() >= window.height())) }
    }
}
