package world.ai.ai_world_flutter

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import kotlin.math.abs
import kotlin.math.sign

/** Android delivers gamepad buttons to Flutter's keyboard, and analog axes as generic motion. */
internal class GamepadBridge(context: Context, messenger: BinaryMessenger) : InputManager.InputDeviceListener {
    private val channel = MethodChannel(messenger, "ai.world/gamepad")
    private val inputs = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private var lastDevice: Int? = null
    private var lastAxes: List<Double>? = null

    init {
        val isTv = (context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType ==
            Configuration.UI_MODE_TYPE_TELEVISION
        channel.setMethodCallHandler { call, reply ->
            if (call.method == "isTv") reply.success(isTv) else reply.notImplemented()
        }
        inputs.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (event.action == MotionEvent.ACTION_CANCEL) {
            reset()
            return true
        }
        if (event.action != MotionEvent.ACTION_MOVE) return false
        val device = event.device ?: return false
        fun axis(code: Int): Double {
            val range = device.getMotionRange(code, event.source) ?: return 0.0
            val value = event.getAxisValue(code).toDouble()
            val deadZone = maxOf(range.flat.toDouble(), 0.12)
            val edge = if (value < 0) -range.min.toDouble() else range.max.toDouble()
            if (!value.isFinite() || edge <= deadZone || abs(value) <= deadZone) return 0.0
            return sign(value) * ((abs(value) - deadZone) / (edge - deadZone)).coerceIn(0.0, 1.0)
        }
        val cameraAxis = if (device.getMotionRange(MotionEvent.AXIS_Z, event.source) != null) {
            MotionEvent.AXIS_Z
        } else {
            MotionEvent.AXIS_RX
        }
        val axes = listOf(
            axis(MotionEvent.AXIS_X), -axis(MotionEvent.AXIS_Y), axis(cameraAxis),
            axis(MotionEvent.AXIS_HAT_X), axis(MotionEvent.AXIS_HAT_Y),
        )
        if (lastDevice != event.deviceId || lastAxes != axes) {
            lastDevice = event.deviceId
            lastAxes = axes
            channel.invokeMethod("axes", axes)
        }
        return true
    }

    fun reset() {
        lastDevice = null
        lastAxes = null
        channel.invokeMethod("reset", null)
    }

    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = reset()
    override fun onInputDeviceRemoved(deviceId: Int) = reset()

    fun dispose() {
        inputs.unregisterInputDeviceListener(this)
        channel.setMethodCallHandler(null)
    }
}
