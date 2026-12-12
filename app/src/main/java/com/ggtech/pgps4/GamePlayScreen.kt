package com.ggtech.pgps4
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.clickable
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.AnimatedVisibility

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
    var isEditMode by remember { mutableStateOf(false) }
    var isDrawerOpen by remember { mutableStateOf(false) }
    var padOpacity by remember { mutableStateOf(0.75f) }
    var showFpsPill by remember { mutableStateOf(true) }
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
        Box(modifier = Modifier.fillMaxSize()) {
            // 1. On-Screen Controller (full screen, zero top-bar overlap)
            if (showControls) {
                BachataOnScreenController(
                    config = ControllerConfig(opacity = padOpacity),
                    isEditMode = isEditMode,
                    onExitEditMode = { isEditMode = false },
                    onKeyChange = { key, pressed ->
                        BachataControlServer.onKeyChange(key, pressed)
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            // 2. Tiny optional FPS pill at bottom-center (non-intrusive)
            if (showFpsPill && !isDrawerOpen && !isEditMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 4.dp)
                        .background(Color(0x88000000), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = gameTitle,
                        color = Color(0xCCFFFFFF),
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }

            // 3. Left-Edge Swipe Zone + Subtle Pull Handle to open Slide Bar
            if (!isDrawerOpen && !isEditMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(26.dp)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures { _, dragAmount ->
                                if (dragAmount > 12f) isDrawerOpen = true
                            }
                        }
                        .clickable { isDrawerOpen = true },
                    contentAlignment = Alignment.CenterStart
                ) {
                    Box(
                        modifier = Modifier
                            .width(5.dp)
                            .height(54.dp)
                            .background(Color(0x997C4DFF), RoundedCornerShape(topEnd = 6.dp, bottomEnd = 6.dp))
                    )
                }
            }

            // 4. Scrim behind open Left Slide Bar (tap outside to close)
            if (isDrawerOpen) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x88000000))
                        .clickable { isDrawerOpen = false }
                )
            }

            // 5. Left Slide Bar (All Settings, Pad Customisation, Logs & Exit)
            AnimatedVisibility(
                visible = isDrawerOpen,
                enter = slideInHorizontally(initialOffsetX = { -it }),
                exit = slideOutHorizontally(targetOffsetX = { -it }),
                modifier = Modifier.align(Alignment.CenterStart)
            ) {
                Column(
                    modifier = Modifier
                        .width(280.dp)
                        .fillMaxHeight()
                        .background(Color(0xF212131A))
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures { _, dragAmount ->
                                if (dragAmount < -18f) isDrawerOpen = false
                            }
                        }
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("PGPS4 Menu", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Text(gameTitle, color = Color(0xFF9EA7B8), fontSize = 11.sp, maxLines = 1)
                        }
                        Button(
                            onClick = { isDrawerOpen = false },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) { Text("Close", fontSize = 11.sp) }
                    }

                    HorizontalDivider(color = Color(0x33FFFFFF))

                    // Section: Controls & Customisation
                    Text("CONTROLS & CUSTOMISATION", color = Color(0xFF9E7BFF), fontSize = 11.sp, fontWeight = FontWeight.Bold)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("On-Screen Controller", color = Color.White, fontSize = 13.sp)
                        Switch(checked = showControls, onCheckedChange = { showControls = it })
                    }

                    Button(
                        onClick = {
                            showControls = true
                            isDrawerOpen = false
                            isEditMode = true
                        },
                        modifier = Modifier.fillMaxWidth().height(36.dp)
                    ) {
                        Text("Edit Pad Layout & Combos", fontSize = 12.sp)
                    }

                    Column {
                        Text("Pad Opacity: ${(padOpacity * 100).toInt()}%", color = Color(0xFFCCCCCC), fontSize = 12.sp)
                        Slider(
                            value = padOpacity,
                            onValueChange = { padOpacity = it },
                            valueRange = 0.2f..1.0f
                        )
                    }

                    HorizontalDivider(color = Color(0x33FFFFFF))

                    // Section: Display & Logs
                    Text("DISPLAY & LOGS", color = Color(0xFF9E7BFF), fontSize = 11.sp, fontWeight = FontWeight.Bold)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Show Status / FPS Pill", color = Color.White, fontSize = 13.sp)
                        Switch(checked = showFpsPill, onCheckedChange = { showFpsPill = it })
                    }

                    Button(
                        onClick = {
                            isDrawerOpen = false
                            showLogPanel = !showLogPanel
                        },
                        modifier = Modifier.fillMaxWidth().height(36.dp)
                    ) {
                        Text(if (showLogPanel) "Hide Live Log" else "Open Live Log", fontSize = 12.sp)
                    }

                    HorizontalDivider(color = Color(0x33FFFFFF))

                    // Section: Session
                    Button(
                        onClick = {
                            isDrawerOpen = false
                            onExitClick()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                        modifier = Modifier.fillMaxWidth().height(38.dp)
                    ) {
                        Text("Exit Game", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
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
