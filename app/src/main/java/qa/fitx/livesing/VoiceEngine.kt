package qa.fitx.livesing

import android.content.SharedPreferences
import android.os.Build

/** JNI bridge to the low-latency C++ (Oboe) voice engine. */
object NativeEngine {
    init { System.loadLibrary("livesing") }
    external fun nativeStart(preset: Int, lowDelay: Boolean): Boolean
    external fun nativeStop()
    external fun nativeSetParams(
        gain: Float, reverb: Float, room: Float, echo: Float,
        bassDb: Float, trebleDb: Float,
        autoLevel: Boolean, gate: Boolean, clarity: Boolean
    )
    external fun nativeLevel(): Float
    external fun nativeTune()
}

data class VoiceSettings(
    var voice: Int = 60,
    var reverb: Int = 25,
    var room: Int = 40,
    var echo: Int = 4,
    var bass: Int = 50,
    var treble: Int = 58,
    var autoLevel: Boolean = true,
    var noiseCut: Boolean = true,
    var clarity: Boolean = true,
    var lowDelay: Boolean = true,
    var preset: String = "Studio"
) {
    fun save(p: SharedPreferences) {
        p.edit()
            .putInt("voice", voice).putInt("reverb", reverb).putInt("room", room)
            .putInt("echo", echo).putInt("bass", bass).putInt("treble", treble)
            .putBoolean("autoLevel", autoLevel).putBoolean("noiseCut", noiseCut)
            .putBoolean("clarity", clarity).putBoolean("lowDelay", lowDelay)
            .putString("preset", preset)
            .apply()
    }

    companion object {
        fun load(p: SharedPreferences): VoiceSettings {
            val d = VoiceSettings()
            return VoiceSettings(
                p.getInt("voice", d.voice), p.getInt("reverb", d.reverb), p.getInt("room", d.room),
                p.getInt("echo", d.echo), p.getInt("bass", d.bass), p.getInt("treble", d.treble),
                p.getBoolean("autoLevel", d.autoLevel), p.getBoolean("noiseCut", d.noiseCut),
                p.getBoolean("clarity", d.clarity), p.getBoolean("lowDelay", d.lowDelay),
                p.getString("preset", d.preset) ?: d.preset
            )
        }

        /** name -> voice, reverb, room, echo, bass, treble, autoLevel, noiseCut, clarity */
        val PRESETS: Map<String, VoiceSettings> = linkedMapOf(
            "Natural" to VoiceSettings(60, 8, 30, 0, 50, 50, true, true, false),
            "Studio" to VoiceSettings(60, 25, 40, 4, 50, 58, true, true, true),
            "Concert hall" to VoiceSettings(60, 40, 85, 0, 50, 55, true, true, true),
            "Stage" to VoiceSettings(62, 22, 45, 18, 52, 58, true, true, true),
            "Warm" to VoiceSettings(60, 25, 50, 4, 62, 45, true, true, false)
        )
    }
}

/** Headset mic -> clean voice + effects -> headphones (and TikTok / recording). */
class VoiceEngine {
    var s = VoiceSettings()
    /** True while recording: uses the capture-safe audio path. */
    var capturable = false

    @Volatile private var running = false
    val isRunning: Boolean get() = running
    val level: Float get() = if (running) NativeEngine.nativeLevel() else 0f

    private val preset: Int get() = if (Build.VERSION.SDK_INT >= 29) 10 else 6

    fun apply() {
        NativeEngine.nativeSetParams(
            s.voice / 100f * 1.6f, s.reverb / 100f, s.room / 100f, s.echo / 100f,
            (s.bass - 50) / 50f * 9f, (s.treble - 50) / 50f * 9f,
            s.autoLevel, s.noiseCut, s.clarity
        )
    }

    fun start(): Boolean {
        if (running) return true
        apply()
        running = NativeEngine.nativeStart(preset, s.lowDelay && !capturable)
        return running
    }

    fun restart() {
        if (!running) return
        NativeEngine.nativeStop()
        running = NativeEngine.nativeStart(preset, s.lowDelay && !capturable)
    }

    fun stop() {
        if (!running) return
        NativeEngine.nativeStop()
        running = false
    }

    fun tune() { if (running) NativeEngine.nativeTune() }
}
