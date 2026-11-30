package world.ai.ai_world_flutter

import android.app.ActivityManager
import android.content.Intent
import android.view.MotionEvent
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var gamepadBridge: GamepadBridge? = null
    private var rendererBridge: WorldRendererBridge? = null
    private var stateEngineBridge: StateEngineBridge? = null
    private var soundBridge: SoundBridge? = null
    private var photoShareBridge: PhotoShareBridge? = null
    private var videoBridge: VideoBridge? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        gamepadBridge = GamepadBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        val graphics = (getSystemService(ACTIVITY_SERVICE) as ActivityManager).deviceConfigurationInfo
        rendererBridge = WorldRendererBridge(flutterEngine.renderer, flutterEngine.dartExecutor.binaryMessenger,
            graphics.reqGlEsVersion >= 0x00030000)
        stateEngineBridge = StateEngineBridge(flutterEngine.dartExecutor.binaryMessenger, applicationContext)
        soundBridge = SoundBridge(flutterEngine.dartExecutor.binaryMessenger)
        photoShareBridge = PhotoShareBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        videoBridge = VideoBridge(flutterEngine.dartExecutor.binaryMessenger, flutterEngine.renderer)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        gamepadBridge?.motion(event) == true || super.dispatchGenericMotionEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) gamepadBridge?.reset()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (photoShareBridge?.onActivityResult(requestCode) == true) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        gamepadBridge?.dispose()
        gamepadBridge = null
        photoShareBridge?.dispose()
        photoShareBridge = null
        soundBridge?.dispose()
        soundBridge = null
        stateEngineBridge?.dispose()
        stateEngineBridge = null
        rendererBridge?.dispose()
        rendererBridge = null
        videoBridge?.dispose()
        videoBridge = null
        super.cleanUpFlutterEngine(flutterEngine)
    }
}
