package qa.fitx.livesing

import android.os.Build

/** JNI bridge to the low-latency C++ (Oboe) voice engine. */
object NativeEngine {
    init { System.loadLibrary("livesing") }
    external fun nativeStart(preset: Int, lowDelay: Boolean): Boolean
    external fun nativeStop()
    external fun nativeSetParams(gain: Float, reverb: Float)
    external fun nativeLevel(): Float
    external fun nativeTune()
}

/** "With effects" mode: headset mic -> clean voice + reverb -> headphones. */
class VoiceEngine {
    var voice = 60      // 0..100
    var reverb = 25     // 0..100
    /** True while recording: uses the capture-safe audio path. */
    var capturable = false

    @Volatile private var running = false
    val isRunning: Boolean get() = running

    private val preset: Int get() = if (Build.VERSION.SDK_INT >= 29) 10 else 6

    fun apply() = NativeEngine.nativeSetParams(voice / 100f * 1.6f, reverb / 100f)

    fun start(): Boolean {
        if (running) return true
        apply()
        running = NativeEngine.nativeStart(preset, !capturable)
        return running
    }

    fun restart() {
        if (!running) return
        NativeEngine.nativeStop()
        running = NativeEngine.nativeStart(preset, !capturable)
    }

    fun stop() {
        if (!running) return
        NativeEngine.nativeStop()
        running = false
    }

    fun tune() { if (running) NativeEngine.nativeTune() }
}
