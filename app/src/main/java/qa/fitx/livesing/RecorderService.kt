package qa.fitx.livesing

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shared recording state the screen reads. */
object RecState {
    @Volatile var recording = false
    @Volatile var startMs = 0L
    @Volatile var lastSaved: String? = null
    @Volatile var error: String? = null
}

/**
 * Records this app's own sound (music + your processed voice) into an .m4a
 * file in Music/LiveSing, using Android's audio playback capture.
 */
class RecorderService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TITLE = "title"
        const val EXTRA_WITH_MIC = "withMic"
        const val ACTION_STOP = "qa.fitx.livesing.STOP_REC"
        private const val CHANNEL = "recording"

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(ACTION_STOP))
        }
    }

    @Volatile private var running = false
    private var projection: MediaProjection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running = false
            return START_NOT_STICKY
        }
        if (running || Build.VERSION.SDK_INT < 29) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Live Sing"
        val withMic = intent?.getBooleanExtra(EXTRA_WITH_MIC, false) ?: false

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = try { if (data != null) mpm.getMediaProjection(code, data) else null } catch (e: Exception) { null }
        if (proj == null) {
            RecState.error = "Recording permission was not given"
            finish()
            return START_NOT_STICKY
        }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { running = false }
        }, Handler(Looper.getMainLooper()))
        projection = proj

        running = true
        RecState.error = null
        RecState.startMs = SystemClock.elapsedRealtime()
        RecState.recording = true
        Thread { record(proj, title, withMic) }.start()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Live Sing is recording")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(29)
    private fun record(proj: MediaProjection, title: String, withMic: Boolean) {
        val rate = 48000
        val channels = 2
        val bytesPerFrame = 4
        var uri: Uri? = null
        var rec: AudioRecord? = null
        var micRec: AudioRecord? = null
        var enc: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxStarted = false
        var wrote = false
        var savedName: String? = null
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUid(Process.myUid())
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf * 4, 32768))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            rec = r
            // Zero delay mode: the voice isn't played by the app, so record it from the mic too.
            val mic: AudioRecord? = if (withMic) try {
                val mb = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                AudioRecord(MediaRecorder.AudioSource.VOICE_PERFORMANCE, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(mb * 4, 16384)).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (_: Exception) { null } else null
            micRec = mic

            val safe = title.take(40).replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Live Sing" }
            val name = "$safe ${SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())}.m4a"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.TITLE, safe)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/LiveSing")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            uri = contentResolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("Can't create file")
            val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Can't open file")

            pfd.use {
                val mux = MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = mux
                val mf = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 192000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                enc = codec
                codec.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()

                val pcm = ShortArray(2048)
                val micBuf = ShortArray(1024)
                val info = MediaCodec.BufferInfo()
                var totalFrames = 0L
                var track = -1
                var eosSent = false
                var done = false
                var guard = 0
                r.startRecording()
                mic?.startRecording()

                while (!done) {
                    if (!eosSent) {
                        var n = if (running) r.read(pcm, 0, pcm.size) else 0
                        if (n > 0 && mic != null) {
                            val frames = n / 2
                            val m = mic.read(micBuf, 0, frames, AudioRecord.READ_NON_BLOCKING)
                            for (k in 0 until maxOf(0, m)) {
                                val v = (micBuf[k] * 1.3f).toInt()
                                val l = (pcm[2 * k] + v).coerceIn(-32768, 32767)
                                val rr = (pcm[2 * k + 1] + v).coerceIn(-32768, 32767)
                                pcm[2 * k] = l.toShort()
                                pcm[2 * k + 1] = rr.toShort()
                            }
                        }
                        val inIdx = codec.dequeueInputBuffer(10000)
                        if (inIdx >= 0) {
                            val ib = codec.getInputBuffer(inIdx)!!
                            ib.clear()
                            ib.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            if (n < 0) n = 0
                            val shorts = minOf(n, ib.remaining() / 2)
                            if (shorts > 0) ib.asShortBuffer().put(pcm, 0, shorts)
                            val len = shorts * 2
                            val pts = totalFrames * 1_000_000L / rate
                            totalFrames += (len / bytesPerFrame).toLong()
                            if (!running) {
                                codec.queueInputBuffer(inIdx, 0, len, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosSent = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, len, pts, 0)
                            }
                        }
                    } else if (++guard > 500) {
                        break
                    }
                    while (true) {
                        val o = codec.dequeueOutputBuffer(info, if (eosSent) 10000 else 0)
                        if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            track = mux.addTrack(codec.outputFormat)
                            mux.start()
                            muxStarted = true
                        } else if (o >= 0) {
                            val ob = codec.getOutputBuffer(o)!!
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                            if (info.size > 0 && muxStarted) {
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                mux.writeSampleData(track, ob, info)
                                wrote = true
                            }
                            codec.releaseOutputBuffer(o, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                done = true
                                break
                            }
                        }
                    }
                }
                try { r.stop() } catch (_: Exception) {}
                try { mic?.stop() } catch (_: Exception) {}
                try { codec.stop() } catch (_: Exception) {}
                if (muxStarted) try { mux.stop() } catch (_: Exception) {}
            }
            if (wrote) savedName = name
        } catch (e: Exception) {
            RecState.error = "Recording failed: ${e.message ?: "unknown error"}"
        } finally {
            try { rec?.release() } catch (_: Exception) {}
            try { micRec?.release() } catch (_: Exception) {}
            try { enc?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            uri?.let {
                try {
                    if (savedName != null) {
                        contentResolver.update(it, ContentValues().apply {
                            put(MediaStore.Audio.Media.IS_PENDING, 0)
                        }, null, null)
                    } else {
                        contentResolver.delete(it, null, null)
                    }
                } catch (_: Exception) {}
            }
            RecState.lastSaved = savedName
            Handler(Looper.getMainLooper()).post { finish() }
        }
    }

    private fun finish() {
        running = false
        RecState.recording = false
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
