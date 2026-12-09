package com.airplayreceiver

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.airplayreceiver.airplay.VideoSurfaces
import com.airplayreceiver.service.AirPlayService
import com.airplayreceiver.ui.HomeScreen
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            val colors = darkColorScheme(
                primary = Color(0xFF4FC3F7),
                onPrimary = Color.Black,
                surface = Color(0xFF1E1E1E),
                background = Color(0xFF121212),
                onSurface = Color.White,
                onBackground = Color.White,
            )

            MaterialTheme(colorScheme = colors) {
                val status by AirPlayState.status.collectAsState()
                val floating by DisplaySettings.floating.collectAsState()
                val overlayAllowed by DisplaySettings.overlayAllowed.collectAsState()
                // When the floating window is in use, this screen stays on the status page.
                val fullscreenVideo = status == AirPlayState.Status.MIRRORING && !(floating && overlayAllowed)

                LaunchedEffect(fullscreenVideo) { setFullscreen(fullscreenVideo) }

                if (fullscreenVideo) {
                    MirrorView(onFloat = ::switchToFloating)
                } else {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        HomeScreen(
                            onStart = { startService(true) },
                            onStop = { startService(false) },
                            onFloatingChanged = ::setFloating,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The user may have just granted "Display over other apps" in Settings.
        DisplaySettings.refreshPermission(this)
    }

    private fun setFloating(on: Boolean) {
        DisplaySettings.setFloating(this, on)
        if (on && !DisplaySettings.overlayAllowed.value) {
            startActivity(DisplaySettings.overlayPermissionIntent(this))
        }
    }

    private fun switchToFloating() {
        setFloating(true)
        // Get out of the way so the floating window sits over whatever was open before.
        if (DisplaySettings.overlayAllowed.value) moveTaskToBack(true)
    }

    private fun setFullscreen(on: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun startService(start: Boolean) {
        val intent = Intent(this, AirPlayService::class.java).apply {
            action = if (start) AirPlayService.ACTION_START else AirPlayService.ACTION_STOP
        }
        if (start) startForegroundService(intent) else startService(intent)
    }
}

/** Full-screen video. Tap to show a button that moves it into a floating window. */
@Composable
private fun MirrorView(onFloat: () -> Unit) {
    val size by AirPlayState.videoSize.collectAsState()
    val aspect = size?.let { (w, h) -> w.toFloat() / h } ?: (9f / 19.5f)
    var showControls by remember { mutableStateOf(false) }

    LaunchedEffect(showControls) {
        if (showControls) {
            delay(3000)
            showControls = false
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                showControls = !showControls
            },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    val owner = this
                    var surface: Surface? = null
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            surface = Surface(st).also { VideoSurfaces.attach(owner, it) }
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            VideoSurfaces.detach(owner)
                            surface?.release()
                            surface = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                    }
                }
            },
            modifier = Modifier.aspectRatio(aspect),
        )

        if (showControls) {
            IconButton(
                onClick = onFloat,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .size(48.dp),
            ) {
                Icon(Icons.Default.PictureInPictureAlt, contentDescription = "Floating window", tint = Color.White)
            }
        }
    }
}
