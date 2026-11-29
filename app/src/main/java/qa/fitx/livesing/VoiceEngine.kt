package qa.fitx.livesing

import android.os.Build

/** JNI bridge to the low-latency C++ (Oboe) voice engine. */
object NativeEngine {
    init { System.loadLibrary("livesing") }
    external fun nativeStart(preset: Int): Boolean
    external fun nativeStop()
    external fun nativeSetGain(g: Float)
    external fun nativeSetEcho(e: Float)
    external fun nativeLevel(): Float
}

/**
 * Headset mic -> clean voice + echo -> headphones (and TikTok screen share).
 */
class VoiceEngine {
    var gain = 0.6f          // slider 0..1, mapped to 0..1.6x
        set(v) { field = v; NativeEngine.nativeSetGain(v * 1.6f) }
    var echo = 0.15f         // slider 0..1
        set(v) { field = v; NativeEngine.nativeSetEcho(v) }
    val level: Float get() = if (running) NativeEngine.nativeLevel() else 0f

    @Volatile private var running = false
    val isRunning: Boolean get() = running

    fun start(): Boolean {
        if (running) return true
        // 10 = VoicePerformance (made for live singing, Android 10+), 6 = VoiceRecognition
        val preset = if (Build.VERSION.SDK_INT >= 29) 10 else 6
        NativeEngine.nativeSetGain(gain * 1.6f)
        NativeEngine.nativeSetEcho(echo)
        running = NativeEngine.nativeStart(preset)
        return running
    }

    fun stop() {
        if (!running) return
        NativeEngine.nativeStop()
        running = false
    }
}
