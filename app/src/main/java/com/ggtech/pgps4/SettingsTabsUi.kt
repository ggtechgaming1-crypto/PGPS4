package com.ggtech.pgps4

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
fun Pgps4TabBar(
    activeSection: String,
    gamesCount: Int,
    padsCount: Int,
    onChangeSection: (String) -> Unit
) {
    val tabs = listOf(
        "games" to "Games ($gamesCount)",
        "patches" to "Patches",
        "graphics" to "Graphics",
        "system" to "System",
        "fex" to "FEX",
        "pad" to "Pad ($padsCount)",
        "gpu" to "GPU",
        "logs" to "Logs"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        tabs.forEach { (id, label) ->
            val selected = activeSection == id
            val bg = if (selected) androidx.compose.ui.graphics.Color(0xFF0066CC)
                     else androidx.compose.ui.graphics.Color(0xFF131B2E)
            val borderCol = if (selected) androidx.compose.ui.graphics.Color(0xFF4DA3FF)
                            else androidx.compose.ui.graphics.Color(0xFF23314D)
            val textCol = if (selected) androidx.compose.ui.graphics.Color.White
                          else androidx.compose.ui.graphics.Color(0xFFA8B8D8)
            Box(
                modifier = Modifier
                    .background(bg, RoundedCornerShape(20.dp))
                    .border(1.dp, borderCol, RoundedCornerShape(20.dp))
                    .clickable { onChangeSection(id) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = textCol,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun GraphicsSettingsTab(context: Context) {
    var thermalProfile by remember { mutableStateOf(GameConfigManager.getThermalProfile(context)) }
    var cfg by remember { mutableStateOf(GameConfigManager.loadConfig(context, "global")) }
    var statusMsg by remember { mutableStateOf("") }
    var drivers by remember { mutableStateOf(GameConfigManager.listTurnipDrivers(context)) }
    var activeDriverId by remember { mutableStateOf(GameConfigManager.getActiveTurnipId(context)) }

    fun update(newCfg: GameConfig, msg: String = "Saved") {
        cfg = newCfg
        GameConfigManager.saveConfig(context, "global", newCfg, saveDisplay = true)
        statusMsg = msg
    }

    fun selectSystemVulkan() {
        context.getSharedPreferences("ggps4_game_configs", Context.MODE_PRIVATE)
            .edit().putString("active_turnip_id", "").apply()
        RuntimeEngine.setDriverMode(context, "system")
        activeDriverId = ""
        (context as? MainActivity)?.inbuiltRefreshTick?.value =
            ((context as? MainActivity)?.inbuiltRefreshTick?.value ?: 0) + 1
        statusMsg = "Driver -> System Vulkan (Adreno Default)"
    }

    fun selectCustomDriver(entry: TurnipDriverEntry) {
        GameConfigManager.setActiveTurnipDriver(context, entry)
        activeDriverId = entry.id
        (context as? MainActivity)?.inbuiltRefreshTick?.value =
            ((context as? MainActivity)?.inbuiltRefreshTick?.value ?: 0) + 1
        statusMsg = "Driver -> ${entry.displayName} (${entry.soFile.name})"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Display & Driver Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Display & Vulkan Driver", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                Text(
                    "All games • Requested ${cfg.internalScreenWidth}x${cfg.internalScreenHeight} | Window ${cfg.windowWidth}x${cfg.windowHeight}",
                    style = MaterialTheme.typography.bodySmall
                )
                var intWText by remember(cfg.internalScreenWidth) { mutableStateOf(cfg.internalScreenWidth.toString()) }
                var intHText by remember(cfg.internalScreenHeight) { mutableStateOf(cfg.internalScreenHeight.toString()) }
                var winWText by remember(cfg.windowWidth) { mutableStateOf(cfg.windowWidth.toString()) }
                var winHText by remember(cfg.windowHeight) { mutableStateOf(cfg.windowHeight.toString()) }

                val applyResFields: () -> Unit = {
                    val iw = intWText.trim().toIntOrNull()?.coerceIn(320, 3840)
                    val ih = intHText.trim().toIntOrNull()?.coerceIn(180, 2160)
                    val ww = winWText.trim().toIntOrNull()?.coerceIn(320, 3840)
                    val wh = winHText.trim().toIntOrNull()?.coerceIn(180, 2160)
                    if (iw != null && ih != null && ww != null && wh != null) {
                        intWText = iw.toString(); intHText = ih.toString()
                        winWText = ww.toString(); winHText = wh.toString()
                        val matched = RuntimeEngine.resolutionOptions.find { it.width == iw && it.height == ih }
                        update(
                            cfg.copy(
                                resLabel = matched?.label ?: "${iw}x${ih}",
                                internalScreenWidth = iw,
                                internalScreenHeight = ih,
                                windowWidth = ww,
                                windowHeight = wh
                            ),
                            "All games • Requested ${iw}x${ih}, Window ${ww}x${wh}"
                        )
                    } else {
                        statusMsg = "Enter valid numbers (Width 320-3840, Height 180-2160)"
                    }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RuntimeEngine.resolutionOptions.forEach { opt ->
                        val active = cfg.internalScreenWidth == opt.width && cfg.internalScreenHeight == opt.height && cfg.windowWidth == opt.width && cfg.windowHeight == opt.height
                        val onPickRes = {
                            intWText = opt.width.toString(); intHText = opt.height.toString()
                            winWText = opt.width.toString(); winHText = opt.height.toString()
                            update(
                                cfg.copy(
                                    resLabel = opt.label,
                                    internalScreenWidth = opt.width,
                                    internalScreenHeight = opt.height,
                                    windowWidth = opt.width,
                                    windowHeight = opt.height
                                ),
                                "Resolution -> ${opt.label} (${opt.width}x${opt.height})"
                            )
                        }
                        if (active) {
                            Button(onClick = onPickRes) { Text("✓ ${opt.label}") }
                        } else {
                            OutlinedButton(onClick = onPickRes) { Text(opt.label) }
                        }
                    }
                }

                Text("Restart the game after changes. Window sets Android output. Internal resolution depends on game and core support.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = intWText,
                        onValueChange = { s -> intWText = s.filter { it.isDigit() }.take(4) },
                        label = { Text("Internal W") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { applyResFields() })
                    )
                    OutlinedTextField(
                        value = intHText,
                        onValueChange = { s -> intHText = s.filter { it.isDigit() }.take(4) },
                        label = { Text("Internal H") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { applyResFields() })
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = winWText,
                        onValueChange = { s -> winWText = s.filter { it.isDigit() }.take(4) },
                        label = { Text("Window W") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { applyResFields() })
                    )
                    OutlinedTextField(
                        value = winHText,
                        onValueChange = { s -> winHText = s.filter { it.isDigit() }.take(4) },
                        label = { Text("Window H") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { applyResFields() })
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = applyResFields, modifier = Modifier.weight(1f)) { Text("APPLY RESOLUTION") }
                    OutlinedButton(
                        onClick = {
                            intWText = "960"; intHText = "540"; winWText = "960"; winHText = "540"
                            update(
                                cfg.copy(resLabel = "540p", internalScreenWidth = 960, internalScreenHeight = 540, windowWidth = 960, windowHeight = 540),
                                "Resolution -> Default (960x540)"
                            )
                        }
                    ) { Text("DEFAULT") }
                }

                Button(onClick = {
                    thermalProfile = "cool"
                    GameConfigManager.setThermalProfile(context, "cool")
                    intWText = "960"; intHText = "540"; winWText = "960"; winHText = "540"
                    update(cfg.copy(resLabel = "540p", internalScreenWidth = 960, internalScreenHeight = 540,
                        windowWidth = 960, windowHeight = 540), "All games: 540p + Cool. Restart game.")
                }) { Text("540p + Cool • All games") }
                OutlinedButton(onClick = {
                    thermalProfile = "compat"
                    GameConfigManager.setThermalProfile(context, "compat")
                    statusMsg = "Compatibility enabled. Restart game."
                }) { Text(if (thermalProfile == "compat") "✓ Compatibility" else "Compatibility") }
                var testMode by remember { mutableStateOf(GameConfigManager.captainChoice(context)) }
                Text("Captain Blood • Test $testMode", fontWeight = FontWeight.Bold)
                Text("Start with B. A/B use accurate readbacks, C/D disable them. A/D copy buffers. Off restores previous settings. Restart after changes.", style = MaterialTheme.typography.bodySmall)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("B", "A", "C", "D", "Off").forEach { mode ->
                        OutlinedButton(onClick = {
                            GameConfigManager.setCaptainChoice(context, mode)
                            testMode = mode
                        }) { Text(if (testMode == mode) "✓ $mode" else mode) }
                    }
                }
                OutlinedButton(onClick = {
                    val report = context.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE)
                        .getString("report", null)
                    if (report != null) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Captain Blood", report))
                    }
                    android.widget.Toast.makeText(context, if (report == null) "No test report" else "Report copied", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("Copy last Captain Blood report") }
                val thermalDesc = when (thermalProfile) {
                    "compat" -> "60 Hz VBlank • No FPS hook or frame generation. FPS may be unavailable. Choose Balanced to restore saved timing."
                    "cool" -> "30 FPS target if supported • Frame generation off"
                    "turbo" -> "Turbo • No PGPS4 FPS cap"
                    else -> "Balanced • No PGPS4 FPS cap"
                }
                Text("Thermal & Efficiency: $thermalDesc", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("cool" to "Cool", "balanced" to "Balanced", "turbo" to "Turbo").forEach { (id, label) ->
                        if (thermalProfile == id) {
                            Button(onClick = {
                                thermalProfile = id
                                GameConfigManager.setThermalProfile(context, id)
                                statusMsg = "Thermal Profile -> $label"
                            }) { Text("✓ $label") }
                        } else {
                            OutlinedButton(onClick = {
                                thermalProfile = id
                                GameConfigManager.setThermalProfile(context, id)
                                statusMsg = "Thermal Profile -> $label"
                            }) { Text(label) }
                        }
                    }
                }

                HorizontalDivider()
                Text(
                    "Packed & Installed Vulkan Drivers (${drivers.size} custom)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                var vkLoaderMode by remember { mutableStateOf(GameConfigManager.getVulkanLoadMechanism(context)) }
                Text(
                    "Driver Loader: ${if (vkLoaderMode == "direct-icd") "Direct-ICD (Bionic, No Hook)" else "AdrenoTools (Trailing / Fix)"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (vkLoaderMode == "adrenotools") {
                        Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("✓ AdrenoTools") }
                        OutlinedButton(
                            onClick = {
                                GameConfigManager.setVulkanLoadMechanism(context, "direct-icd")
                                vkLoaderMode = "direct-icd"
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Direct-ICD") }
                    } else {
                        OutlinedButton(
                            onClick = {
                                GameConfigManager.setVulkanLoadMechanism(context, "adrenotools")
                                vkLoaderMode = "adrenotools"
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("AdrenoTools") }
                        Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("✓ Direct-ICD") }
                    }
                }

                // System Vulkan (Default) Option
                val isSystemActive = activeDriverId.isBlank()
                if (isSystemActive) {
                    Button(
                        onClick = { selectSystemVulkan() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("✓ System Vulkan (Adreno Default)")
                    }
                } else {
                    OutlinedButton(
                        onClick = { selectSystemVulkan() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("System Vulkan (Adreno Default)")
                    }
                }

                // All packed & imported drivers
                if (drivers.isEmpty()) {
                    Text(
                        "No custom drivers found in runtime pool yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    drivers.forEach { entry ->
                        val isSelected = activeDriverId == entry.id
                        if (isSelected) {
                            Button(
                                onClick = { selectCustomDriver(entry) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("✓ ${entry.displayName} (${entry.soFile.name})")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { selectCustomDriver(entry) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${entry.displayName} (${entry.soFile.name})")
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        drivers = GameConfigManager.listTurnipDrivers(context)
                        activeDriverId = GameConfigManager.getActiveTurnipId(context)
                        statusMsg = "Found ${drivers.size} driver(s)"
                    }) {
                        Text("Refresh List")
                    }
                    Button(onClick = { (context as? MainActivity)?.launchTurnipDriverPicker() }) {
                        Text("Import .ZIP")
                    }
                }
            }
        }

        // 2. GPU Accuracy & Glitch Fixes Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("GPU Accuracy & Glitch Fixes", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                val rbLabel = when (cfg.readbacksMode) {
                    1 -> "1 (Fast)"
                    2 -> "2 (Accurate)"
                    else -> "0 (Disabled)"
                }
                Text("Readbacks Mode: $rbLabel (GPU.readbacks_mode)", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "Off (0)", 1 to "Fast (1)", 2 to "Accurate (2)").forEach { (m, lbl) ->
                        if (cfg.readbacksMode == m) {
                            Button(onClick = { update(cfg.copy(readbacksMode = m, readbacks = m > 0), "Readbacks Mode -> $lbl") }) { Text("✓ $lbl") }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(readbacksMode = m, readbacks = m > 0), "Readbacks Mode -> $lbl") }) { Text(lbl) }
                        }
                    }
                }
                SettingSwitchRow(
                    title = "Readback Linear Images",
                    subtitle = "GPU.readback_linear_images_enabled — fixes missing textures/lighting in some games",
                    checked = cfg.readbackLinearImages,
                    onCheckedChange = { update(cfg.copy(readbackLinearImages = it), "Readback Linear Images: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "Copy GPU Buffers",
                    subtitle = "Syncs GPU vertex/texture buffers (reduces grey blocks)",
                    checked = cfg.copyGPUBuffers,
                    onCheckedChange = { update(cfg.copy(copyGPUBuffers = it), "Copy GPU Buffers: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "Null GPU (Debug)",
                    subtitle = "Disables rendering to test CPU/boot speed only",
                    checked = cfg.nullGpu,
                    onCheckedChange = { update(cfg.copy(nullGpu = it), "Null GPU: ${if (it) "ON" else "OFF"}") }
                )

                var fpsOverlayOn by remember { mutableStateOf(GameConfigManager.isFpsOverlayEnabled(context)) }
                SettingSwitchRow(
                    title = "Real-Time FPS Counter",
                    subtitle = "Show live Vulkan FPS & frametime HUD in-game",
                    checked = fpsOverlayOn,
                    onCheckedChange = {
                        fpsOverlayOn = it
                        GameConfigManager.setFpsOverlayEnabled(context, it)
                        statusMsg = "Real-Time FPS HUD: ${if (it) "ON" else "OFF"}"
                    }
                )

                var vblankInput by remember(thermalProfile) {
                    mutableStateOf(GameConfigManager.getEffectiveVblankFrequency(context, "global").toString())
                }
                var activeVblank by remember(thermalProfile) {
                    mutableStateOf(GameConfigManager.getEffectiveVblankFrequency(context, "global"))
                }
                val applyVblank: () -> Unit = {
                    val parsed = vblankInput.trim().toIntOrNull()
                    if (parsed != null && parsed in 10..240) {
                        val saved = GameConfigManager.setVblankFrequency(context, "global", parsed)
                        activeVblank = saved
                        vblankInput = saved.toString()
                        update(cfg, "GPU.vblank_frequency -> $saved (Applied)")
                    } else {
                        update(cfg, "Enter valid Vblank Frequency (10 - 240)")
                    }
                }
                Text(
                    "Vblank Frequency",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "GPU.vblank_frequency • Controls shadPS4 vblank frequency (Active: $activeVblank)",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = vblankInput, enabled = thermalProfile != "compat",
                        onValueChange = { raw -> vblankInput = raw.filter { it.isDigit() }.take(3) },
                        singleLine = true,
                        placeholder = { Text("60") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { applyVblank() }
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Button(enabled = thermalProfile != "compat", onClick = applyVblank) {
                        Text("APPLY")
                    }
                }

                var fgMode by remember(thermalProfile) { mutableStateOf(GameConfigManager.getEffectiveFrameGenMode(context, "global")) }
                Text(
                    "Frame Generation (ZeroFG): ${GameConfigManager.frameGenLabel(fgMode)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    if (thermalProfile in listOf("cool", "compat")) "Disabled by current profile" else "Restart the game to apply",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("off" to "OFF", "2x" to "2x Fast", "2x_hq" to "2x HQ").forEach { (modeVal, label) ->
                        val onPick: () -> Unit = {
                            fgMode = modeVal
                            GameConfigManager.setFrameGenMode(context, "global", modeVal)
                            statusMsg = "ZeroFG -> $label"
                        }
                        if (fgMode == modeVal) {
                            Button(enabled = thermalProfile !in listOf("cool", "compat"), onClick = onPick) { Text(label) }
                        } else {
                            OutlinedButton(enabled = thermalProfile !in listOf("cool", "compat"), onClick = onPick) { Text(label) }
                        }
                    }
                }

            }
        }

        // 3. Game Patches & Presets Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Vulkan Cache, Scaling & Shaders (Real)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                Text("Present Mode: ${cfg.presentMode} (GPU.present_mode + WSI)", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Auto", "Fifo", "Mailbox", "Immediate", "FifoRelaxed").forEach { pm ->
                        if (cfg.presentMode == pm) {
                            Button(onClick = { update(cfg.copy(presentMode = pm), "Present Mode -> $pm") }) { Text("✓ $pm") }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(presentMode = pm), "Present Mode -> $pm") }) { Text(pm) }
                        }
                    }
                }

                Text("Display Mode: ${cfg.displayMode} (GPU.display_mode)", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Fit", "Stretch", "Crop").forEach { dm ->
                        if (cfg.displayMode == dm) {
                            Button(onClick = { update(cfg.copy(displayMode = dm), "Display -> $dm") }) { Text("✓ $dm") }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(displayMode = dm), "Display -> $dm") }) { Text(dm) }
                        }
                    }
                }

                SettingSwitchRow(
                    title = "Vulkan Pipeline Cache",
                    subtitle = "Caches compiled shaders to disk (reduces stutter & heat)",
                    checked = cfg.pipelineCache,
                    onCheckedChange = { update(cfg.copy(pipelineCache = it), "Pipeline Cache: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "FP16 Relaxed Precision",
                    subtitle = "GPU.fs_relaxed_precision — faster & cooler on Adreno GPU",
                    checked = cfg.fsRelaxedPrecision,
                    onCheckedChange = { update(cfg.copy(fsRelaxedPrecision = it), "FP16 Shaders: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "FSR Upscaling",
                    subtitle = "GPU.fsr_enabled — AMD FidelityFX upscaler",
                    checked = cfg.fsrEnabled,
                    onCheckedChange = { update(cfg.copy(fsrEnabled = it), "FSR: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "RCAS Sharpening",
                    subtitle = "GPU.rcas_enabled — OFF saves extra GPU heat per frame",
                    checked = cfg.rcasEnabled,
                    onCheckedChange = { update(cfg.copy(rcasEnabled = it), "RCAS: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "Direct Memory Access (DMA)",
                    subtitle = "GPU.direct_memory_access_enabled — accuracy for some games",
                    checked = cfg.directMemoryAccess,
                    onCheckedChange = { update(cfg.copy(directMemoryAccess = it), "GPU DMA: ${if (it) "ON" else "OFF"}") }
                )

                var rcasAttText by remember(cfg.rcasAttenuation) { mutableStateOf(cfg.rcasAttenuation.toString()) }
                val applyRcasAtt: () -> Unit = {
                    val v = rcasAttText.trim().toIntOrNull()?.coerceIn(0, 1000)
                    if (v != null) {
                        rcasAttText = v.toString()
                        update(cfg.copy(rcasAttenuation = v), "RCAS Attenuation -> $v")
                    } else {
                        statusMsg = "Enter valid RCAS Attenuation (0 - 1000)"
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = rcasAttText,
                        onValueChange = { s -> rcasAttText = s.filter { it.isDigit() }.take(4) },
                        label = { Text("RCAS Attenuation (0-1000)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { applyRcasAtt() })
                    )
                    Button(onClick = applyRcasAtt) { Text("APPLY") }
                }

                SettingSwitchRow(
                    title = "Full Screen",
                    subtitle = "GPU.full_screen",
                    checked = cfg.fullScreen,
                    onCheckedChange = { update(cfg.copy(fullScreen = it), "Full Screen: ${if (it) "ON" else "OFF"}") }
                )
                Text("Full Screen Mode: ${cfg.fullScreenMode} (GPU.full_screen_mode)", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Windowed", "Fullscreen", "Borderless").forEach { fm ->
                        if (cfg.fullScreenMode == fm) {
                            Button(onClick = { update(cfg.copy(fullScreenMode = fm), "Full Screen Mode -> $fm") }) { Text("✓ $fm") }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(fullScreenMode = fm), "Full Screen Mode -> $fm") }) { Text(fm) }
                        }
                    }
                }
                SettingSwitchRow(
                    title = "HDR Allowed",
                    subtitle = "GPU.hdr_allowed",
                    checked = cfg.hdrAllowed,
                    onCheckedChange = { update(cfg.copy(hdrAllowed = it), "HDR Allowed: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "Patch Shaders",
                    subtitle = "GPU.patch_shaders — apply shader patches when present",
                    checked = cfg.patchShaders,
                    onCheckedChange = { update(cfg.copy(patchShaders = it), "Patch Shaders: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "Dump Shaders",
                    subtitle = "GPU.dump_shaders — debug only (slower when ON)",
                    checked = cfg.dumpShaders,
                    onCheckedChange = { update(cfg.copy(dumpShaders = it), "Dump Shaders: ${if (it) "ON" else "OFF"}") }
                )

                Text(
                    "Note: Game-specific XML patches (60 FPS, Motion Blur, 540p/720p) are in the Patches tab.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Button(
                    onClick = {
                        val gowCfg = cfg.copy(
                            readbacks = true,
                            readbacksMode = 1,
                            readbackLinearImages = true,
                            copyGPUBuffers = true,
                            nullGpu = false,
                            pipelineCache = true,
                            fsRelaxedPrecision = true
                        )
                        update(gowCfg, "Applied God of War III Glitch-Fix Preset")
                    }
                ) {
                    Text("Apply God of War III Glitch-Fix Preset")
                }
            }
        }

        if (statusMsg.isNotEmpty()) {
            Text(text = "Status: $statusMsg", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
fun AudioSystemSettingsTab(context: Context) {
    var cfg by remember { mutableStateOf(GameConfigManager.loadConfig(context, "global")) }
    var statusMsg by remember { mutableStateOf("") }

    fun update(newCfg: GameConfig, msg: String = "Saved") {
        cfg = newCfg
        GameConfigManager.saveConfig(context, "global", newCfg)
        statusMsg = msg
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Audio Settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Audio Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Backend: ${cfg.audioBackend}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("SDL", "OpenAL", "None").forEach { backend ->
                        if (cfg.audioBackend == backend) {
                            Button(onClick = { update(cfg.copy(audioBackend = backend), "Audio -> $backend") }) { Text(backend) }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(audioBackend = backend), "Audio -> $backend") }) { Text(backend) }
                        }
                    }
                }
            }
        }

        // 2. System & Runtime Settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("System & Runtime", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Engine: Direct Android Bionic (shadPS4 + FEXCore)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                SettingSwitchRow(
                    title = "PS4 Pro (Neo) Mode",
                    subtitle = "General.neo_mode — spoof PS4 Pro hardware",
                    checked = cfg.isNeoMode,
                    onCheckedChange = { update(cfg.copy(isNeoMode = it), "Neo Mode: ${if (it) "ON" else "OFF"}") }
                )

                SettingSwitchRow(
                    title = "Big-Core CPU Affinity",
                    subtitle = "General.big_core_affinity — pin main threads to prime cores",
                    checked = cfg.bigCoreAffinity,
                    onCheckedChange = { update(cfg.copy(bigCoreAffinity = it), "Big-Core Affinity: ${if (it) "ON" else "OFF"}") }
                )

                SettingSwitchRow(
                    title = "PS4 DevKit Mode",
                    subtitle = "Spoof DevKit console environment",
                    checked = cfg.isDevKit,
                    onCheckedChange = { update(cfg.copy(isDevKit = it)) }
                )

                var mainLogOn by remember { mutableStateOf(GameConfigManager.isMainSystemLogEnabled(context)) }
                SettingSwitchRow(
                    title = "Main System Log (Full)",
                    subtitle = "Capture full boot/kernel/audio/FEX/GPU logs (OFF = 0% CPU load)",
                    checked = mainLogOn,
                    onCheckedChange = {
                        mainLogOn = it
                        GameConfigManager.setMainSystemLogEnabled(context, it)
                        statusMsg = if (it) "Main System Log: ON" else "Main System Log: OFF (0% CPU)"
                    }
                )

                var gpuLogOn by remember { mutableStateOf(GameConfigManager.isGpuDriverLogEnabled(context)) }
                SettingSwitchRow(
                    title = "In-Game GPU & Driver Log",
                    subtitle = "Sidebar filter: Vulkan, Turnip driver, shader stutter & ZeroFG only",
                    checked = gpuLogOn,
                    onCheckedChange = {
                        gpuLogOn = it
                        GameConfigManager.setGpuDriverLogEnabled(context, it)
                        statusMsg = if (it) "GPU/Driver Log: ON" else "GPU/Driver Log: OFF (0% CPU)"
                    }
                )

                Text("Log Mode: ${cfg.logType}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("sync", "async").forEach { lt ->
                        if (cfg.logType == lt) {
                            Button(onClick = { update(cfg.copy(logType = lt), "Log -> $lt") }) { Text(lt.uppercase()) }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(logType = lt), "Log -> $lt") }) { Text(lt.uppercase()) }
                        }
                    }
                }
            }
        }

        // 3. FEXCore CPU / JIT Tuning (Real)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("FEXCore CPU / JIT Tuning (Real)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                SettingSwitchRow(
                    title = "FEX TSO Memory Ordering",
                    subtitle = "FEX_TSOENABLED — ON = max stability, OFF = faster/cooler CPU (may crash some games)",
                    checked = cfg.fexTso,
                    onCheckedChange = { update(cfg.copy(fexTso = it), "FEX TSO: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "FEX Multiblock JIT",
                    subtitle = "FEX_MULTIBLOCK — links JIT blocks for higher FPS",
                    checked = cfg.fexMultiblock,
                    onCheckedChange = { update(cfg.copy(fexMultiblock = it), "FEX Multiblock: ${if (it) "ON" else "OFF"}") }
                )
                SettingSwitchRow(
                    title = "FEX Fast x87 Precision",
                    subtitle = "FEX_X87REDUCEDPRECISION — faster x87 math on ARM64",
                    checked = cfg.fexX87Reduced,
                    onCheckedChange = { update(cfg.copy(fexX87Reduced = it), "FEX Fast x87: ${if (it) "ON" else "OFF"}") }
                )

                val maxInstLabel = if (cfg.fexMaxInst == 0) "Auto (Thermal)" else cfg.fexMaxInst.toString()
                Text("FEX MaxInst: $maxInstLabel (lower = cooler CPU)", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "Auto", 1500 to "1500", 2000 to "2000", 2500 to "2500", 5000 to "5000").forEach { (v, lbl) ->
                        if (cfg.fexMaxInst == v) {
                            Button(onClick = { update(cfg.copy(fexMaxInst = v), "FEX MaxInst -> $lbl") }) { Text("✓ $lbl") }
                        } else {
                            OutlinedButton(onClick = { update(cfg.copy(fexMaxInst = v), "FEX MaxInst -> $lbl") }) { Text(lbl) }
                        }
                    }
                }
            }
        }

        if (statusMsg.isNotEmpty()) {
            Text(text = "Status: $statusMsg", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}


@Composable
fun PatchesSettingsTab(context: Context) {
    val mainAct = context as? MainActivity
    val refreshTick = mainAct?.inbuiltRefreshTick?.value ?: 0
    var games by remember(refreshTick) { mutableStateOf(XmlPatchManager.listAvailableGames(context)) }
    var selectedTitleId by remember(refreshTick) { mutableStateOf(XmlPatchManager.getSelectedTitleId(context)) }
    var searchQuery by remember { mutableStateOf("") }
    var patches by remember(refreshTick, selectedTitleId) {
        mutableStateOf(XmlPatchManager.loadPatchesForGame(context, selectedTitleId))
    }
    var presets by remember(refreshTick, selectedTitleId) {
        mutableStateOf(XmlPatchManager.loadPresetsForGame(context, selectedTitleId))
    }
    var isCustom by remember(refreshTick, selectedTitleId) {
        mutableStateOf(XmlPatchManager.isUsingCustomXml(context, selectedTitleId))
    }
    var updateStatus by remember(refreshTick, selectedTitleId) {
        mutableStateOf(XmlPatchManager.getInstalledUpdateStatus(selectedTitleId))
    }
    var statusMsg by remember { mutableStateOf("") }

    val selectedGame = games.firstOrNull { it.titleId == selectedTitleId }
    val filteredGames = remember(games, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) games.take(18)
        else games.filter { it.title.lowercase().contains(q) || it.titleId.lowercase().contains(q) }.take(25)
    }
    val enabledCount = patches.count { it.isEnabled }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Game-Specific XML Patches (${games.size} Games)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Active: ${selectedGame?.title ?: selectedTitleId} ($selectedTitleId) | $enabledCount/${patches.size} ON | ${if (isCustom) "Custom XML" else "Official --patch-session"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    updateStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Search game or CUSA ID (e.g. CUSA01715, Bloodborne)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    filteredGames.forEach { g ->
                        val active = g.titleId == selectedTitleId
                        val label = buildString {
                            if (g.isInstalledOnDevice) append("* ")
                            append(g.titleId)
                            append(" ")
                            append(g.title.take(18))
                        }
                        if (active) {
                            Button(onClick = {}) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                XmlPatchManager.setSelectedTitleId(context, g.titleId)
                                selectedTitleId = g.titleId
                                statusMsg = "Selected ${g.title} (${g.titleId})"
                            }) { Text(label) }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            patches = XmlPatchManager.applyMaxFpsHeavyEffectsOff(context, selectedTitleId, include540p = false)
                            statusMsg = "Max FPS ON: Disabled Motion Blur, Bloom, DoF, SSAO, Shadows + 720p"
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Max FPS (720p)")
                    }
                    Button(
                        onClick = {
                            patches = XmlPatchManager.applyMaxFpsHeavyEffectsOff(context, selectedTitleId, include540p = true)
                            statusMsg = "Ultra Boost ON: Heavy Effects OFF + 540p"
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("540p Boost")
                    }
                }

                if (presets.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        presets.forEach { pr ->
                            OutlinedButton(onClick = {
                                patches = XmlPatchManager.applyOfficialPreset(context, selectedTitleId, pr)
                                isCustom = false
                                statusMsg = "Applied Official Preset: ${pr.name} (${pr.patchIds.size} patches)"
                            }) {
                                Text(pr.name.take(26))
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { mainAct?.launchCustomXmlPatchPicker() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Upload .XML")
                    }
                    OutlinedButton(
                        onClick = { mainAct?.launchUpdatePatchZipPicker() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Update .ZIP")
                    }
                    OutlinedButton(
                        onClick = {
                            patches = XmlPatchManager.disableAllForGame(context, selectedTitleId)
                            statusMsg = "All patches OFF for $selectedTitleId"
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("All OFF")
                    }
                }

                if (isCustom) {
                    OutlinedButton(
                        onClick = {
                            XmlPatchManager.clearCustomXml(context, selectedTitleId)
                            isCustom = false
                            patches = XmlPatchManager.loadPatchesForGame(context, selectedTitleId)
                            statusMsg = "Switched back to Official Repository for $selectedTitleId"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Remove Custom XML & Use Official Repo")
                    }
                }

                if (statusMsg.isNotEmpty()) {
                    Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (patches.isEmpty()) {
                    Text(
                        "No XML patches found for $selectedTitleId. Tap 'Upload .XML' to import a shadPS4/GoldHEN patch file.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    patches.forEach { entry ->
                        SettingSwitchRow(
                            title = entry.name,
                            subtitle = buildString {
                                if (entry.category.isNotBlank()) append("[${entry.category}] ")
                                append("AppVer ${entry.appVer.ifBlank { "any" }}")
                                if (entry.author.isNotBlank()) append(" | by ${entry.author}")
                            },
                            checked = entry.isEnabled,
                            onCheckedChange = { checked ->
                                val key = entry.id.ifBlank { entry.name }
                                patches = XmlPatchManager.setPatchEnabledForGame(context, selectedTitleId, key, checked)
                                statusMsg = "${entry.name} -> ${if (checked) "ON" else "OFF"}"
                            }
                        )
                    }
                }
            }
        }
    }
}


@Composable
fun MainLogsTab(
    context: Context,
    lastProbeSummary: String,
    fexDirPath: String,
    fexStderrLogText: String,
    fullProbeLog: String,
    preflightReportText: String,
    logMode: String,
    onLogModeChange: (String) -> Unit,
    onExportPreflightClick: () -> Unit,
    onSnapshotClick: () -> Unit,
    onClearLogsClick: () -> Unit
) {
    var mainLogOn by remember { mutableStateOf(GameConfigManager.isMainSystemLogEnabled(context)) }
    var gpuLogOn by remember { mutableStateOf(GameConfigManager.isGpuDriverLogEnabled(context)) }
    var refreshTick by remember { mutableStateOf(0) }

    val activeLogText = remember(logMode, refreshTick, mainLogOn, gpuLogOn, preflightReportText, fexStderrLogText, fullProbeLog) {
        when (logMode) {
            "system" -> GameBootManager.getMainSystemLogText()
            "gpu" -> GameBootManager.getGpuDriverLogText()
            "preflight" -> preflightReportText
            "stderr" -> fexStderrLogText
            else -> fullProbeLog
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Dual Logging Controls (Zero-CPU when OFF)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                SettingSwitchRow(
                    title = "1. Main System Log (Full)",
                    subtitle = "Captures everything (Boot, Kernel, FS, Audio, FEX, GPU) + last_session.log",
                    checked = mainLogOn,
                    onCheckedChange = {
                        mainLogOn = it
                        GameConfigManager.setMainSystemLogEnabled(context, it)
                        refreshTick++
                    }
                )
                SettingSwitchRow(
                    title = "2. In-Game GPU & Driver Log",
                    subtitle = "Sidebar only: Vulkan, Turnip/Adreno driver, shader stutter, readback & ZeroFG",
                    checked = gpuLogOn,
                    onCheckedChange = {
                        gpuLogOn = it
                        GameConfigManager.setGpuDriverLogEnabled(context, it)
                        refreshTick++
                    }
                )
                if (mainLogOn || gpuLogOn) {
                    OutlinedButton(
                        onClick = {
                            mainLogOn = false
                            gpuLogOn = false
                            GameConfigManager.setMainSystemLogEnabled(context, false)
                            GameConfigManager.setGpuDriverLogEnabled(context, false)
                            refreshTick++
                            android.widget.Toast.makeText(context, "All logs OFF (0% CPU load)", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Turn OFF Both Logs (Zero CPU Load)")
                    }
                }
            }
        }

        Text(text = "Last Probe: $lastProbeSummary | Log Dir: $fexDirPath/logs", style = MaterialTheme.typography.bodySmall)

        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (logMode == "system") {
                Button(onClick = { onLogModeChange("system"); refreshTick++ }) { Text("Main System") }
            } else {
                OutlinedButton(onClick = { onLogModeChange("system"); refreshTick++ }) { Text("Main System") }
            }
            if (logMode == "gpu") {
                Button(onClick = { onLogModeChange("gpu"); refreshTick++ }) { Text("GPU / Driver") }
            } else {
                OutlinedButton(onClick = { onLogModeChange("gpu"); refreshTick++ }) { Text("GPU / Driver") }
            }
            OutlinedButton(onClick = { onLogModeChange("preflight"); onExportPreflightClick() }) { Text("Preflight") }
            OutlinedButton(onClick = { onLogModeChange("probe"); onSnapshotClick() }) { Text("Snapshot") }
            OutlinedButton(onClick = { onLogModeChange(if (logMode == "stderr") "probe" else "stderr") }) {
                Text(if (logMode == "stderr") "Probe Log" else "FEX_LOG")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { refreshTick++ }) { Text("Refresh") }
            Button(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PGPS4 Log", activeLogText))
                android.widget.Toast.makeText(context, "Log copied!", android.widget.Toast.LENGTH_SHORT).show()
            }) { Text("Copy") }
            OutlinedButton(onClick = {
                GameBootManager.clearMainSystemLogs()
                GameBootManager.clearGpuDriverLogs()
                onClearLogsClick()
                refreshTick++
            }) { Text("Clear All") }
        }

        Text(text = activeLogText, style = MaterialTheme.typography.bodySmall)
    }
}
