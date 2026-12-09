package com.airplayreceiver.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airplayreceiver.AirPlayState
import com.airplayreceiver.DisplaySettings

@Composable
fun HomeScreen(onStart: () -> Unit, onStop: () -> Unit, onFloatingChanged: (Boolean) -> Unit) {
    val floating by DisplaySettings.floating.collectAsState()
    val overlayAllowed by DisplaySettings.overlayAllowed.collectAsState()
    val status by AirPlayState.status.collectAsState()
    val deviceName by AirPlayState.deviceName.collectAsState()
    val ipAddress by AirPlayState.ipAddress.collectAsState()
    val client by AirPlayState.connectedClient.collectAsState()
    val port by AirPlayState.port.collectAsState()
    val error by AirPlayState.errorMessage.collectAsState()

    val isActive = status != AirPlayState.Status.IDLE && status != AirPlayState.Status.ERROR

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Animated status indicator
        Box(contentAlignment = Alignment.Center) {
            if (status == AirPlayState.Status.ADVERTISING) {
                PulsingRing()
            }
            Surface(
                modifier = Modifier.size(100.dp),
                shape = CircleShape,
                color = statusColor(status).copy(alpha = 0.15f),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Cast,
                        contentDescription = null,
                        tint = statusColor(status),
                        modifier = Modifier.size(48.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        Text(
            text = deviceName,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = statusLabel(status),
            fontSize = 16.sp,
            color = statusColor(status),
        )

        Spacer(Modifier.height(24.dp))

        // Info card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF1E1E1E),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                InfoRow("IP Address", ipAddress ?: "Not available")
                Spacer(Modifier.height(12.dp))
                InfoRow("Port", port?.toString() ?: "—")
                if (client != null) {
                    Spacer(Modifier.height(12.dp))
                    InfoRow("Connected", client!!)
                }
                if (error != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = error!!,
                        color = Color(0xFFEF5350),
                        fontSize = 13.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Display mode
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF1E1E1E),
        ) {
            Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Floating window", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            text = "Show the iPhone in a movable window over other apps",
                            color = Color(0xFF888888),
                            fontSize = 12.sp,
                        )
                    }
                    Switch(checked = floating, onCheckedChange = onFloatingChanged)
                }
                if (floating && !overlayAllowed) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Needs \"Display over other apps\". Tap to allow — until then it shows full screen.",
                        color = Color(0xFFFFA726),
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { onFloatingChanged(true) },
                    )
                }
            }
        }

        Spacer(Modifier.height(32.dp))

        // Start / Stop button
        Button(
            onClick = { if (isActive) onStop() else onStart() },
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isActive) Color(0xFFEF5350) else Color(0xFF4FC3F7),
            ),
        ) {
            Icon(
                imageVector = if (isActive) Icons.Default.Stop else Icons.Default.Wifi,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (isActive) "Stop Receiver" else "Start Receiver",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = "Make sure your iPhone is on the same Wi-Fi network,\nthen open Control Center and tap Screen Mirroring.",
            fontSize = 13.sp,
            color = Color(0xFF888888),
            textAlign = TextAlign.Center,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun PulsingRing() {
    val anim = rememberInfiniteTransition(label = "pulse")
    val scale by anim.animateFloat(
        initialValue = 1f, targetValue = 1.6f,
        animationSpec = infiniteRepeatable(tween(1500, easing = EaseOut), RepeatMode.Restart),
        label = "scale",
    )
    val alpha by anim.animateFloat(
        initialValue = 0.6f, targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1500, easing = EaseOut), RepeatMode.Restart),
        label = "alpha",
    )
    Box(
        modifier = Modifier
            .size(100.dp)
            .scale(scale)
            .alpha(alpha)
            .background(Color(0xFF4FC3F7).copy(alpha = 0.3f), CircleShape),
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, color = Color(0xFF888888), fontSize = 14.sp)
        Text(text = value, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

private fun statusColor(status: AirPlayState.Status) = when (status) {
    AirPlayState.Status.IDLE -> Color(0xFF666666)
    AirPlayState.Status.STARTING -> Color(0xFFFFA726)
    AirPlayState.Status.ADVERTISING -> Color(0xFF4FC3F7)
    AirPlayState.Status.CONNECTED -> Color(0xFF66BB6A)
    AirPlayState.Status.MIRRORING -> Color(0xFF66BB6A)
    AirPlayState.Status.ERROR -> Color(0xFFEF5350)
}

private fun statusLabel(status: AirPlayState.Status) = when (status) {
    AirPlayState.Status.IDLE -> "Stopped"
    AirPlayState.Status.STARTING -> "Starting..."
    AirPlayState.Status.ADVERTISING -> "Waiting for connections..."
    AirPlayState.Status.CONNECTED -> "iPhone connected"
    AirPlayState.Status.MIRRORING -> "Mirroring"
    AirPlayState.Status.ERROR -> "Error"
}
