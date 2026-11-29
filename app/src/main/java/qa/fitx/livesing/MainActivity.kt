package qa.fitx.livesing

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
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
        musicBar = findViewById(R.id.musicBar)
        micLevel = findViewById(R.id.micLevel)
        btnPlay = findViewById(R.id.btnPlay)
        btnMic = findViewById(R.id.btnMic)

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

        bindSlider(musicBar, R.id.tvMusicVal) { applyMusicVolume() }
        bindSlider(findViewById(R.id.voiceBar), R.id.tvVoiceVal) { engine.gain = it / 100f }
        bindSlider(findViewById(R.id.echoBar), R.id.tvEchoVal) { engine.echo = it / 100f }
        engine.gain = findViewById<SeekBar>(R.id.voiceBar).progress / 100f
        engine.echo = findViewById<SeekBar>(R.id.echoBar).progress / 100f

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
            micLevel.progress = (engine.level * 300).toInt().coerceIn(0, 100)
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
        if (engine.start()) {
            btnMic.text = "Mic ON – tap to stop"
            btnMic.setTextColor(ContextCompat.getColor(this, R.color.orange))
        } else toast("Couldn't open the microphone. Close other apps using it and try again.")
    }

    private fun stopMic() {
        engine.stop()
        btnMic.text = "Mic OFF – tap to start"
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
        val pkgs = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go")
        for (p in pkgs) {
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
