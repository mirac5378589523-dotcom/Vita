package com.example.vitaremote

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Buton bit maskeleri. */
object Btn {
    const val CROSS = 1 shl 0
    const val CIRCLE = 1 shl 1
    const val SQUARE = 1 shl 2
    const val TRIANGLE = 1 shl 3
    const val L1 = 1 shl 4
    const val R1 = 1 shl 5
    const val L3 = 1 shl 6
    const val R3 = 1 shl 7
    const val SELECT = 1 shl 8
    const val START = 1 shl 9
    const val PS = 1 shl 10
    const val UP = 1 shl 11
    const val DOWN = 1 shl 12
    const val LEFT = 1 shl 13
    const val RIGHT = 1 shl 14
}

/** Vita arka dokunmatik yüzey noktası (1919x890). */
data class RearTouchPoint(val id: Int, val x: Int, val y: Int)

data class ControllerState(
    val buttons: Int = 0,
    val lx: Float = 0f, val ly: Float = 0f,
    val rx: Float = 0f, val ry: Float = 0f,
    val l2: Float = 0f, val r2: Float = 0f,
    val rearTouch: List<RearTouchPoint> = emptyList()
) {
    /**
     * Basit UDP paket formatı (iskelet):
     * "VRP1"(4) | seq(u16) | buttons(u32) | lx,ly,rx,ry(4xu8) | l2,r2(2xu8) | touchCount(u8) | [id(u8) x(u16) y(u16)]*
     * NOT: Gerçek Remote Play protokolü şifrelidir; bu format kendi sunucunuz/test için tanımlıdır.
     */
    fun toPacket(seq: Int): ByteArray {
        val buf = ByteBuffer.allocate(4 + 2 + 4 + 4 + 2 + 1 + rearTouch.size * 5).order(ByteOrder.BIG_ENDIAN)
        buf.put("VRP1".toByteArray(Charsets.US_ASCII))
        buf.putShort((seq and 0xFFFF).toShort())
        buf.putInt(buttons)
        buf.put(axisToByte(lx)).put(axisToByte(ly)).put(axisToByte(rx)).put(axisToByte(ry))
        buf.put((l2.coerceIn(0f, 1f) * 255).toInt().toByte())
        buf.put((r2.coerceIn(0f, 1f) * 255).toInt().toByte())
        buf.put(rearTouch.size.toByte())
        for (p in rearTouch) {
            buf.put(p.id.toByte()).putShort(p.x.toShort()).putShort(p.y.toShort())
        }
        return buf.array()
    }

    private fun axisToByte(v: Float): Byte = (((v.coerceIn(-1f, 1f) + 1f) / 2f) * 255f).toInt().toByte()
}

class Ds3BluetoothHandler(
    context: Context,
    private val onConnectionChanged: (connected: Boolean, name: String?) -> Unit
) : InputManager.InputDeviceListener {

    companion object {
        const val VENDOR_SONY = 0x054C
        const val PRODUCT_DS3 = 0x0268
        const val REAR_WIDTH = 1919
        const val REAR_HEIGHT = 890
        private const val DEADZONE = 0.08f
        private const val TRIGGER_THRESHOLD = 0.10f
    }

    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val lock = Any()
    private var buttons = 0
    private var lx = 0f; private var ly = 0f; private var rx = 0f; private var ry = 0f
    private var l2 = 0f; private var r2 = 0f
    private var dpadFromHat = 0
    private var ds3DeviceId: Int? = null

    fun start() {
        inputManager.registerInputDeviceListener(this, null)
        refreshDevice()
    }

    fun stop() {
        inputManager.unregisterInputDeviceListener(this)
    }

    fun isConnected(): Boolean = ds3DeviceId != null

    private fun isDs3(device: InputDevice?): Boolean =
        device != null && device.vendorId == VENDOR_SONY && device.productId == PRODUCT_DS3

    fun findDs3(): InputDevice? =
        InputDevice.getDeviceIds().asSequence()
            .mapNotNull { InputDevice.getDevice(it) }
            .firstOrNull { isDs3(it) }

    private fun refreshDevice() {
        val dev = findDs3()
        val newId = dev?.id
        if (newId != ds3DeviceId) {
            ds3DeviceId = newId
            if (dev == null) synchronized(lock) { resetState() }
            onConnectionChanged(dev != null, dev?.name)
        }
    }

    private fun resetState() {
        buttons = 0; lx = 0f; ly = 0f; rx = 0f; ry = 0f; l2 = 0f; r2 = 0f; dpadFromHat = 0
    }

    override fun onInputDeviceAdded(deviceId: Int) = refreshDevice()
    override fun onInputDeviceRemoved(deviceId: Int) = refreshDevice()
    override fun onInputDeviceChanged(deviceId: Int) = refreshDevice()

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isDs3(event.device)) return false
        val bit = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> Btn.CROSS
            KeyEvent.KEYCODE_BUTTON_B -> Btn.CIRCLE
            KeyEvent.KEYCODE_BUTTON_X -> Btn.SQUARE
            KeyEvent.KEYCODE_BUTTON_Y -> Btn.TRIANGLE
            KeyEvent.KEYCODE_BUTTON_L1 -> Btn.L1
            KeyEvent.KEYCODE_BUTTON_R1 -> Btn.R1
            KeyEvent.KEYCODE_BUTTON_THUMBL -> Btn.L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> Btn.R3
            KeyEvent.KEYCODE_BUTTON_SELECT -> Btn.SELECT
            KeyEvent.KEYCODE_BUTTON_START -> Btn.START
            KeyEvent.KEYCODE_BUTTON_MODE -> Btn.PS
            KeyEvent.KEYCODE_DPAD_UP -> Btn.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Btn.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> Btn.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Btn.RIGHT
            KeyEvent.KEYCODE_BUTTON_L2 -> {
                synchronized(lock) { if (event.action == KeyEvent.ACTION_DOWN && l2 < 1f) l2 = 1f else if (event.action == KeyEvent.ACTION_UP) l2 = 0f }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                synchronized(lock) { if (event.action == KeyEvent.ACTION_DOWN && r2 < 1f) r2 = 1f else if (event.action == KeyEvent.ACTION_UP) r2 = 0f }
                return true
            }
            else -> return false
        }
        synchronized(lock) {
            buttons = when (event.action) {
                KeyEvent.ACTION_DOWN -> buttons or bit
                KeyEvent.ACTION_UP -> buttons and bit.inv()
                else -> buttons
            }
        }
        return true
    }

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (!isDs3(event.device)) return false
        if (event.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK) return false
        if (event.action != MotionEvent.ACTION_MOVE) return false

        synchronized(lock) {
            lx = dz(event.getAxisValue(MotionEvent.AXIS_X))
            ly = dz(event.getAxisValue(MotionEvent.AXIS_Y))
            rx = dz(event.getAxisValue(MotionEvent.AXIS_Z))
            ry = dz(event.getAxisValue(MotionEvent.AXIS_RZ))

            // Çekirdek sürücüsüne göre tetikler LTRIGGER/BRAKE veya RX/RY olarak gelebilir.
            val l = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
            val r = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
            if (l > 0f || l2 < 1f) l2 = l.coerceIn(0f, 1f)
            if (r > 0f || r2 < 1f) r2 = r.coerceIn(0f, 1f)

            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            var d = 0
            if (hx < -0.5f) d = d or Btn.LEFT
            if (hx > 0.5f) d = d or Btn.RIGHT
            if (hy < -0.5f) d = d or Btn.UP
            if (hy > 0.5f) d = d or Btn.DOWN
            val mask = Btn.UP or Btn.DOWN or Btn.LEFT or Btn.RIGHT
            if (d != 0 || dpadFromHat != 0) {
                buttons = (buttons and mask.inv()) or d
            }
            dpadFromHat = d
        }
        return true
    }

    private fun dz(v: Float) = if (kotlin.math.abs(v) < DEADZONE) 0f else v

    /** L2 -> sol arka touchpad yarısı, R2 -> sağ yarısı. Basınç, Y konumuna çevrilir. */
    fun snapshot(): ControllerState = synchronized(lock) {
        val touches = ArrayList<RearTouchPoint>(2)
        if (l2 > TRIGGER_THRESHOLD) {
            touches += RearTouchPoint(0, REAR_WIDTH / 4, ((1f - l2) * REAR_HEIGHT).toInt().coerceIn(0, REAR_HEIGHT - 1))
        }
        if (r2 > TRIGGER_THRESHOLD) {
            touches += RearTouchPoint(1, REAR_WIDTH * 3 / 4, ((1f - r2) * REAR_HEIGHT).toInt().coerceIn(0, REAR_HEIGHT - 1))
        }
        ControllerState(buttons, lx, ly, rx, ry, l2, r2, touches)
    }
}
