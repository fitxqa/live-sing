package qa.fitx.livesing

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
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
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.URLEncoder
import kotlin.math.pow

class MainActivity : AppCompatActivity() {

    private enum class Mode { NONE, YOUTUBE, LOCAL }

    private lateinit var web: WebView
    private lateinit var etQuery: EditText
    private lateinit var tvHeadset: TextView
    private lateinit var tvSong: TextView
    private lateinit var tvPrev: TextView
    private lateinit var tvCur: TextView
    private lateinit var tvNext: TextView
    private lateinit var tvTimeCur: TextView
    private lateinit var tvTimeDur: TextView
    private lateinit var tvKey: TextView
    private lateinit var seek: SeekBar
    private lateinit var musicBar: SeekBar
    private lateinit var micLevel: ProgressBar
    private lateinit var btnPlay: Button
    private lateinit var btnMic: Button

    private val engine = VoiceEngine()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager

    private var mode = Mode.NONE
    private var player: MediaPlayer? = null
    private var lyrics: List<LrcLine> = emptyList()
    private var lastLyricIndex = -2
    private var keySemis = 0
    private var userSeeking = false
    private var curMs = 0L
    private var durMs = 0L
    private var isPlaying = false

    private var embedVideoId: String? = null
    private var forcePage = false

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var tvMicState: TextView
    private lateinit var tvRecTime: TextView
    private lateinit var btnRecord: Button
    private lateinit var swAutoRec: MaterialSwitch
    private lateinit var recList: LinearLayout
    private val presetButtons = LinkedHashMap<String, MaterialButton>()
    private val sliders = HashMap<String, SeekBar>()
    private val switches = HashMap<String, MaterialSwitch>()
    private var applyingPreset = false
    private var previewPlayer: MediaPlayer? = null
    private var previewUri: Uri? = null
    private var wasRecording = false
    private var tickCount = 0

    // ---------- file pickers / permission ----------

    private val pickSong = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadLocalSong(uri)
    }

    private val pickLyrics = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadLyrics(uri)
    }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startMicChecked() else toast("Microphone permission is needed to sing")
    }

    // ---------- lifecycle ----------

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager

        web = findViewById(R.id.web)
        etQuery = findViewById(R.id.etQuery)
        tvHeadset = findViewById(R.id.tvHeadset)
        tvSong = findViewById(R.id.tvSong)
        tvPrev = findViewById(R.id.tvPrev)
        tvCur = findViewById(R.id.tvCur)
        tvNext = findViewById(R.id.tvNext)
        tvTimeCur = findViewById(R.id.tvTimeCur)
        tvTimeDur = findViewById(R.id.tvTimeDur)
        tvKey = findViewById(R.id.tvKey)
        seek = findViewById(R.id.seek)
        micLevel = findViewById(R.id.micLevel)
        btnPlay = findViewById(R.id.btnPlay)
        btnMic = findViewById(R.id.btnMic)
        tvMicState = findViewById(R.id.tvMicState)
        tvRecTime = findViewById(R.id.tvRecTime)
        btnRecord = findViewById(R.id.btnRecord)
        swAutoRec = findViewById(R.id.swAutoRec)
        recList = findViewById(R.id.recList)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        engine.s = VoiceSettings.load(prefs)

        setupWebView()

        findViewById<Button>(R.id.btnGo).setOnClickListener { goSearch() }
        etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { goSearch(); true } else false
        }
        findViewById<Button>(R.id.btnFile).setOnClickListener { pickSong.launch(arrayOf("audio/*")) }
        findViewById<Button>(R.id.btnLrc).setOnClickListener { pickLyrics.launch(arrayOf("*/*")) }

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

        val musicBox = findViewById<LinearLayout>(R.id.musicBox)
        musicBar = addSlider(musicBox, "🎵 Music", prefs.getInt("music", 60), { it.toString() }) {
            applyMusicVolume(); prefs.edit().putInt("music", it).apply()
        }
        setupVoiceUi()
        setupRecordingUi()

        findViewById<Button>(R.id.btnKeyDown).setOnClickListener { changeKey(-1) }
        findViewById<Button>(R.id.btnKeyUp).setOnClickListener { changeKey(1) }

        btnMic.setOnClickListener {
            if (engine.isRunning) stopMic() else requestMic()
        }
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
        hideKeyboard()
        stopLocal()
        mode = Mode.YOUTUBE
        web.visibility = View.VISIBLE
        forcePage = false
        val id = youtubeId(text)
        when {
            id != null -> loadEmbed(id)
            text.startsWith("http") -> { embedVideoId = null; web.loadUrl(text) }
            else -> {
                embedVideoId = null
                val q = URLEncoder.encode("$text karaoke", "UTF-8")
                web.loadUrl("https://m.youtube.com/results?search_query=$q")
                tvSong.text = "Tap a karaoke video to play it"
            }
        }
    }

    private fun loadEmbed(id: String) {
        embedVideoId = id
        mode = Mode.YOUTUBE
        web.visibility = View.VISIBLE
        val vol = musicBar.progress
        val html = EMBED_HTML.replace("__ID__", id).replace("__VOL__", vol.toString())
        web.loadDataWithBaseURL(EMBED_ORIGIN + "/", html, "text/html", "utf-8", null)
        tvSong.text = "YouTube karaoke"
    }

    inner class Bridge {
        @JavascriptInterface
        fun onYtError(code: Int) {
            runOnUiThread {
                val id = embedVideoId ?: return@runOnUiThread
                toast("This video won't play inside the app – opening YouTube page")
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
            tvSong.text = displayName(uri) ?: "Phone song"
            playLocal()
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

    private fun playLocal() {
        val mp = player ?: return
        mp.start()
        applyPitch()
        isPlaying = true
        btnPlay.text = "Pause"
    }

    private fun applyPitch() {
        val mp = player ?: return
        if (!mp.isPlaying) return
        try {
            val pitch = 2.0.pow(keySemis / 12.0).toFloat()
            mp.playbackParams = mp.playbackParams.setPitch(pitch).setSpeed(1f)
        } catch (_: Exception) {}
    }

    private fun changeKey(d: Int) {
        keySemis = (keySemis + d).coerceIn(-6, 6)
        tvKey.text = if (keySemis > 0) "+$keySemis" else "$keySemis"
        if (mode == Mode.YOUTUBE) toast("Key change works for phone songs only")
        applyPitch()
    }

    // ---------- lyrics ----------

    private fun loadLyrics(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            lyrics = Lrc.parse(text)
            lastLyricIndex = -2
            if (lyrics.isEmpty()) toast("No timed lyrics found (needs an .lrc file)")
            else toast("Lyrics loaded: ${lyrics.size} lines")
        } catch (e: Exception) {
            toast("Can't read lyrics file")
        }
    }

    private fun updateLyrics() {
        if (lyrics.isEmpty()) return
        val i = Lrc.indexAt(lyrics, curMs)
        if (i == lastLyricIndex) return
        lastLyricIndex = i
        tvPrev.text = lyrics.getOrNull(i - 1)?.text ?: ""
        tvCur.text = lyrics.getOrNull(i)?.text ?: "♪"
        tvNext.text = lyrics.getOrNull(i + 1)?.text ?: ""
    }

    // ---------- transport ----------

    private fun togglePlay() {
        when (mode) {
            Mode.LOCAL -> {
                val mp = player ?: return
                if (mp.isPlaying) { mp.pause(); isPlaying = false; btnPlay.text = "Play" } else playLocal()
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
        lastLyricIndex = -2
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
                    try {
                        curMs = it.currentPosition.toLong()
                        durMs = it.duration.toLong()
                    } catch (_: Exception) {}
                    showTime()
                }
                Mode.YOUTUBE -> web.evaluateJavascript(
                    "(typeof ctlTime=='function')?ctlTime():'0,0,0'"
                ) { r ->
                    val parts = r.trim('"').split(",")
                    if (parts.size == 3) {
                        curMs = ((parts[0].toDoubleOrNull() ?: 0.0) * 1000).toLong()
                        durMs = ((parts[1].toDoubleOrNull() ?: 0.0) * 1000).toLong()
                        val playing = parts[2] == "1"
                        if (playing != isPlaying) {
                            isPlaying = playing
                            btnPlay.text = if (playing) "Pause" else "Play"
                        }
                        showTime()
                    }
                }
                Mode.NONE -> {}
            }
            updateMicMeter()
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
        updateLyrics()
    }

    // ---------- mic ----------

    private fun requestMic() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) startMicChecked()
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startMicChecked() {
        when (headsetType()) {
            HEADSET_WIRED -> startMic()
            HEADSET_BT -> AlertDialog.Builder(this)
                .setTitle("Bluetooth headphones")
                .setMessage("Bluetooth adds delay, so your voice will sound late. Wired headphones work best.")
                .setPositiveButton("Start anyway") { _, _ -> startMic() }
                .setNegativeButton("Cancel", null).show()
            else -> AlertDialog.Builder(this)
                .setTitle("No headphones")
                .setMessage("Without headphones the speaker sound goes back into the mic and makes a loud howl. Plug in wired headphones first.")
                .setPositiveButton("Start anyway") { _, _ -> startMic() }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun startMic() {
        engine.s.save(prefs)
        if (engine.start()) {
            btnMic.text = "Mic ON – tap to stop"
            btnMic.setTextColor(ContextCompat.getColor(this, R.color.orange))
        } else toast("Couldn't open the microphone. Close other apps using it and try again.")
    }

    private fun stopMic() {
        engine.stop()
        btnMic.text = "Mic OFF – tap to start"
        btnMic.setTextColor(ContextCompat.getColor(this, R.color.orange))
    }

    private fun updateMicMeter() {
        if (!engine.isRunning) {
            micLevel.progress = 0
            tvMicState.text = "Mic off"
            tvMicState.setTextColor(Color.parseColor("#777777"))
            return
        }
        val lv = engine.level
        micLevel.progress = (lv * 400).toInt().coerceIn(0, 100)
        when {
            lv < 0.004f -> { tvMicState.text = "Listening…"; tvMicState.setTextColor(Color.parseColor("#777777")) }
            lv < 0.015f -> { tvMicState.text = "Too soft"; tvMicState.setTextColor(Color.parseColor("#E65100")) }
            lv > 0.30f -> { tvMicState.text = "Too loud"; tvMicState.setTextColor(Color.parseColor("#C62828")) }
            else -> { tvMicState.text = "Good level"; tvMicState.setTextColor(Color.parseColor("#2E7D32")) }
        }
    }

    // ---------- voice effects ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun addSlider(
        parent: LinearLayout, label: String, value: Int,
        show: (Int) -> String, onChange: (Int) -> Unit
    ): SeekBar {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val tv = TextView(this).apply { text = label; textSize = 13f }
        row.addView(tv, LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT))
        val bar = SeekBar(this).apply { max = 100; progress = value }
        row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val v = TextView(this).apply { text = show(value); textSize = 13f; gravity = Gravity.END }
        row.addView(v, LinearLayout.LayoutParams(dp(34), LinearLayout.LayoutParams.WRAP_CONTENT))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                v.text = show(p); onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        parent.addView(row)
        return bar
    }

    private fun dbLabel(v: Int): String {
        val db = Math.round((v - 50) / 50f * 9f)
        return if (db > 0) "+$db" else "$db"
    }

    private fun setupVoiceUi() {
        val s = engine.s
        // Preset buttons, 2 per row
        val presetBox = findViewById<LinearLayout>(R.id.presetBox)
        val names = VoiceSettings.PRESETS.keys.toList() + "Custom"
        var row: LinearLayout? = null
        names.forEachIndexed { i, name ->
            if (i % 2 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                presetBox.addView(row)
            }
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = name
                textSize = 13f
                setOnClickListener { selectPreset(name) }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (i % 2 == 1) lp.marginStart = dp(6)
            row!!.addView(b, lp)
            presetButtons[name] = b
        }

        val box = findViewById<LinearLayout>(R.id.sliderBox)
        val pct: (Int) -> String = { it.toString() }
        sliders["voice"] = addSlider(box, "🎤 Voice", s.voice, pct) { s.voice = it; voiceChanged() }
        sliders["reverb"] = addSlider(box, "✨ Reverb", s.reverb, pct) { s.reverb = it; voiceChanged() }
        sliders["room"] = addSlider(box, "🏛 Room size", s.room, pct) { s.room = it; voiceChanged() }
        sliders["echo"] = addSlider(box, "〰 Echo", s.echo, pct) { s.echo = it; voiceChanged() }
        sliders["bass"] = addSlider(box, "🔈 Bass", s.bass, ::dbLabel) { s.bass = it; voiceChanged() }
        sliders["treble"] = addSlider(box, "🔔 Treble", s.treble, ::dbLabel) { s.treble = it; voiceChanged() }

        val tb = findViewById<LinearLayout>(R.id.toggleBox)
        switches["auto"] = addToggle(tb, "Auto level", "Keeps soft and loud notes even", s.autoLevel) { s.autoLevel = it; voiceChanged() }
        switches["noise"] = addToggle(tb, "Noise cut", "Silences room noise between lines", s.noiseCut) { s.noiseCut = it; voiceChanged() }
        switches["clarity"] = addToggle(tb, "Clarity", "Brighter, clearer words", s.clarity) { s.clarity = it; voiceChanged() }
        switches["low"] = addToggle(tb, "Low delay mode", "Fastest monitoring in headphones", s.lowDelay) {
            s.lowDelay = it; s.save(prefs); engine.restart()
        }
        highlightPreset(s.preset)
        engine.apply()
    }

    private fun addToggle(parent: LinearLayout, title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch {
        val sw = MaterialSwitch(this).apply {
            text = "$title\n$sub"
            textSize = 13f
            isChecked = on
            setOnCheckedChangeListener { _, c -> onChange(c) }
        }
        parent.addView(sw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return sw
    }

    private fun voiceChanged() {
        if (!applyingPreset && engine.s.preset != "Custom") {
            engine.s.preset = "Custom"
            highlightPreset("Custom")
        }
        engine.apply()
        engine.s.save(prefs)
    }

    private fun selectPreset(name: String) {
        val p = VoiceSettings.PRESETS[name]
        if (p == null) { highlightPreset("Custom"); engine.s.preset = "Custom"; engine.s.save(prefs); return }
        applyingPreset = true
        val s = engine.s
        s.voice = p.voice; s.reverb = p.reverb; s.room = p.room; s.echo = p.echo
        s.bass = p.bass; s.treble = p.treble
        s.autoLevel = p.autoLevel; s.noiseCut = p.noiseCut; s.clarity = p.clarity
        s.preset = name
        sliders["voice"]?.progress = s.voice
        sliders["reverb"]?.progress = s.reverb
        sliders["room"]?.progress = s.room
        sliders["echo"]?.progress = s.echo
        sliders["bass"]?.progress = s.bass
        sliders["treble"]?.progress = s.treble
        switches["auto"]?.isChecked = s.autoLevel
        switches["noise"]?.isChecked = s.noiseCut
        switches["clarity"]?.isChecked = s.clarity
        applyingPreset = false
        highlightPreset(name)
        engine.apply()
        s.save(prefs)
    }

    private fun highlightPreset(name: String) {
        val orange = ContextCompat.getColor(this, R.color.orange)
        for ((n, b) in presetButtons) {
            if (n == name) {
                b.strokeWidth = dp(2)
                b.strokeColor = ColorStateList.valueOf(orange)
                b.setTextColor(orange)
            } else {
                b.strokeWidth = dp(1)
                b.strokeColor = ColorStateList.valueOf(Color.parseColor("#DDDDDD"))
                b.setTextColor(Color.parseColor("#444444"))
            }
        }
    }

    // ---------- recording ----------

    private val askProjection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) startRecorder(r.resultCode, data)
        else toast("Recording needs the \"Start now\" permission")
    }

    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun setupRecordingUi() {
        swAutoRec.isChecked = prefs.getBoolean("autoRec", true)
        swAutoRec.setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("autoRec", c).apply() }
        btnRecord.setOnClickListener { onRecordClick() }
        loadRecordings()
    }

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
        val mpm = getSystemService(MediaProjectionManager::class.java)
        askProjection.launch(mpm.createScreenCaptureIntent())
    }

    private fun startRecorder(code: Int, data: Intent) {
        val title = tvSong.text?.toString()?.takeIf { it.isNotBlank() && !it.startsWith("Pick") && !it.startsWith("Tap") } ?: "Live Sing"
        val i = Intent(this, RecorderService::class.java)
            .putExtra(RecorderService.EXTRA_CODE, code)
            .putExtra(RecorderService.EXTRA_DATA, data)
            .putExtra(RecorderService.EXTRA_TITLE, title.substringBeforeLast('.'))
        ContextCompat.startForegroundService(this, i)
        // Use the capture-safe audio path while recording.
        engine.capturable = true
        engine.restart()
        if (swAutoRec.isChecked && mode != Mode.NONE) {
            handler.postDelayed({
                seekToMs(0)
                if (!isPlaying) togglePlay()
            }, 700)
        }
    }

    private fun updateRecording() {
        val rec = RecState.recording
        if (rec) {
            val sec = (SystemClock.elapsedRealtime() - RecState.startMs) / 1000
            tvRecTime.text = "%02d:%02d".format(sec / 60, sec % 60)
            if (btnRecord.text.toString() != "Saving…") btnRecord.text = "⏹ Stop"
        }
        if (wasRecording && !rec) {
            btnRecord.text = "⏺ Record"
            tvRecTime.text = "00:00"
            engine.capturable = false
            engine.restart()
            RecState.error?.let { toast(it); RecState.error = null }
            if (RecState.lastSaved != null) { toast("Saved to Music/LiveSing"); RecState.lastSaved = null }
            loadRecordings()
        } else if (!rec && btnRecord.text.toString() == "Saving…") {
            btnRecord.text = "⏺ Record"
            RecState.error?.let { toast(it); RecState.error = null }
        }
        wasRecording = rec
    }

    private data class RecItem(val uri: Uri, val name: String, val date: Long, val durMs: Long)

    private fun loadRecordings() {
        recList.removeAllViews()
        val items = mutableListOf<RecItem>()
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val proj = arrayOf(
                    MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.DURATION
                )
                contentResolver.query(
                    col, proj, "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("Music/LiveSing%"), "${MediaStore.Audio.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        items.add(RecItem(ContentUris.withAppendedId(col, id), c.getString(1) ?: "Recording",
                            c.getLong(2) * 1000, c.getLong(3)))
                    }
                }
            } catch (_: Exception) {}
        }
        if (items.isEmpty()) {
            recList.addView(TextView(this).apply {
                text = "No recordings yet"
                textSize = 13f
                setTextColor(Color.parseColor("#777777"))
                setPadding(dp(10), dp(10), dp(10), dp(10))
            })
            return
        }
        val df = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        items.forEachIndexed { idx, item -> recList.addView(recRow(item, df, idx < items.size - 1)) }
    }

    private fun recRow(item: RecItem, df: SimpleDateFormat, divider: Boolean): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(4), dp(4))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = item.name.removeSuffix(".m4a"); textSize = 13f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#222222"))
        })
        texts.addView(TextView(this).apply {
            text = "${df.format(Date(item.date))} · ${fmt(item.durMs)}"; textSize = 11f
            setTextColor(Color.parseColor("#777777"))
        })
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fun small(label: String, onClick: (MaterialButton) -> Unit): MaterialButton =
            MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = label; textSize = 12f; minWidth = 0; minimumWidth = 0
                setPadding(dp(8), 0, dp(8), 0)
                setOnClickListener { onClick(this) }
            }
        row.addView(small(if (previewUri == item.uri) "Stop" else "Play") { b -> togglePreview(item.uri, b) })
        row.addView(small("TikTok") { shareToTikTok(item) })
        row.addView(small("Share") { shareRecording(item.uri) })
        row.addView(small("Delete") { deleteRecording(item) })
        wrap.addView(row)
        if (divider) wrap.addView(View(this).apply { setBackgroundColor(Color.parseColor("#EEEEEE")) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
        return wrap
    }

    private fun stopPreview() {
        previewPlayer?.release()
        previewPlayer = null
        previewUri = null
    }

    private fun togglePreview(uri: Uri, b: MaterialButton) {
        if (previewUri == uri) { stopPreview(); b.text = "Play"; return }
        stopPreview()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(this, uri)
            mp.setOnCompletionListener { stopPreview(); loadRecordings() }
            mp.prepare()
            mp.start()
            previewPlayer = mp
            previewUri = uri
            loadRecordings()
        } catch (e: Exception) {
            toast("Can't play this recording")
        }
    }

    private fun shareRecording(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private val tiktokPackages = listOf(
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go",
        "com.tiktok.lite.go", "com.ss.android.ugc.aweme"
    )

    private fun installedTikTok(): String? = tiktokPackages.firstOrNull {
        try { packageManager.getPackageInfo(it, 0); true } catch (_: Exception) { false }
    }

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
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("video/mp4")
                        .putExtra(Intent.EXTRA_STREAM, video)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val pkg = installedTikTok()
                    if (pkg != null) {
                        send.setPackage(pkg)
                        try { startActivity(send); return@runOnUiThread } catch (_: Exception) { send.setPackage(null) }
                    }
                    toast("Video saved in Movies/LiveSing")
                    startActivity(Intent.createChooser(send, "Share video"))
                }
            } catch (e: Exception) {
                runOnUiThread { dlg.dismiss(); toast("Couldn't make video: ${e.message ?: "error"}") }
            }
        }.start()
    }

    private fun deleteRecording(item: RecItem) {
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage(item.name.removeSuffix(".m4a"))
            .setPositiveButton("Delete") { _, _ ->
                if (previewUri == item.uri) stopPreview()
                try { contentResolver.delete(item.uri, null, null) } catch (_: Exception) { toast("Couldn't delete") }
                loadRecordings()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- headset ----------

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = updateHeadset()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = updateHeadset()
    }

    private fun headsetType(): Int {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (outs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }) return HEADSET_WIRED
        if (outs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == 26 /* BLE headset */
            }) return HEADSET_BT
        return HEADSET_NONE
    }

    private fun updateHeadset() {
        when (headsetType()) {
            HEADSET_WIRED -> { tvHeadset.text = "🎧 Wired headset"; tvHeadset.setTextColor(Color.parseColor("#2E7D32")) }
            HEADSET_BT -> { tvHeadset.text = "🎧 Bluetooth (delay)"; tvHeadset.setTextColor(Color.parseColor("#E65100")) }
            else -> { tvHeadset.text = "No headset"; tvHeadset.setTextColor(Color.parseColor("#C62828")) }
        }
    }

    // ---------- TikTok ----------

    private fun showLiveHelp() {
        AlertDialog.Builder(this)
            .setTitle("Go live on TikTok")
            .setMessage(
                "1. Start your song here and turn the Mic ON.\n\n" +
                    "2. Open TikTok → + → LIVE → Mobile gaming (screen share) → Go LIVE.\n\n" +
                    "3. Come back to Live Sing and keep it on screen while you sing. Viewers see the lyrics and hear the music + your voice.\n\n" +
                    "4. If viewers hear your voice twice, mute the mic inside TikTok LIVE.\n\n" +
                    "Tip: do a short test LIVE first."
            )
            .setPositiveButton("Open TikTok") { _, _ -> openTikTok() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openTikTok() {
        for (p in tiktokPackages) {
            val i = packageManager.getLaunchIntentForPackage(p)
            if (i != null) { startActivity(i); return }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.zhiliaoapp.musically")))
        } catch (_: Exception) {
            toast("TikTok isn't installed")
        }
    }

    // ---------- helpers ----------

    private fun bindSlider(bar: SeekBar, labelId: Int, onChange: (Int) -> Unit) {
        val label = findViewById<TextView>(labelId)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                label.text = p.toString(); onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etQuery.windowToken, 0)
    }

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
