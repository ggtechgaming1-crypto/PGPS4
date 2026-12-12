package com.ggtech.pgps4

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class XKeycode {
    KEY_A, KEY_B, KEY_C, KEY_D, KEY_DOWN, KEY_E, KEY_ENTER, KEY_F12,
    KEY_I, KEY_J, KEY_K, KEY_L, KEY_LEFT, KEY_M, KEY_N, KEY_O, KEY_Q,
    KEY_RIGHT, KEY_S, KEY_SPACE, KEY_U, KEY_UP, KEY_V, KEY_W, KEY_X
}


data class ControllerConfig(
    val enabled: Boolean = true,
    val opacity: Float = 0.78f,
    val scale: Float = 1.0f,
    val showAnalogSticks: Boolean = true,
    val hapticsEnabled: Boolean = true
)

data class ButtonTransform(
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scale: Float = 1.0f
)

data class ComboButtonSpec(
    val id: String,
    val label: String,
    val keys: List<String>,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scale: Float = 1.0f
)

private val PadSurface = Color(0x42D8ECFF)
private val PadPressed = Color(0x997DD3FC)
private val PadBorder = Color(0xCCF0F9FF)
private val PadSelectedBorder = Color(0xFF4ADE80)
private val PadText = Color(0xFFF8FAFC)
private val PsTriangleColor = Color(0xFF4ADE80)
private val PsCircleColor = Color(0xFFFB7185)
private val PsCrossColor = Color(0xFF93C5FD)
private val PsSquareColor = Color(0xFFF0ABFC)

private val ComboKeyCatalog: List<Pair<String, XKeycode>> = listOf(
    "L1" to XKeycode.KEY_Q,
    "L2" to XKeycode.KEY_E,
    "L3" to XKeycode.KEY_X,
    "R1" to XKeycode.KEY_U,
    "R2" to XKeycode.KEY_O,
    "R3" to XKeycode.KEY_M,
    "△" to XKeycode.KEY_C,
    "○" to XKeycode.KEY_B,
    "✕" to XKeycode.KEY_N,
    "□" to XKeycode.KEY_V,
    "▲" to XKeycode.KEY_UP,
    "▼" to XKeycode.KEY_DOWN,
    "◀" to XKeycode.KEY_LEFT,
    "▶" to XKeycode.KEY_RIGHT,
    "OPTIONS" to XKeycode.KEY_ENTER,
    "TOUCHPAD" to XKeycode.KEY_SPACE,
    "SHARE" to XKeycode.KEY_F12
)

private val ComboKeyMap: Map<String, XKeycode> = ComboKeyCatalog.toMap()

object ControllerLayoutStore {
    private const val PREF_NAME = "ggps4_ctrl_layout"
    private const val KEY_TRANSFORMS = "transforms_json"
    private const val KEY_COMBOS = "combos_json"

    fun loadTransforms(context: Context): Map<String, ButtonTransform> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TRANSFORMS, null) ?: return emptyMap()
        val out = mutableMapOf<String, ButtonTransform>()
        try {
            val obj = JSONObject(raw)
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optJSONObject(k) ?: continue
                out[k] = ButtonTransform(
                    offsetX = v.optDouble("x", 0.0).toFloat(),
                    offsetY = v.optDouble("y", 0.0).toFloat(),
                    scale = v.optDouble("s", 1.0).toFloat().coerceIn(0.6f, 1.8f)
                )
            }
        } catch (_: Exception) {}
        return out
    }

    fun saveTransforms(context: Context, map: Map<String, ButtonTransform>) {
        val obj = JSONObject()
        map.forEach { (k, v) ->
            val item = JSONObject()
            item.put("x", v.offsetX.toDouble())
            item.put("y", v.offsetY.toDouble())
            item.put("s", v.scale.toDouble())
            obj.put(k, item)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_TRANSFORMS, obj.toString()).apply()
    }

    fun loadCombos(context: Context): List<ComboButtonSpec> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COMBOS, null) ?: return emptyList()
        val out = mutableListOf<ComboButtonSpec>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val keysArr = o.optJSONArray("keys") ?: continue
                val keys = mutableListOf<String>()
                for (j in 0 until keysArr.length()) {
                    val kn = keysArr.optString(j)
                    if (kn.isNotBlank()) keys.add(kn)
                }
                if (keys.isEmpty()) continue
                out.add(
                    ComboButtonSpec(
                        id = o.optString("id", "combo_$i"),
                        label = o.optString("label", keys.joinToString("+")),
                        keys = keys,
                        offsetX = o.optDouble("x", 0.0).toFloat(),
                        offsetY = o.optDouble("y", 0.0).toFloat(),
                        scale = o.optDouble("s", 1.0).toFloat().coerceIn(0.6f, 1.8f)
                    )
                )
            }
        } catch (_: Exception) {}
        return out
    }

    fun saveCombos(context: Context, list: List<ComboButtonSpec>) {
        val arr = JSONArray()
        list.forEach { c ->
            val o = JSONObject()
            o.put("id", c.id)
            o.put("label", c.label)
            val ka = JSONArray()
            c.keys.forEach { ka.put(it) }
            o.put("keys", ka)
            o.put("x", c.offsetX.toDouble())
            o.put("y", c.offsetY.toDouble())
            o.put("s", c.scale.toDouble())
            arr.put(o)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_COMBOS, arr.toString()).apply()
    }

    fun resetAll(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

@Composable
fun BachataOnScreenController(
    config: ControllerConfig,
    isEditMode: Boolean = false,
    onExitEditMode: () -> Unit = {},
    onKeyChange: (XKeycode, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val activeKeyRefs = remember { mutableMapOf<XKeycode, Int>() }

    var transforms by remember { mutableStateOf(ControllerLayoutStore.loadTransforms(context)) }
    var combos by remember { mutableStateOf(ControllerLayoutStore.loadCombos(context)) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var showAddComboDialog by remember { mutableStateOf(false) }

    fun dispatchKey(key: XKeycode, pressed: Boolean) {
        if (isEditMode) return
        val cur = activeKeyRefs[key] ?: 0
        if (pressed) {
            activeKeyRefs[key] = cur + 1
            if (cur == 0) onKeyChange(key, true)
        } else {
            val next = (cur - 1).coerceAtLeast(0)
            if (next == 0) {
                activeKeyRefs.remove(key)
                if (cur > 0) onKeyChange(key, false)
            } else {
                activeKeyRefs[key] = next
            }
        }
    }

    DisposableEffect(isEditMode) {
        if (isEditMode) {
            activeKeyRefs.keys.toList().forEach { onKeyChange(it, false) }
            activeKeyRefs.clear()
        }
        onDispose {
            activeKeyRefs.keys.toList().forEach { onKeyChange(it, false) }
            activeKeyRefs.clear()
        }
    }

    fun getTransform(id: String): ButtonTransform = transforms[id] ?: ButtonTransform()

    fun moveButton(id: String, dxPx: Float, dyPx: Float) {
        val dxDp = with(density) { dxPx.toDp().value }
        val dyDp = with(density) { dyPx.toDp().value }
        val comboIdx = combos.indexOfFirst { it.id == id }
        if (comboIdx >= 0) {
            val old = combos[comboIdx]
            val updated = combos.toMutableList()
            updated[comboIdx] = old.copy(offsetX = old.offsetX + dxDp, offsetY = old.offsetY + dyDp)
            combos = updated
            ControllerLayoutStore.saveCombos(context, updated)
        } else {
            val old = getTransform(id)
            val updated = transforms.toMutableMap()
            updated[id] = old.copy(offsetX = old.offsetX + dxDp, offsetY = old.offsetY + dyDp)
            transforms = updated
            ControllerLayoutStore.saveTransforms(context, updated)
        }
    }

    fun getSelectedScale(id: String): Float {
        val c = combos.firstOrNull { it.id == id }
        return c?.scale ?: getTransform(id).scale
    }

    fun setSelectedScale(id: String, newScale: Float) {
        val clamped = newScale.coerceIn(0.6f, 1.8f)
        val comboIdx = combos.indexOfFirst { it.id == id }
        if (comboIdx >= 0) {
            val updated = combos.toMutableList()
            updated[comboIdx] = updated[comboIdx].copy(scale = clamped)
            combos = updated
            ControllerLayoutStore.saveCombos(context, updated)
        } else {
            val old = getTransform(id)
            val updated = transforms.toMutableMap()
            updated[id] = old.copy(scale = clamped)
            transforms = updated
            ControllerLayoutStore.saveTransforms(context, updated)
        }
    }

    val globalScale = config.scale.coerceIn(0.75f, 1.3f)

    @Composable
    fun BoxScope.EditableSlot(
        id: String,
        alignment: Alignment,
        basePadding: PaddingValues = PaddingValues(0.dp),
        content: @Composable (itemScale: Float, isSelected: Boolean) -> Unit
    ) {
        val comboSpec = combos.firstOrNull { it.id == id }
        val tr = if (comboSpec != null) {
            ButtonTransform(comboSpec.offsetX, comboSpec.offsetY, comboSpec.scale)
        } else {
            getTransform(id)
        }
        val isSel = isEditMode && selectedId == id
        val oxPx = with(density) { tr.offsetX.dp.roundToPx() }
        val oyPx = with(density) { tr.offsetY.dp.roundToPx() }

        Box(
            modifier = Modifier
                .align(alignment)
                .padding(basePadding)
                .offset { IntOffset(oxPx, oyPx) }
                .then(
                    if (isEditMode) {
                        Modifier
                            .pointerInput(id) {
                                detectDragGestures(
                                    onDragStart = { selectedId = id },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        moveButton(id, dragAmount.x, dragAmount.y)
                                    }
                                )
                            }
                            .clickable { selectedId = id }
                    } else Modifier
                )
        ) {
            content(globalScale * tr.scale, isSel)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .displayCutoutPadding()
            .alpha(if (isEditMode) 0.96f else config.opacity.coerceIn(0.2f, 1.0f))
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        // TOP-LEFT: L2, L1
        // DUAL DYNAMIC FLOATING ANALOGS (Left half = L Stick, Right half = R Stick; visible only on touch)
        if (config.showAnalogSticks && !isEditMode) {
            Row(modifier = Modifier.fillMaxSize()) {
                DynamicFloatingAnalogZone(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    upKey = XKeycode.KEY_W,
                    downKey = XKeycode.KEY_S,
                    leftKey = XKeycode.KEY_A,
                    rightKey = XKeycode.KEY_D,
                    accentColor = Color(0xFFE0F2FE),
                    hapticsEnabled = config.hapticsEnabled,
                    onKey = ::dispatchKey
                )
                DynamicFloatingAnalogZone(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    upKey = XKeycode.KEY_I,
                    downKey = XKeycode.KEY_K,
                    leftKey = XKeycode.KEY_J,
                    rightKey = XKeycode.KEY_L,
                    accentColor = Color(0xFFBAE6FD),
                    hapticsEnabled = config.hapticsEnabled,
                    onKey = ::dispatchKey
                )
            }
        }

        EditableSlot("L1", Alignment.TopStart, PaddingValues(top = 6.dp, start = 76.dp)) { s, sel ->
            Ds4PillButton("L1", (94f * s).dp, (42f * s).dp, listOf(XKeycode.KEY_Q), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        EditableSlot("L2", Alignment.TopStart, PaddingValues(top = 56.dp, start = 12.dp)) { s, sel ->
            Ds4PillButton("L2", (82f * s).dp, (38f * s).dp, listOf(XKeycode.KEY_E), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }

        // TOP-RIGHT: R2, R1
        EditableSlot("R1", Alignment.TopEnd, PaddingValues(top = 6.dp, end = 76.dp)) { s, sel ->
            Ds4PillButton("R1", (94f * s).dp, (42f * s).dp, listOf(XKeycode.KEY_U), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        EditableSlot("R2", Alignment.TopEnd, PaddingValues(top = 56.dp, end = 12.dp)) { s, sel ->
            Ds4PillButton("R2", (82f * s).dp, (38f * s).dp, listOf(XKeycode.KEY_O), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }

        // TOP-CENTER: SHARE | TOUCHPAD | OPTIONS
        EditableSlot("SHARE", Alignment.BottomCenter, PaddingValues(bottom = 4.dp, end = 148.dp)) { s, sel ->
            Ds4PillButton("SHARE", (56f * s).dp, (26f * s).dp, listOf(XKeycode.KEY_F12), config.hapticsEnabled, isEditMode, sel, ::dispatchKey, 9.5f)
        }
        EditableSlot("TOUCHPAD", Alignment.BottomCenter, PaddingValues(bottom = 4.dp)) { s, sel ->
            Ds4PillButton("TOUCHPAD", (82f * s).dp, (26f * s).dp, listOf(XKeycode.KEY_SPACE), config.hapticsEnabled, isEditMode, sel, ::dispatchKey, 9.5f)
        }
        EditableSlot("OPTIONS", Alignment.BottomCenter, PaddingValues(bottom = 4.dp, start = 148.dp)) { s, sel ->
            Ds4PillButton("OPTIONS", (60f * s).dp, (26f * s).dp, listOf(XKeycode.KEY_ENTER), config.hapticsEnabled, isEditMode, sel, ::dispatchKey, 9.5f)
        }

        // BOTTOM-LEFT: D-PAD + L3 + LEFT ANALOG
        EditableSlot("DPAD", Alignment.BottomStart, PaddingValues(bottom = 6.dp, start = 4.dp)) { s, sel ->
            DualShockDPad((124f * s).dp, config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        if (config.showAnalogSticks) {
            EditableSlot("L3", Alignment.BottomStart, PaddingValues(bottom = 8.dp, start = 10.dp)) { s, sel ->
                Ds4CircleButton("L3", (36f * s).dp, Color(0xFF38BDF8), 11f, listOf(XKeycode.KEY_X), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
            }

        }

        // BOTTOM-RIGHT: RIGHT ANALOG + R3 + INDIVIDUAL FACE BUTTONS
        if (config.showAnalogSticks) {
            EditableSlot("R3", Alignment.BottomEnd, PaddingValues(bottom = 8.dp, end = 10.dp)) { s, sel ->
                Ds4CircleButton("R3", (36f * s).dp, Color(0xFF38BDF8), 11f, listOf(XKeycode.KEY_M), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
            }

        }

        EditableSlot("TRIANGLE", Alignment.BottomEnd, PaddingValues(bottom = 98.dp, end = 50.dp)) { s, sel ->
            Ds4CircleButton("△", (46f * s).dp, PsTriangleColor, 19f, listOf(XKeycode.KEY_C), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        EditableSlot("SQUARE", Alignment.BottomEnd, PaddingValues(bottom = 52.dp, end = 96.dp)) { s, sel ->
            Ds4CircleButton("□", (46f * s).dp, PsSquareColor, 18f, listOf(XKeycode.KEY_V), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        EditableSlot("CIRCLE", Alignment.BottomEnd, PaddingValues(bottom = 52.dp, end = 4.dp)) { s, sel ->
            Ds4CircleButton("○", (46f * s).dp, PsCircleColor, 19f, listOf(XKeycode.KEY_B), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }
        EditableSlot("CROSS", Alignment.BottomEnd, PaddingValues(bottom = 6.dp, end = 50.dp)) { s, sel ->
            Ds4CircleButton("✕", (46f * s).dp, PsCrossColor, 18f, listOf(XKeycode.KEY_N), config.hapticsEnabled, isEditMode, sel, ::dispatchKey)
        }

        // EXTRA USER-CREATED MULTI-KEY COMBO BUTTONS
        combos.forEach { combo ->
            val mappedKeys = combo.keys.mapNotNull { ComboKeyMap[it] }
            EditableSlot(combo.id, Alignment.Center) { s, sel ->
                Ds4PillButton(
                    label = combo.label,
                    width = (78f * s).dp,
                    height = (38f * s).dp,
                    keycodes = mappedKeys,
                    hapticsEnabled = config.hapticsEnabled,
                    isEditMode = isEditMode,
                    isSelected = sel,
                    onKeyChange = ::dispatchKey,
                    fontSizeSp = 10.5f,
                    isComboStyle = true
                )
            }
        }

        // ==================== FLOATING LAYOUT EDITOR TOOLBAR ====================
        if (isEditMode) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 360.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xEE18080B))
                    .border(1.5.dp, Color(0xFF38BDF8), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (selectedId != null) "Selected: $selectedId" else "Drag any button • Tap to resize",
                        color = Color(0xFF38BDF8),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "✓ Done",
                        color = Color(0xFF4ADE80),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x334ADE80))
                            .clickable {
                                selectedId = null
                                onExitEditMode()
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }

                if (selectedId != null) {
                    val curScale = getSelectedScale(selectedId!!)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Size", color = PadText, fontSize = 11.sp)
                        Slider(
                            value = curScale,
                            onValueChange = { setSelectedScale(selectedId!!, it) },
                            valueRange = 0.6f..1.8f,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                            colors = SliderDefaults.colors(thumbColor = Color(0xFF38BDF8), activeTrackColor = Color(0xFF38BDF8))
                        )
                        Text("${(curScale * 100).roundToInt()}%", color = Color(0xFF38BDF8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF38BDF8))
                            .clickable { showAddComboDialog = true }
                            .padding(vertical = 7.dp)
                    ) {
                        Text("+ Add Combo", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }

                    if (selectedId != null && combos.any { it.id == selectedId }) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF45161B))
                                .border(1.dp, Color(0xFFF87171), RoundedCornerShape(8.dp))
                                .clickable {
                                    val updated = combos.filterNot { it.id == selectedId }
                                    combos = updated
                                    ControllerLayoutStore.saveCombos(context, updated)
                                    selectedId = null
                                }
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text("Delete", color = Color(0xFFF87171), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF162238))
                            .border(1.dp, PadBorder, RoundedCornerShape(8.dp))
                            .clickable {
                                ControllerLayoutStore.resetAll(context)
                                transforms = emptyMap()
                                combos = emptyList()
                                selectedId = null
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text("Reset", color = PadText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    // ==================== ADD MULTI-KEY COMBO BUTTON DIALOG ====================
    if (showAddComboDialog) {
        var comboLabel by remember { mutableStateOf("") }
        val pickedKeys = remember { mutableStateListOf<String>() }

        AlertDialog(
            onDismissRequest = { showAddComboDialog = false },
            containerColor = Color(0xF20B1324),
            title = { Text("Add Extra Multi-Key Button", color = Color(0xFF38BDF8), fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 210.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Tap 2 to 5 buttons below to bind them into a single combo button:",
                        color = Color(0xFFCBD5E1),
                        fontSize = 11.5.sp
                    )
                    OutlinedTextField(
                        value = comboLabel,
                        onValueChange = { comboLabel = it },
                        singleLine = true,
                        label = { Text("Button Name (optional, e.g. RAGE)", color = Color(0xFF94A3B8)) }
                    )
                    Text(
                        text = if (pickedKeys.isEmpty()) "Selected: None" else "Selected (${pickedKeys.size}/5): ${pickedKeys.joinToString(" + ")}",
                        color = Color(0xFF4ADE80),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ComboKeyCatalog.chunked(5).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowItems.forEach { (name, _) ->
                                    val active = pickedKeys.contains(name)
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (active) Color(0xFF38BDF8) else Color(0xFF162238))
                                            .border(1.dp, if (active) Color.White else PadBorder, RoundedCornerShape(8.dp))
                                            .clickable {
                                                if (active) pickedKeys.remove(name)
                                                else if (pickedKeys.size < 5) pickedKeys.add(name)
                                            }
                                            .padding(horizontal = 9.dp, vertical = 6.dp)
                                    ) {
                                        Text(name, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = pickedKeys.isNotEmpty(),
                    onClick = {
                        val finalLabel = comboLabel.trim().ifBlank { pickedKeys.joinToString("+") }
                        val newCombo = ComboButtonSpec(
                            id = "COMBO_${System.currentTimeMillis() % 100000}",
                            label = finalLabel,
                            keys = pickedKeys.toList(),
                            offsetX = 0f,
                            offsetY = -48f,
                            scale = 1.0f
                        )
                        val updated = combos + newCombo
                        combos = updated
                        ControllerLayoutStore.saveCombos(context, updated)
                        selectedId = newCombo.id
                        showAddComboDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8))
                ) {
                    Text("Add Button", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddComboDialog = false }) {
                    Text("Cancel", color = Color(0xFFCBD5E1))
                }
            }
        )
    }
}

@Composable
private fun Ds4PillButton(
    label: String,
    width: Dp,
    height: Dp,
    keycodes: List<XKeycode>,
    hapticsEnabled: Boolean,
    isEditMode: Boolean,
    isSelected: Boolean,
    onKeyChange: (XKeycode, Boolean) -> Unit,
    fontSizeSp: Float = 12f,
    isComboStyle: Boolean = false
) {
    var pressed by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val baseBg = if (isComboStyle) Color(0xCC2C1322) else PadSurface
    val borderColor = when {
        isSelected -> PadSelectedBorder
        pressed -> Color.White
        isComboStyle -> Color(0xFF38BDF8)
        else -> PadBorder
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) PadPressed else baseBg)
            .border(if (isSelected) 2.2.dp else 1.2.dp, borderColor, RoundedCornerShape(10.dp))
            .then(
                if (isEditMode) Modifier else Modifier.pointerInput(keycodes, hapticsEnabled) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        if (hapticsEnabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        keycodes.forEach { onKeyChange(it, true) }
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val stillDown = event.changes.any { it.id == down.id && it.pressed }
                                event.changes.filter { it.id == down.id }.forEach { it.consume() }
                                if (!stillDown) break
                            }
                        } finally {
                            pressed = false
                            keycodes.forEach { onKeyChange(it, false) }
                        }
                    }
                }
            )
            .padding(horizontal = 4.dp)
    ) {
        Text(
            text = label,
            color = if (pressed) Color.White else PadText,
            fontSize = fontSizeSp.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun Ds4CircleButton(
    label: String,
    size: Dp,
    accentColor: Color,
    fontSizeSp: Float,
    keycodes: List<XKeycode>,
    hapticsEnabled: Boolean,
    isEditMode: Boolean,
    isSelected: Boolean,
    onKeyChange: (XKeycode, Boolean) -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (pressed) accentColor.copy(alpha = 0.88f) else PadSurface)
            .border(
                if (isSelected) 2.4.dp else 1.5.dp,
                if (isSelected) PadSelectedBorder else if (pressed) Color.White else accentColor.copy(alpha = 0.85f),
                CircleShape
            )
            .then(
                if (isEditMode) Modifier else Modifier.pointerInput(keycodes, hapticsEnabled) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        pressed = true
                        if (hapticsEnabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        keycodes.forEach { onKeyChange(it, true) }
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val stillDown = event.changes.any { it.id == down.id && it.pressed }
                                event.changes.filter { it.id == down.id }.forEach { it.consume() }
                                if (!stillDown) break
                            }
                        } finally {
                            pressed = false
                            keycodes.forEach { onKeyChange(it, false) }
                        }
                    }
                }
            )
    ) {
        Text(
            text = label,
            color = if (pressed) Color.White else accentColor,
            fontSize = fontSizeSp.sp,
            fontWeight = FontWeight.ExtraBold
        )
    }
}

@Composable
private fun DualShockDPad(
    size: Dp,
    hapticsEnabled: Boolean,
    isEditMode: Boolean,
    isSelected: Boolean,
    onKey: (XKeycode, Boolean) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var pressedDirs by remember { mutableStateOf(setOf<XKeycode>()) }

    fun updateDirs(newDirs: Set<XKeycode>) {
        if (newDirs == pressedDirs) return
        for (k in pressedDirs - newDirs) onKey(k, false)
        for (k in newDirs - pressedDirs) {
            onKey(k, true)
            if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        pressedDirs = newDirs
    }

    Box(
        modifier = Modifier
            .size(size)
            .then(
                if (!isEditMode) {
                    Modifier.pointerInput(hapticsEnabled) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            val pid = down.id
                            fun calcDirs(pos: Offset): Set<XKeycode> {
                                val cx = this.size.width / 2f
                                val cy = this.size.height / 2f
                                val dx = pos.x - cx
                                val dy = pos.y - cy
                                val dead = this.size.width * 0.11f
                                val out = mutableSetOf<XKeycode>()
                                if (dy < -dead) out.add(XKeycode.KEY_UP)
                                if (dy > dead) out.add(XKeycode.KEY_DOWN)
                                if (dx < -dead) out.add(XKeycode.KEY_LEFT)
                                if (dx > dead) out.add(XKeycode.KEY_RIGHT)
                                return out
                            }
                            updateDirs(calcDirs(down.position))
                            down.consume()
                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                                    if (!ch.pressed) {
                                        ch.consume()
                                        break
                                    }
                                    updateDirs(calcDirs(ch.position))
                                    ch.consume()
                                }
                            } finally {
                                updateDirs(emptySet())
                            }
                        }
                    }
                } else Modifier
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = this.size.width
            val h = this.size.height
            val cx = w / 2f
            val cy = h / 2f

            // Draw 4 separate PlayStation-style pointed frosted glass petals
            val dirs = listOf(
                0f to XKeycode.KEY_UP,
                90f to XKeycode.KEY_RIGHT,
                180f to XKeycode.KEY_DOWN,
                270f to XKeycode.KEY_LEFT
            )

            dirs.forEach { (angle, keycode) ->
                val isPressed = keycode in pressedDirs
                rotate(degrees = angle, pivot = Offset(cx, cy)) {
                    val halfW = w * 0.155f
                    val topY = h * 0.03f
                    val shoulderY = h * 0.28f
                    val tipY = cy - h * 0.075f
                    val r = halfW * 0.38f

                    // Pointed PS-style D-pad petal path (no overlapping center box)
                    val petal = Path().apply {
                        moveTo(cx - halfW + r, topY)
                        lineTo(cx + halfW - r, topY)
                        quadraticTo(cx + halfW, topY, cx + halfW, topY + r)
                        lineTo(cx + halfW, shoulderY)
                        lineTo(cx + halfW * 0.18f, tipY)
                        quadraticTo(cx, tipY + h * 0.025f, cx - halfW * 0.18f, tipY)
                        lineTo(cx - halfW, shoulderY)
                        lineTo(cx - halfW, topY + r)
                        quadraticTo(cx - halfW, topY, cx - halfW + r, topY)
                        close()
                    }

                    // Soft frosted glass gradient fill
                    val glassBrush = Brush.verticalGradient(
                        colors = if (isPressed) {
                            listOf(Color(0xCCBAE6FD), Color(0x8838BDF8))
                        } else {
                            listOf(Color(0x66F0F9FF), Color(0x2E93C5FD))
                        },
                        startY = topY,
                        endY = tipY
                    )
                    drawPath(path = petal, brush = glassBrush)

                    // Subtle soft glass edge sheen (no harsh outline)
                    drawPath(
                        path = petal,
                        color = if (isSelected) PadSelectedBorder else Color(0x66E0F2FE),
                        style = Stroke(width = if (isSelected) 3f else 1.4f, join = StrokeJoin.Round)
                    )

                    // Clean inner triangle arrow
                    val arrowTopY = topY + h * 0.075f
                    val arrowBotY = topY + h * 0.175f
                    val arrowHalfW = halfW * 0.48f
                    val arrow = Path().apply {
                        moveTo(cx, arrowTopY)
                        lineTo(cx + arrowHalfW, arrowBotY)
                        lineTo(cx - arrowHalfW, arrowBotY)
                        close()
                    }
                    drawPath(
                        path = arrow,
                        color = if (isPressed) Color.White else Color(0xCCE0F2FE)
                    )
                }
            }
        }
    }
}

@Composable
private fun VirtualAnalogStick(
    label: String,
    size: Dp,
    upKey: XKeycode,
    downKey: XKeycode,
    leftKey: XKeycode,
    rightKey: XKeycode,
    hapticsEnabled: Boolean,
    isEditMode: Boolean,
    isSelected: Boolean,
    onKeyChange: (XKeycode, Boolean) -> Unit
) {
    var knobOffset by remember { mutableStateOf(Offset.Zero) }
    var isActive by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current

    var uState by remember { mutableStateOf(false) }
    var dState by remember { mutableStateOf(false) }
    var lState by remember { mutableStateOf(false) }
    var rState by remember { mutableStateOf(false) }

    fun applyStick(u: Boolean, d: Boolean, l: Boolean, r: Boolean) {
        if (u != uState) { uState = u; onKeyChange(upKey, u) }
        if (d != dState) { dState = d; onKeyChange(downKey, d) }
        if (l != lState) { lState = l; onKeyChange(leftKey, l) }
        if (r != rState) { rState = r; onKeyChange(rightKey, r) }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .then(
                if (isEditMode) Modifier else Modifier.pointerInput(upKey, downKey, leftKey, rightKey, hapticsEnabled) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        isActive = true
                        if (hapticsEnabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)

                        val cx = this@awaitEachGesture.size.width / 2f
                        val cy = this@awaitEachGesture.size.height / 2f
                        val maxRadius = (this@awaitEachGesture.size.width * 0.34f).coerceAtLeast(1f)

                        fun updateStick(pos: Offset) {
                            var dx = pos.x - cx
                            var dy = pos.y - cy
                            val dist = hypot(dx, dy)
                            if (dist > maxRadius) {
                                val scale = maxRadius / dist
                                dx *= scale
                                dy *= scale
                            }
                            knobOffset = Offset(dx, dy)
                            val nx = dx / maxRadius
                            val ny = dy / maxRadius
                            val dead = 0.28f
                            applyStick(u = ny < -dead, d = ny > dead, l = nx < -dead, r = nx > dead)
                        }

                        updateStick(down.position)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null || !change.pressed) {
                                    change?.consume()
                                    break
                                }
                                change.consume()
                                updateStick(change.position)
                            }
                        } finally {
                            isActive = false
                            knobOffset = Offset.Zero
                            applyStick(false, false, false, false)
                        }
                    }
                }
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val outerR = this.size.minDimension / 2f - 2f
            drawCircle(color = PadSurface, radius = outerR)
            drawCircle(
                color = if (isSelected) PadSelectedBorder else if (isActive) Color(0xFF00F0FF) else PadBorder,
                radius = outerR,
                style = Stroke(width = if (isSelected) 4f else 2.5f)
            )
            val center = Offset(this.size.width / 2f, this.size.height / 2f) + knobOffset
            val knobR = outerR * 0.44f
            drawCircle(color = if (isActive) PadPressed else Color(0xBB0A2540), radius = knobR, center = center)
            drawCircle(color = if (isActive) Color(0xFF00F0FF) else PadBorder, radius = knobR, center = center, style = Stroke(width = 2.5f))
        }
        if (!isActive) {
            Text(label, color = PadText.copy(alpha = 0.7f), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}


@Composable
private fun DynamicFloatingAnalogZone(
    modifier: Modifier,
    upKey: XKeycode,
    downKey: XKeycode,
    leftKey: XKeycode,
    rightKey: XKeycode,
    accentColor: Color,
    hapticsEnabled: Boolean,
    onKey: (XKeycode, Boolean) -> Unit
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val baseRadiusPx = with(density) { 54.dp.toPx() }
    val knobRadiusPx = with(density) { 22.dp.toPx() }
    val deadzonePx = baseRadiusPx * 0.24f

    var origin by remember { mutableStateOf<Offset?>(null) }
    var knobOffset by remember { mutableStateOf(Offset.Zero) }

    val activeKeys = remember { mutableSetOf<XKeycode>() }
    fun updateDirections(dx: Float, dy: Float) {
        val desired = mutableSetOf<XKeycode>()
        if (dy < -deadzonePx) desired.add(upKey)
        if (dy > deadzonePx) desired.add(downKey)
        if (dx < -deadzonePx) desired.add(leftKey)
        if (dx > deadzonePx) desired.add(rightKey)
        for (k in activeKeys.toList()) {
            if (k !in desired) {
                onKey(k, false)
                activeKeys.remove(k)
            }
        }
        for (k in desired) {
            if (k !in activeKeys) {
                onKey(k, true)
                activeKeys.add(k)
            }
        }
    }

    fun releaseAll() {
        for (k in activeKeys.toList()) {
            onKey(k, false)
        }
        activeKeys.clear()
        origin = null
        knobOffset = Offset.Zero
    }

    Box(
        modifier = modifier.pointerInput(upKey, downKey, leftKey, rightKey, hapticsEnabled) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                val startPos = down.position
                val pointerId = down.id
                origin = startPos
                knobOffset = Offset.Zero
                if (hapticsEnabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val raw = change.position - startPos
                        val dist = hypot(raw.x, raw.y)
                        val clamped = if (dist > baseRadiusPx && dist > 0f) {
                            Offset(raw.x / dist * baseRadiusPx, raw.y / dist * baseRadiusPx)
                        } else {
                            raw
                        }
                        knobOffset = clamped
                        updateDirections(clamped.x, clamped.y)
                        change.consume()
                    }
                } finally {
                    releaseAll()
                }
            }
        }
    ) {
        val center = origin
        if (center != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Outer translucent cyber-glass base
                drawCircle(
                    color = Color(0x38D8ECFF),
                    radius = baseRadiusPx,
                    center = center
                )
                drawCircle(
                    color = accentColor.copy(alpha = 0.72f),
                    radius = baseRadiusPx,
                    center = center,
                    style = Stroke(width = 3f)
                )
                // Inner glowing thumb knob
                val knobCenter = center + knobOffset
                drawCircle(
                    color = accentColor.copy(alpha = 0.38f),
                    radius = knobRadiusPx * 1.25f,
                    center = knobCenter
                )
                drawCircle(
                    color = accentColor.copy(alpha = 0.88f),
                    radius = knobRadiusPx,
                    center = knobCenter
                )
            }
        }
    }
}
