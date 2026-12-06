package com.ggtech.pgps4

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.Locale
import kotlin.math.abs

data class DualShockState(
    val connectedGamepads: List<String> = emptyList(),
    val pressedButtons: Set<String> = emptySet(),
    val lx: Float = 0f,
    val ly: Float = 0f,
    val rx: Float = 0f,
    val ry: Float = 0f,
    val l2: Float = 0f,
    val r2: Float = 0f,
    val lastEvent: String = "Controller ya virtual button press karo"
) {
    fun sticksSummary(): String {
        return String.format(
            Locale.US,
            "L(%.2f, %.2f) | R(%.2f, %.2f) | L2:%.2f R2:%.2f",
            lx, ly, rx, ry, l2, r2
        )
    }

    fun orbisPadBitmaskHex(): String {
        var mask = 0
        for (btn in pressedButtons) {
            mask = mask or DualShockInputMapper.orbisMaskForButton(btn)
        }
        return String.format(Locale.US, "0x%08X", mask)
    }
}

object DualShockInputMapper {

    // Standard PS4 libScePad (OrbisPadButton) bitmask values
    private val ORBIS_BITMASKS = mapOf(
        "L3" to 0x00000002,
        "R3" to 0x00000004,
        "Options" to 0x00000008,
        "D-Up" to 0x00000010,
        "D-Right" to 0x00000020,
        "D-Down" to 0x00000040,
        "D-Left" to 0x00000080,
        "L2" to 0x00000100,
        "R2" to 0x00000200,
        "L1" to 0x00000400,
        "R1" to 0x00000800,
        "Triangle" to 0x00001000,
        "Circle (O)" to 0x00002000,
        "Cross (X)" to 0x00004000,
        "Square" to 0x00008000,
        "PS" to 0x00010000,
        "Share" to 0x00100000
    )

    fun orbisMaskForButton(name: String): Int = ORBIS_BITMASKS[name] ?: 0

    private fun applyDeadzone(value: Float): Float {
        return if (abs(value) < 0.08f) 0f else value
    }

    fun toggleVirtualButton(current: DualShockState, buttonName: String): DualShockState {
        val updated = current.pressedButtons.toMutableSet()
        val actionStr = if (updated.contains(buttonName)) {
            updated.remove(buttonName)
            "RELEASE"
        } else {
            updated.add(buttonName)
            "HOLD"
        }
        return current.copy(
            pressedButtons = updated,
            lastEvent = "[Touch] $buttonName $actionStr"
        )
    }

    fun clearVirtualButtons(current: DualShockState): DualShockState {
        return current.copy(
            pressedButtons = emptySet(),
            lx = 0f,
            ly = 0f,
            rx = 0f,
            ry = 0f,
            l2 = 0f,
            r2 = 0f,
            lastEvent = "Cleared all buttons"
        )
    }

    fun inspectConnectedGamepads(): List<String> {
        val result = mutableListOf<String>()
        val ids = InputDevice.getDeviceIds()
        for (id in ids) {
            val dev = InputDevice.getDevice(id) ?: continue
            val sources = dev.sources
            val isPad = (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (isPad && !dev.isVirtual) {
                result.add("${dev.name} (id:${dev.id}, vid:0x${Integer.toHexString(dev.vendorId)}, pid:0x${Integer.toHexString(dev.productId)})")
            }
        }
        return result
    }

    fun mapKeyCodeToDs4(keyCode: Int): String? {
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> "Cross (X)"
            KeyEvent.KEYCODE_BUTTON_B -> "Circle (O)"
            KeyEvent.KEYCODE_BUTTON_X -> "Square"
            KeyEvent.KEYCODE_BUTTON_Y -> "Triangle"
            KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
            KeyEvent.KEYCODE_BUTTON_START -> "Options"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "Share"
            KeyEvent.KEYCODE_BUTTON_MODE -> "PS"
            KeyEvent.KEYCODE_DPAD_UP -> "D-Up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "D-Down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "D-Left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "D-Right"
            else -> null
        }
    }

    fun applyKeyEvent(current: DualShockState, event: KeyEvent): DualShockState? {
        val mapped = mapKeyCodeToDs4(event.keyCode) ?: return null
        val updated = current.pressedButtons.toMutableSet()
        val actionStr = when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                updated.add(mapped)
                "DOWN"
            }
            KeyEvent.ACTION_UP -> {
                updated.remove(mapped)
                "UP"
            }
            else -> return null
        }
        return current.copy(
            pressedButtons = updated,
            lastEvent = "$mapped $actionStr (key=${event.keyCode})"
        )
    }

    fun applyMotionEvent(current: DualShockState, event: MotionEvent): DualShockState? {
        val isJoy = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoy || event.action != MotionEvent.ACTION_MOVE) return null

        val lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        val rx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        val ry = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))
        val l2Raw = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val r2Raw = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

        val updated = current.pressedButtons.toMutableSet()
        updated.removeAll(setOf("D-Left", "D-Right", "D-Up", "D-Down"))
        if (hatX < -0.5f) updated.add("D-Left")
        if (hatX > 0.5f) updated.add("D-Right")
        if (hatY < -0.5f) updated.add("D-Up")
        if (hatY > 0.5f) updated.add("D-Down")

        return current.copy(
            pressedButtons = updated,
            lx = lx,
            ly = ly,
            rx = rx,
            ry = ry,
            l2 = applyDeadzone(l2Raw),
            r2 = applyDeadzone(r2Raw),
            lastEvent = "Analog/Hat motion"
        )
    }
}
