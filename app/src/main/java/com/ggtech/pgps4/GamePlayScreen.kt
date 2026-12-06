package com.ggtech.pgps4

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Surface
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.ui.text.style.TextOverflow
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
        // Edge-to-edge live Vulkan VideoOut Surface
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    keepScreenOn = true
                    var launchedW = 0
                    var launchedH = 0
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            if (width > 0 && height > 0 && (width != launchedW || height != launchedH)) {
                                launchedW = width
                                launchedH = height
                                onSurfaceReady(holder.surface)
                            }
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            launchedW = 0
                            launchedH = 0
                            onSurfaceDestroyed()
                        }
                    })
                }
            }
        )

        // Safe-inset container keeps HUD & touch controls clear of status bar, cutout, and nav bar
        Box(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            // Compact Top HUD Bar (Landscape-ready single-row layout)
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color(0xB3080D18))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = "$gameTitle  •  $sessionStatus",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = fexBridgeNote,
                        color = Color(0xFF9EC5FF),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = { showLogPanel = !showLogPanel },
                        modifier = Modifier.height(30.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text(if (showLogPanel) "Hide Log" else "Log", fontSize = 11.sp) }
                    Button(
                        onClick = { showControls = !showControls },
                        modifier = Modifier.height(30.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text(if (showControls) "Hide Pad" else "Pad", fontSize = 11.sp) }
                    Button(
                        onClick = onExitClick,
                        modifier = Modifier.height(30.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("Exit", fontSize = 11.sp) }
                }
            }



            // Ergonomic Landscape DualShock 4 Overlay
            if (showControls) {
                // Left Cluster: L2/L1 + D-Pad
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 14.dp, bottom = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Ds4TouchButton("L2", width = 52.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.L2, it) }
                        Ds4TouchButton("L1", width = 52.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.L1, it) }
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Ds4TouchButton("UP", width = 46.dp, height = 40.dp) { onTouchMaskChange(OrbisTouchMasks.D_UP, it) }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Ds4TouchButton("LT", width = 46.dp, height = 40.dp) { onTouchMaskChange(OrbisTouchMasks.D_LEFT, it) }
                            Spacer(modifier = Modifier.width(22.dp))
                            Ds4TouchButton("RT", width = 46.dp, height = 40.dp) { onTouchMaskChange(OrbisTouchMasks.D_RIGHT, it) }
                        }
                        Ds4TouchButton("DN", width = 46.dp, height = 40.dp) { onTouchMaskChange(OrbisTouchMasks.D_DOWN, it) }
                    }
                }

                // Bottom-Center: Share & Options
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Ds4TouchButton("SHR", width = 50.dp, height = 30.dp) { onTouchMaskChange(OrbisTouchMasks.SHARE, it) }
                    Ds4TouchButton("OPT", width = 50.dp, height = 30.dp) { onTouchMaskChange(OrbisTouchMasks.OPTIONS, it) }
                }

                // Right Cluster: R1/R2 + PS4 Face Buttons
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 14.dp, bottom = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Ds4TouchButton("R1", width = 52.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.R1, it) }
                        Ds4TouchButton("R2", width = 52.dp, height = 32.dp) { onTouchMaskChange(OrbisTouchMasks.R2, it) }
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Ds4TouchButton("△", width = 46.dp, height = 46.dp, circle = true, accent = Color(0xFF2ED573)) {
                            onTouchMaskChange(OrbisTouchMasks.TRIANGLE, it)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(26.dp)) {
                            Ds4TouchButton("□", width = 46.dp, height = 46.dp, circle = true, accent = Color(0xFFFF6B9D)) {
                                onTouchMaskChange(OrbisTouchMasks.SQUARE, it)
                            }
                            Ds4TouchButton("○", width = 46.dp, height = 46.dp, circle = true, accent = Color(0xFFFF4757)) {
                                onTouchMaskChange(OrbisTouchMasks.CIRCLE, it)
                            }
                        }
                        Ds4TouchButton("✕", width = 46.dp, height = 46.dp, circle = true, accent = Color(0xFF3B82F6)) {
                            onTouchMaskChange(OrbisTouchMasks.CROSS, it)
                        }
                    }
                }
            }
            // Toggleable Live Boot / HLE Log Drawer (rendered above touch controls with 1-tap Copy)
            if (showLogPanel) {
                val ctx = LocalContext.current
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth(0.90f)
                        .height(220.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xF20B1220))
                        .border(1.dp, Color(0xFF3A7AFE), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "PGPS4 Live Session Log",
                            color = Color(0xFF9EC5FF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Button(
                            onClick = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("PGPS4 Log", sessionLog))
                                Toast.makeText(ctx, "Full log copied!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.height(28.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                        ) { Text("Copy Log", fontSize = 11.sp) }
                    }
                    Text(
                        text = sessionLog,
                        color = Color(0xFFD9ECFF),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

@Composable
private fun Ds4TouchButton(
    label: String,
    width: Dp = 50.dp,
    height: Dp = 44.dp,
    circle: Boolean = false,
    accent: Color = Color(0xFF3A7AFE),
    onHoldChange: (Boolean) -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val shape = if (circle) CircleShape else RoundedCornerShape(10.dp)
    val bg = if (pressed) accent.copy(alpha = 0.80f) else Color(0x88121826)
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
