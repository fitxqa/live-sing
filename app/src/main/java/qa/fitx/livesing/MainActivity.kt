package qa.fitx.livesing

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class Mode { NONE, YOUTUBE, LOCAL }

    private lateinit var web: WebView
    private lateinit var etQuery: EditText
    private lateinit var tvHeadset: TextView
    private lateinit var tvSong: TextView
    private lateinit var tvTimeCur: TextView
    private lateinit var tvTimeDur: TextView
    private lateinit var seek: SeekBar
    private lateinit var musicBar: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnModeZero: MaterialButton
    private lateinit var btnModeFx: MaterialButton
    private lateinit var fxBox: LinearLayout
    private lateinit var btnRecord: MaterialButton
    private lateinit var prefs: SharedPreferences
    private lateinit var audioManager: AudioManager

    private val engine = VoiceEngine()
    private val handler = Handler(Looper.getMainLooper())

    private var mode = Mode.NONE
    private var fxMode = false
    private var player: MediaPlayer? = null
    private var userSeeking = false
    private var curMs = 0L
    private var durMs = 0L
    private var isPlaying = false
    private var embedVideoId: String? = null
    private var forcePage = false

    private var wasRecording = false
    private var tickCount = 0
    private var previewPlayer: MediaPlayer? = null
    private var previewUri: Uri? = null
    private var recListBox: LinearLayout? = null
    private var afterMic: (() -> Unit)? = null

    // ---------- launchers ----------

    private val pickSong = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadLocalSong(uri)
    }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val next = afterMic
        afterMic = null
        if (ok) next?.invoke() else toast("Microphone permission is needed")
    }

    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val askProjection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) startRecorder(r.resultCode, data)
        else toast("Recording needs the \"Start now\" permission")
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        web = findViewById(R.id.web)
        etQuery = findViewById(R.id.etQuery)
        tvHeadset = findViewById(R.id.tvHeadset)
        tvSong = findViewById(R.id.tvSong)
        tvTimeCur = findViewById(R.id.tvTimeCur)
        tvTimeDur = findViewById(R.id.tvTimeDur)
        seek = findViewById(R.id.seek)
        btnPlay = findViewById(R.id.btnPlay)
        btnModeZero = findViewById(R.id.btnModeZero)
        btnModeFx = findViewById(R.id.btnModeFx)
        fxBox = findViewById(R.id.fxBox)
        btnRecord = findViewById(R.id.btnRecord)

        setupWebView()

        findViewById<Button>(R.id.btnGo).setOnClickListener { goSearch() }
        etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { goSearch(); true } else false
        }
        findViewById<Button>(R.id.btnFile).setOnClickListener { pickSong.launch(arrayOf("audio/*")) }
        btnPlay.setOnClickListener { togglePlay() }
        findViewById<Button>(R.id.btnBack).setOnClickListener { seekBy(-10) }
        findViewById<Button>(R.id.btnFwd).setOnClickListener { seekBy(10) }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser && durMs > 0) tvTimeCur.text = fmt(durMs * p / 1000)
            }
            override fun onStartTrackingTouch(s: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                userSeeking = false
                if (durMs > 0) seekToMs(durMs * s.progress / 1000)
            }
        })

        musicBar = addSlider(findViewById(R.id.musicBox), "🎵 Music", prefs.getInt("music", 60)) {
            applyMusicVolume(); prefs.edit().putInt("music", it).apply()
        }

        engine.voice = prefs.getInt("voice", 60)
        engine.reverb = prefs.getInt("reverb", 25)
        fxBox.addView(TextView(this).apply {
            text = "Mute the mic inside TikTok in this mode"
            textSize = 11f
            setTextColor(Color.parseColor("#777777"))
        })
        addSlider(fxBox, "🎤 Voice", engine.voice) {
            engine.voice = it; engine.apply(); prefs.edit().putInt("voice", it).apply()
        }
        addSlider(fxBox, "✨ Reverb", engine.reverb) {
            engine.reverb = it; engine.apply(); prefs.edit().putInt("reverb", it).apply()
        }

        btnModeZero.setOnClickListener { setFxMode(false) }
        btnModeFx.setOnClickListener { setFxMode(true) }
        showMode(false)

        btnRecord.setOnClickListener { onRecordClick() }
        findViewById<Button>(R.id.btnRecordings).setOnClickListener { showRecordings() }
        findViewById<Button>(R.id.btnLive).setOnClickListener { showLiveHelp() }

        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        updateHeadset()
        handler.post(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        engine.stop()
        previewPlayer?.release()
        player?.release()
        player = null
        web.destroy()
        super.onDestroy()
    }

    // ---------- singing mode ----------

    private fun showMode(fx: Boolean) {
        fxMode = fx
        fxBox.visibility = if (fx) View.VISIBLE else View.GONE
        val orange = ContextCompat.getColor(this, R.color.orange)
        for ((b, on) in listOf(btnModeZero to !fx, btnModeFx to fx)) {
            b.strokeWidth = dp(if (on) 2 else 1)
            b.strokeColor = ColorStateList.valueOf(if (on) orange else Color.parseColor("#DDDDDD"))
            b.setTextColor(if (on) orange else Color.parseColor("#555555"))
        }
    }

    private fun setFxMode(fx: Boolean) {
        if (RecState.recording) { toast("Stop recording first"); return }
        if (!fx) {
            engine.stop()
            showMode(false)
            return
        }
        withMic { confirmHeadsetThen { startFx() } }
    }

    private fun startFx() {
        if (engine.start()) showMode(true)
        else { toast("Couldn't open the microphone. Close other apps using it."); showMode(false) }
    }

    private fun withMic(next: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) next()
        else { afterMic = next; askMic.launch(Manifest.permission.RECORD_AUDIO) }
    }

    private fun confirmHeadsetThen(next: () -> Unit) {
        when (headsetType()) {
            HEADSET_WIRED -> next()
            HEADSET_BT -> AlertDialog.Builder(this)
                .setTitle("Bluetooth headphones")
                .setMessage("Bluetooth adds delay. Wired headphones are best for effects mode.")
                .setPositiveButton("Continue") { _, _ -> next() }
                .setNegativeButton("Cancel", null).show()
            else -> AlertDialog.Builder(this)
                .setTitle("No headphones")
                .setMessage("Plug in wired headphones first, or the speaker will howl into the mic.")
                .setPositiveButton("Continue anyway") { _, _ -> next() }
                .setNegativeButton("Cancel", null).show()
        }
    }

    // ---------- YouTube ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.setBackgroundColor(Color.BLACK)
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (embedVideoId == null && !forcePage && url != null) {
                    val id = youtubeId(url)
                    if (id != null) handler.post { loadEmbed(id) }
                }
            }
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                if (embedVideoId == null) view.evaluateJavascript(PAGE_CONTROL_JS, null)
            }
        }
    }

    private fun goSearch() {
        val text = etQuery.text.toString().trim()
        if (text.isEmpty()) { toast("Type a song name or paste a YouTube link"); return }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(etQuery.windowToken, 0)
        stopLocal()
        mode = Mode.YOUTUBE
        web.visibility = View.VISIBLE
        tvSong.visibility = View.GONE
        forcePage = false
        val id = youtubeId(text)
        when {
            id != null -> loadEmbed(id)
            text.startsWith("http") -> { embedVideoId = null; web.loadUrl(text) }
            else -> {
                embedVideoId = null
                web.loadUrl("https://m.youtube.com/results?search_query=" + URLEncoder.encode("$text karaoke", "UTF-8"))
                toast("Tap a karaoke video to play it")
            }
        }
    }

    private fun loadEmbed(id: String) {
        embedVideoId = id
        mode = Mode.YOUTUBE
        web.visibility = View.VISIBLE
        tvSong.visibility = View.GONE
        val html = EMBED_HTML.replace("__ID__", id).replace("__VOL__", musicBar.progress.toString())
        web.loadDataWithBaseURL("$EMBED_ORIGIN/", html, "text/html", "utf-8", null)
    }

    inner class Bridge {
        @JavascriptInterface
        fun onYtError(code: Int) {
            runOnUiThread {
                val id = embedVideoId ?: return@runOnUiThread
                toast("Opening the YouTube page for this video")
                embedVideoId = null
                forcePage = true
                web.loadUrl("https://m.youtube.com/watch?v=$id")
            }
        }
    }

    private fun js(cmd: String, arg: Number = 0) {
        web.evaluateJavascript("if(typeof ctl=='function')ctl('$cmd',$arg);", null)
    }

    // ---------- phone songs ----------

    private fun loadLocalSong(uri: Uri) {
        stopLocal()
        web.loadUrl("about:blank")
        web.visibility = View.GONE
        tvSong.visibility = View.VISIBLE
        embedVideoId = null
        try {
            val mp = MediaPlayer()
            mp.setDataSource(this, uri)
            mp.setOnCompletionListener { isPlaying = false; btnPlay.text = "Play" }
            mp.prepare()
            player = mp
            mode = Mode.LOCAL
            durMs = mp.duration.toLong()
            applyMusicVolume()
            tvSong.text = "🎵 " + (displayName(uri)?.substringBeforeLast('.') ?: "Phone song")
            mp.start()
            isPlaying = true
            btnPlay.text = "Pause"
        } catch (e: Exception) {
            player = null
            mode = Mode.NONE
            toast("Can't play this file")
        }
    }

    private fun stopLocal() {
        player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        player = null
        isPlaying = false
        btnPlay.text = "Play"
    }

    // ---------- transport ----------

    private fun togglePlay() {
        when (mode) {
            Mode.LOCAL -> {
                val mp = player ?: return
                if (mp.isPlaying) { mp.pause(); isPlaying = false; btnPlay.text = "Play" }
                else { mp.start(); isPlaying = true; btnPlay.text = "Pause" }
            }
            Mode.YOUTUBE -> js("toggle")
            Mode.NONE -> toast("Pick a song first")
        }
    }

    private fun seekBy(sec: Int) {
        when (mode) {
            Mode.LOCAL -> seekToMs((curMs + sec * 1000L).coerceIn(0, durMs))
            Mode.YOUTUBE -> js("seekBy", sec)
            Mode.NONE -> {}
        }
    }

    private fun seekToMs(ms: Long) {
        when (mode) {
            Mode.LOCAL -> player?.seekTo(ms.toInt())
            Mode.YOUTUBE -> js("seekTo", ms / 1000.0)
            Mode.NONE -> {}
        }
        curMs = ms
    }

    private fun applyMusicVolume() {
        val v = musicBar.progress
        player?.setVolume(v / 100f, v / 100f)
        if (mode == Mode.YOUTUBE) js("vol", v)
    }

    private val ticker = object : Runnable {
        override fun run() {
            when (mode) {
                Mode.LOCAL -> player?.let {
                    try { curMs = it.currentPosition.toLong(); durMs = it.duration.toLong() } catch (_: Exception) {}
                    showTime()
                }
                Mode.YOUTUBE -> web.evaluateJavascript("(typeof ctlTime=='function')?ctlTime():'0,0,0'") { r ->
                    val parts = r.trim('"').split(",")
                    if (parts.size == 3) {
                        curMs = ((parts[0].toDoubleOrNull() ?: 0.0) * 1000).toLong()
                        durMs = ((parts[1].toDoubleOrNull() ?: 0.0) * 1000).toLong()
                        val playing = parts[2] == "1"
                        if (playing != isPlaying) { isPlaying = playing; btnPlay.text = if (playing) "Pause" else "Play" }
                        showTime()
                    }
                }
                Mode.NONE -> {}
            }
            updateRecording()
            if (++tickCount % 5 == 0) engine.tune()
            handler.postDelayed(this, 200)
        }
    }

    private fun showTime() {
        if (!userSeeking) {
            tvTimeCur.text = fmt(curMs)
            seek.progress = if (durMs > 0) (curMs * 1000 / durMs).toInt() else 0
        }
        tvTimeDur.text = fmt(durMs)
    }

    // ---------- recording ----------

    private fun onRecordClick() {
        if (RecState.recording) {
            RecorderService.stop(this)
            btnRecord.text = "Saving…"
            return
        }
        if (Build.VERSION.SDK_INT < 29) { toast("Recording needs Android 10 or newer"); return }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val launch = {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            askProjection.launch(mpm.createScreenCaptureIntent())
        }
        if (fxMode) launch() else withMic(launch)
    }

    private fun startRecorder(code: Int, data: Intent) {
        val raw = if (mode == Mode.LOCAL) tvSong.text.toString().removePrefix("🎵 ") else "Live Sing"
        val i = Intent(this, RecorderService::class.java)
            .putExtra(RecorderService.EXTRA_CODE, code)
            .putExtra(RecorderService.EXTRA_DATA, data)
            .putExtra(RecorderService.EXTRA_TITLE, raw)
            .putExtra(RecorderService.EXTRA_WITH_MIC, !fxMode)
        ContextCompat.startForegroundService(this, i)
        if (fxMode) { engine.capturable = true; engine.restart() }
        if (mode != Mode.NONE) handler.postDelayed({ seekToMs(0); if (!isPlaying) togglePlay() }, 700)
    }

    private fun updateRecording() {
        val rec = RecState.recording
        if (rec) {
            val sec = (SystemClock.elapsedRealtime() - RecState.startMs) / 1000
            if (btnRecord.text.toString() != "Saving…") btnRecord.text = "⏹ Stop  %02d:%02d".format(sec / 60, sec % 60)
        }
        if (wasRecording && !rec) {
            btnRecord.text = "⏺ Record"
            if (engine.capturable) { engine.capturable = false; engine.restart() }
            RecState.error?.let { toast(it); RecState.error = null }
            if (RecState.lastSaved != null) { toast("Saved in My recordings"); RecState.lastSaved = null }
            recListBox?.let { fillRecordings(it) }
        } else if (!rec && btnRecord.text.toString() == "Saving…") {
            btnRecord.text = "⏺ Record"
            RecState.error?.let { toast(it); RecState.error = null }
        }
        wasRecording = rec
    }

    private data class RecItem(val uri: Uri, val name: String, val date: Long, val durMs: Long)

    private fun queryRecordings(): List<RecItem> {
        val items = mutableListOf<RecItem>()
        if (Build.VERSION.SDK_INT < 29) return items
        try {
            val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val proj = arrayOf(
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.DURATION
            )
            contentResolver.query(col, proj, "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Music/LiveSing%"), "${MediaStore.Audio.Media.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    items.add(RecItem(ContentUris.withAppendedId(col, c.getLong(0)), c.getString(1) ?: "Recording",
                        c.getLong(2) * 1000, c.getLong(3)))
                }
            }
        } catch (_: Exception) {}
        return items
    }

    private fun showRecordings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val scroll = ScrollView(this).apply { addView(box) }
        recListBox = box
        fillRecordings(box)
        AlertDialog.Builder(this)
            .setTitle("My recordings")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setOnDismissListener { recListBox = null; stopPreview() }
            .show()
    }

    private fun fillRecordings(box: LinearLayout) {
        box.removeAllViews()
        val items = queryRecordings()
        if (items.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "No recordings yet"; textSize = 14f
                setTextColor(Color.parseColor("#777777")); setPadding(dp(12), dp(12), dp(12), dp(12))
            })
            return
        }
        val df = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        for (item in items) {
            val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(6), dp(8), dp(6)) }
            wrap.addView(TextView(this).apply {
                text = item.name.removeSuffix(".m4a"); textSize = 14f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.parseColor("#222222"))
            })
            wrap.addView(TextView(this).apply {
                text = "${df.format(Date(item.date))} · ${fmt(item.durMs)}"; textSize = 11f
                setTextColor(Color.parseColor("#777777"))
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun small(label: String, onClick: () -> Unit) = MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = label; textSize = 12f; minWidth = 0; minimumWidth = 0
                setPadding(dp(8), 0, dp(8), 0)
                setOnClickListener { onClick() }
            }
            row.addView(small(if (previewUri == item.uri) "■ Stop" else "▶ Play") { togglePreview(item.uri) })
            row.addView(small("TikTok") { shareToTikTok(item) })
            row.addView(small("Share") { shareRecording(item.uri) })
            row.addView(small("Delete") { deleteRecording(item) })
            wrap.addView(row)
            box.addView(wrap)
            box.addView(View(this).apply { setBackgroundColor(Color.parseColor("#EEEEEE")) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
        }
    }

    private fun stopPreview() {
        previewPlayer?.release()
        previewPlayer = null
        previewUri = null
    }

    private fun togglePreview(uri: Uri) {
        if (previewUri == uri) stopPreview()
        else {
            stopPreview()
            try {
                val mp = MediaPlayer()
                mp.setDataSource(this, uri)
                mp.setOnCompletionListener { stopPreview(); recListBox?.let { fillRecordings(it) } }
                mp.prepare()
                mp.start()
                previewPlayer = mp
                previewUri = uri
            } catch (e: Exception) { toast("Can't play this recording") }
        }
        recListBox?.let { fillRecordings(it) }
    }

    private fun shareRecording(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private fun deleteRecording(item: RecItem) {
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage(item.name.removeSuffix(".m4a"))
            .setPositiveButton("Delete") { _, _ ->
                if (previewUri == item.uri) stopPreview()
                try { contentResolver.delete(item.uri, null, null) } catch (_: Exception) { toast("Couldn't delete") }
                recListBox?.let { fillRecordings(it) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- TikTok ----------

    private val tiktokPackages = listOf(
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go",
        "com.tiktok.lite.go", "com.ss.android.ugc.aweme"
    )


    private fun shareToTikTok(item: RecItem) {
        if (Build.VERSION.SDK_INT < 29) { toast("Needs Android 10 or newer"); return }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(this).apply { text = "Making video for TikTok… 0%"; textSize = 14f }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(label); addView(bar)
        }
        val dlg = AlertDialog.Builder(this).setView(box).setCancelable(false).show()
        val title = item.name.removeSuffix(".m4a")
        Thread {
            try {
                val video = VideoMaker.make(this, item.uri, title) { pct ->
                    runOnUiThread { bar.progress = pct; label.text = "Making video for TikTok… $pct%" }
                }
                runOnUiThread {
                    dlg.dismiss()
                    shareVideo(video)
                }
            } catch (e: Exception) {
                runOnUiThread { dlg.dismiss(); toast("Couldn't make video: ${e.message ?: "error"}") }
            }
        }.start()
    }

    private fun shareVideo(video: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, video)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri("video", video)
        AlertDialog.Builder(this)
            .setTitle("Video ready")
            .setMessage("Saved in Movies/LiveSing.\n\nTap Share and choose TikTok. If TikTok isn't in the list, open TikTok → + → Upload and pick the video from your gallery.")
            .setPositiveButton("Share") { _, _ ->
                try {
                    startActivity(Intent.createChooser(send, "Share to TikTok").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: Exception) {
                    toast("Couldn't open share menu")
                }
            }
            .setNeutralButton("Open TikTok") { _, _ -> openTikTok() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showLiveHelp() {
        val steps = if (fxMode)
            "Mode: With effects\n\n" +
                "1. Start your song here.\n\n" +
                "2. Open TikTok → + → LIVE → Mobile gaming (screen share) → Go LIVE.\n\n" +
                "3. In TikTok LIVE, MUTE the mic (your voice comes from this app).\n\n" +
                "4. Come back to Live Sing and keep it on screen while you sing."
        else
            "Mode: Zero delay\n\n" +
                "1. Start your song here.\n\n" +
                "2. Open TikTok → + → LIVE → Mobile gaming (screen share) → Go LIVE.\n\n" +
                "3. Keep TikTok's mic ON – it takes your voice directly, no delay.\n\n" +
                "4. Come back to Live Sing and keep it on screen while you sing.\n\n" +
                "Don't press Record while live in this mode."
        AlertDialog.Builder(this)
            .setTitle("Go live on TikTok")
            .setMessage(steps)
            .setPositiveButton("Open TikTok") { _, _ -> openTikTok() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openTikTok() {
        // 1. Normal launch
        for (p in tiktokPackages) {
            val i = packageManager.getLaunchIntentForPackage(p)
            if (i != null) {
                try {
                    startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    toast("Opening TikTok…")
                    return
                } catch (_: Exception) {}
            }
        }
        // 2. Any launcher activity of a TikTok package
        try {
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val match = packageManager.queryIntentActivities(main, 0)
                .firstOrNull { it.activityInfo.packageName in tiktokPackages || it.activityInfo.packageName.contains("tiktok") }
            if (match != null) {
                startActivity(Intent(main).setClassName(match.activityInfo.packageName, match.activityInfo.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                toast("Opening TikTok…")
                return
            }
        } catch (_: Exception) {}
        // 3. TikTok link (opens the app if installed)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.tiktok.com/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {}
        toast("Couldn't find TikTok. Open it from your home screen.")
    }

    // ---------- headset ----------

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = updateHeadset()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = updateHeadset()
    }

    private fun headsetType(): Int {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (outs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }) return HEADSET_WIRED
        if (outs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26
            }) return HEADSET_BT
        return HEADSET_NONE
    }

    private fun updateHeadset() {
        when (headsetType()) {
            HEADSET_WIRED -> { tvHeadset.text = "🎧 Wired"; tvHeadset.setTextColor(Color.parseColor("#2E7D32")) }
            HEADSET_BT -> { tvHeadset.text = "🎧 Bluetooth"; tvHeadset.setTextColor(Color.parseColor("#E65100")) }
            else -> { tvHeadset.text = "No headset"; tvHeadset.setTextColor(Color.parseColor("#C62828")) }
        }
    }

    // ---------- helpers ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun addSlider(parent: LinearLayout, label: String, value: Int, onChange: (Int) -> Unit): SeekBar {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(TextView(this).apply { text = label; textSize = 13f },
            LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT))
        val bar = SeekBar(this).apply { max = 100; progress = value }
        row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val v = TextView(this).apply { text = value.toString(); textSize = 13f; gravity = Gravity.END }
        row.addView(v, LinearLayout.LayoutParams(dp(32), LinearLayout.LayoutParams.WRAP_CONTENT))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { v.text = p.toString(); onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        parent.addView(row)
        return bar
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    companion object {
        private const val HEADSET_NONE = 0
        private const val HEADSET_WIRED = 1
        private const val HEADSET_BT = 2

        private const val EMBED_ORIGIN = "https://livesing.fitx.qa"

        private val ID_PATTERNS = listOf(
            Regex("[?&]v=([A-Za-z0-9_-]{11})"),
            Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Regex("/(?:shorts|embed|live)/([A-Za-z0-9_-]{11})")
        )

        fun youtubeId(s: String): String? {
            if (!s.contains("youtu")) return null
            for (p in ID_PATTERNS) p.find(s)?.let { return it.groupValues[1] }
            return null
        }

        private val EMBED_HTML = """
<!DOCTYPE html><html><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#000}#p{width:100%;height:100%}</style>
</head><body><div id="p"></div>
<script src="https://www.youtube.com/iframe_api"></script>
<script>
var player;
function onYouTubeIframeAPIReady(){
  player=new YT.Player('p',{videoId:'__ID__',
    playerVars:{playsinline:1,autoplay:1,rel:0,modestbranding:1,origin:'$EMBED_ORIGIN'},
    events:{
      onReady:function(e){e.target.setVolume(__VOL__);e.target.playVideo();},
      onError:function(e){Android.onYtError(e.data);}
    }});
}
function ctl(c,a){
  if(!player||!player.getPlayerState)return;
  if(c=='toggle'){player.getPlayerState()==1?player.pauseVideo():player.playVideo();}
  else if(c=='seekBy'){player.seekTo(player.getCurrentTime()+a,true);}
  else if(c=='seekTo'){player.seekTo(a,true);}
  else if(c=='vol'){player.setVolume(a);}
}
function ctlTime(){
  if(!player||!player.getCurrentTime)return '0,0,0';
  return player.getCurrentTime()+','+player.getDuration()+','+(player.getPlayerState()==1?1:0);
}
</script></body></html>
"""

        private const val PAGE_CONTROL_JS = """
(function(){
  function v(){return document.querySelector('video');}
  window.ctl=function(c,a){var x=v();if(!x)return;
    if(c=='toggle'){x.paused?x.play():x.pause();}
    else if(c=='seekBy'){x.currentTime=Math.max(0,x.currentTime+a);}
    else if(c=='seekTo'){x.currentTime=a;}
    else if(c=='vol'){x.volume=Math.min(1,Math.max(0,a/100));}
  };
  window.ctlTime=function(){var x=v();if(!x)return '0,0,0';
    return x.currentTime+','+(isFinite(x.duration)?x.duration:0)+','+(x.paused?0:1);};
})();
"""
    }
}
