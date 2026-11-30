package qa.fitx.livesing

import android.content.ContentValues
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer

/**
 * Turns an audio recording into a 720x1280 MP4 video (title card + moving
 * progress bar) so it can be posted on TikTok. Saved in Movies/LiveSing.
 */
@RequiresApi(29)
object VideoMaker {
    private const val W = 720
    private const val H = 1280
    private const val FPS = 5

    fun make(ctx: Context, audioUri: Uri, title: String, onProgress: (Int) -> Unit): Uri {
        val cr = ctx.contentResolver

        // Audio source
        val ex = MediaExtractor()
        ex.setDataSource(ctx, audioUri, null)
        var audioIdx = -1
        var audioFmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { audioIdx = i; audioFmt = f; break }
        }
        val aFmt: MediaFormat = audioFmt ?: run { ex.release(); throw IllegalStateException("No audio in recording") }
        ex.selectTrack(audioIdx)
        val durUs = if (aFmt.containsKey(MediaFormat.KEY_DURATION)) aFmt.getLong(MediaFormat.KEY_DURATION) else 0L
        if (durUs <= 0) { ex.release(); throw IllegalStateException("Recording is empty") }
        val totalFrames = ((durUs * FPS) / 1_000_000L + 1).toInt()

        // Output file
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60).ifEmpty { "Live Sing" }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$safe.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LiveSing")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val outUri = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: run { ex.release(); throw IllegalStateException("Can't create video file") }

        var ok = false
        try {
            cr.openFileDescriptor(outUri, "rw")!!.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                }
                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                try {
                    enc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } catch (e: Exception) {
                    // Some encoders reject the explicit profile/level: retry without them
                    vf.removeKey(MediaFormat.KEY_PROFILE)
                    vf.removeKey(MediaFormat.KEY_LEVEL)
                    enc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                val surface = enc.createInputSurface()
                enc.start()

                val info = MediaCodec.BufferInfo()
                var videoTrack = -1
                var audioTrack = -1
                var started = false
                var outFrames = 0L

                fun drain(endOfStream: Boolean) {
                    var waits = 0
                    while (true) {
                        val o = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                        if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!endOfStream || ++waits > 300) return else continue }
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            videoTrack = muxer.addTrack(enc.outputFormat)
                            audioTrack = muxer.addTrack(aFmt)
                            muxer.start()
                            started = true
                        } else if (o >= 0) {
                            val buf = enc.getOutputBuffer(o)!!
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                            if (info.size > 0 && started) {
                                // Canvas surfaces stamp real time; use our own timeline.
                                info.presentationTimeUs = outFrames * 1_000_000L / FPS
                                outFrames++
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer.writeSampleData(videoTrack, buf, info)
                            }
                            enc.releaseOutputBuffer(o, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }

                val painter = Painter(title)
                for (f in 0 until totalFrames) {
                    val canvas = surface.lockHardwareCanvas()
                    painter.draw(canvas, f.toFloat() / totalFrames, f * 1_000_000L / FPS, durUs)
                    surface.unlockCanvasAndPost(canvas)
                    drain(false)
                    if (f % 10 == 0) onProgress(f * 90 / totalFrames)
                }
                enc.signalEndOfInputStream()
                drain(true)
                enc.stop()
                enc.release()
                surface.release()

                // Copy the audio track
                if (started) {
                    val abuf = ByteBuffer.allocate(256 * 1024)
                    val ai = MediaCodec.BufferInfo()
                    while (true) {
                        val n = ex.readSampleData(abuf, 0)
                        if (n < 0) break
                        ai.offset = 0
                        ai.size = n
                        ai.presentationTimeUs = ex.sampleTime
                        ai.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(audioTrack, abuf, ai)
                        ex.advance()
                    }
                    muxer.stop()
                    ok = true
                }
                muxer.release()
            }
        } finally {
            ex.release()
            if (ok) {
                cr.update(outUri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } else {
                try { cr.delete(outUri, null, null) } catch (_: Exception) {}
            }
        }
        if (!ok) throw IllegalStateException("Couldn't make the video")
        onProgress(100)
        return outUri
    }

    /** Draws the title card. */
    private class Painter(val title: String) {
        private val bg = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, H.toFloat(),
                Color.parseColor("#FF8A00"), Color.parseColor("#E65100"), Shader.TileMode.CLAMP)
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 64f; typeface = Typeface.DEFAULT_BOLD
        }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 34f; textAlign = Paint.Align.CENTER
        }
        private val barBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#55FFFFFF") }
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#33FFFFFF") }
        private val mic = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 160f; textAlign = Paint.Align.CENTER }
        private val layout: StaticLayout = StaticLayout.Builder
            .obtain(title, 0, title.length, titlePaint, W - 120)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(4)
            .build()

        fun draw(c: Canvas, progress: Float, tUs: Long, durUs: Long) {
            c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), bg)
            // Gentle "pulse" so the video isn't completely still
            val pulse = 1f + 0.06f * kotlin.math.sin(tUs / 1_000_000.0 * 2 * Math.PI).toFloat()
            c.drawCircle(W / 2f, 420f, 170f * pulse, circle)
            c.drawText("🎤", W / 2f, 475f, mic)
            c.save()
            c.translate(60f, 680f)
            layout.draw(c)
            c.restore()
            val y = 1050f
            c.drawRoundRect(RectF(80f, y, W - 80f, y + 14f), 7f, 7f, barBg)
            c.drawRoundRect(RectF(80f, y, 80f + (W - 160f) * progress, y + 14f), 7f, 7f, bar)
            c.drawText("${fmt(tUs)} / ${fmt(durUs)}", W / 2f, y + 70f, small)
            c.drawText("Sung live with Live Sing", W / 2f, H - 80f, small)
        }

        private fun fmt(us: Long): String {
            val s = us / 1_000_000L
            return "%d:%02d".format(s / 60, s % 60)
        }
    }
}
