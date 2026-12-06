package com.ggtech.pgps4

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

object OrbisTouchMasks {
    const val SHARE = 0x0001
    const val OPTIONS = 0x0008
    const val D_UP = 0x0010
    const val D_RIGHT = 0x0020
    const val D_DOWN = 0x0040
    const val D_LEFT = 0x0080
    const val L2 = 0x0100
    const val R2 = 0x0200
    const val L1 = 0x0400
    const val R1 = 0x0800
    const val TRIANGLE = 0x1000
    const val CIRCLE = 0x2000
    const val CROSS = 0x4000
    const val SQUARE = 0x8000
}

@Composable
fun GamePlayScreen(
    gameTitle: String,
    sessionStatus: String,
    fexBridgeNote: String,
    sessionLog: String,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouchMaskChange: (Int, Boolean) -> Unit,
    onExitClick: () -> Unit
) {
    var showControls by remember { mutableStateOf(true) }
    var showLogPanel by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Full-screen live Vulkan VideoOut Surface
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    keepScreenOn = true
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onSurfaceReady(holder.surface)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onSurfaceDestroyed()
                        }
                    })
                }
            }
        )

        // Top HUD Overlay
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color(0xAA080D18))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = gameTitle,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = sessionStatus,
                        color = Color(0xFF7CE8FF),
                        fontSize = 11.sp
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { showLogPanel = !showLogPanel }) {
                        Text(if (showLogPanel) "Hide Log" else "Log", fontSize = 11.sp)
                    }
                    Button(onClick = { showControls = !showControls }) {
                        Text(if (showControls) "Hide Pad" else "Pad", fontSize = 11.sp)
                    }
                    Button(onClick = onExitClick) {
                        Text("Exit", fontSize = 11.sp)
                    }
                }
            }
            Text(
                text = fexBridgeNote,
                color = Color(0xFFB5C7E8),
                fontSize = 10.sp
            )
        }

        // Toggleable Live Boot / HLE Log Drawer
        if (showLogPanel) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth(0.92f)
                    .height(260.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xDC0B1220))
                    .border(1.dp, Color(0xFF3A7AFE), RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text(
                    text = sessionLog,
                    color = Color(0xFFD9ECFF),
                    fontSize = 11.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            }
        }

        // Bottom DualShock 4 Touch Controls Overlay
        if (showControls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Shoulder Triggers + Share/Options
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Ds4TouchButton("L2", width = 52.dp, height = 36.dp) { onTouchMaskChange(OrbisTouchMasks.L2, it) }
                        Ds4TouchButton("L1", width = 52.dp, height = 36.dp) { onTouchMaskChange(OrbisTouchMasks.L1, it) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Ds4TouchButton("SHR", width = 48.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.SHARE, it) }
                        Ds4TouchButton("OPT", width = 48.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.OPTIONS, it) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Ds4TouchButton("R1", width = 52.dp, height = 36.dp) { onTouchMaskChange(OrbisTouchMasks.R1, it) }
                        Ds4TouchButton("R2", width = 52.dp, height = 36.dp) { onTouchMaskChange(OrbisTouchMasks.R2, it) }
                    }
                }

                // D-Pad (Left) and PS4 Face Buttons (Right)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Ds4TouchButton("UP", width = 52.dp, height = 44.dp) { onTouchMaskChange(OrbisTouchMasks.D_UP, it) }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Ds4TouchButton("LT", width = 52.dp, height = 44.dp) { onTouchMaskChange(OrbisTouchMasks.D_LEFT, it) }
                            Spacer(modifier = Modifier.width(24.dp))
                            Ds4TouchButton("RT", width = 52.dp, height = 44.dp) { onTouchMaskChange(OrbisTouchMasks.D_RIGHT, it) }
                        }
                        Ds4TouchButton("DN", width = 52.dp, height = 44.dp) { onTouchMaskChange(OrbisTouchMasks.D_DOWN, it) }
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Ds4TouchButton("△", width = 50.dp, height = 50.dp, circle = true, accent = Color(0xFF2ED573)) {
                            onTouchMaskChange(OrbisTouchMasks.TRIANGLE, it)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Ds4TouchButton("□", width = 50.dp, height = 50.dp, circle = true, accent = Color(0xFFFF6B9D)) {
                                onTouchMaskChange(OrbisTouchMasks.SQUARE, it)
                            }
                            Ds4TouchButton("○", width = 50.dp, height = 50.dp, circle = true, accent = Color(0xFFFF4757)) {
                                onTouchMaskChange(OrbisTouchMasks.CIRCLE, it)
                            }
                        }
                        Ds4TouchButton("✕", width = 50.dp, height = 50.dp, circle = true, accent = Color(0xFF3B82F6)) {
                            onTouchMaskChange(OrbisTouchMasks.CROSS, it)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Ds4TouchButton(
    label: String,
    width: Dp = 54.dp,
    height: Dp = 46.dp,
    circle: Boolean = false,
    accent: Color = Color(0xFF3A7AFE),
    onHoldChange: (Boolean) -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val shape = if (circle) CircleShape else RoundedCornerShape(10.dp)
    val bg = if (pressed) accent.copy(alpha = 0.80f) else Color(0x99121826)
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .clip(shape)
            .background(bg)
            .border(1.5.dp, accent.copy(alpha = 0.85f), shape)
            .pointerInput(label) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        onHoldChange(true)
                        try {
                            tryAwaitRelease()
                        } finally {
                            pressed = false
                            onHoldChange(false)
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
