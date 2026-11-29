package qa.fitx.livesing

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import kotlin.math.sqrt

/**
 * Takes the headset mic, adds voice volume + echo, and plays it back as
 * media sound. Your headphones hear it, and TikTok screen share captures it
 * together with the music.
 */
class VoiceEngine {
    @Volatile var gain = 0.85f      // 0..1 (slider), applied as 0..2x
    @Volatile var echo = 0.30f      // 0..1
    @Volatile var level = 0f        // 0..1 mic level for the meter
    @Volatile private var running = false
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val rate = 48000
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val minIn = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, enc)
        val minOut = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, enc)
        if (minIn <= 0 || minOut <= 0) return false

        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, enc, minIn * 2)
        } catch (e: Exception) {
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); return false
        }

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(enc)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOut)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            rec.release(); return false
        }

        running = true
        thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frames = 240 // 5 ms blocks for low delay
            val buf = ShortArray(frames)
            val delayLen = rate * 280 / 1000
            val delay = FloatArray(delayLen)
            var pos = 0
            try {
                rec.startRecording()
                track.play()
                while (running) {
                    val n = rec.read(buf, 0, frames)
                    if (n <= 0) continue
                    val g = gain * 2f
                    val e = echo
                    val fb = 0.25f + 0.45f * e
                    var sum = 0.0
                    for (i in 0 until n) {
                        val dry = buf[i] / 32768f * g
                        val wet = delay[pos]
                        delay[pos] = dry + wet * fb
                        pos++
                        if (pos == delayLen) pos = 0
                        var out = dry + wet * e
                        if (out > 1f) out = 1f else if (out < -1f) out = -1f
                        buf[i] = (out * 32767f).toInt().toShort()
                        sum += (dry * dry).toDouble()
                    }
                    level = sqrt(sum / n).toFloat()
                    track.write(buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                try { track.stop() } catch (_: Exception) {}
                track.release()
                level = 0f
            }
        }.also { it.start() }
        return true
    }

    fun stop() {
        running = false
        try { thread?.join(600) } catch (_: InterruptedException) {}
        thread = null
        level = 0f
    }
}
