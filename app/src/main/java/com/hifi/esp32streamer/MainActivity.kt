package com.hifi.esp32streamer

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.media.projection.*
import android.media.session.*
import android.net.*
import android.net.wifi.WifiNetworkSpecifier
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.OutputStream
import java.net.*
import kotlin.concurrent.thread
import kotlin.math.*

object State {
    const val SSID = "ESP32_HiFi_DAC"
    const val PASS = "hifiaudio123"
    const val IP = "192.168.4.1"
    const val PORT = 8888
    const val MAX_VOL = 15
    const val NOTIF_ID = 1001
    const val ACT_START = "com.hifi.esp32streamer.START"
    const val ACT_STOP = "com.hifi.esp32streamer.STOP"
    const val ACT_VOL_UP = "com.hifi.esp32streamer.VOL_UP"
    const val ACT_VOL_DOWN = "com.hifi.esp32streamer.VOL_DOWN"
    const val ACT_REPOST = "com.hifi.esp32streamer.REPOST"

    @Volatile var running = false
    @Volatile var wifiReady = false
    @Volatile var espConnected = false
    @Volatile var net: Network? = null
    @Volatile var vol = MAX_VOL
    @Volatile var savedVol = -1

    // -4.5 dB ceiling matches PCM5102A (2.10V RMS) cleanly to TPA 2.1 input (1.25V RMS)
    fun gain(): Float = when {
        vol <= 0 -> 0f
        else -> 10.0.pow((-4.5 + (vol - MAX_VOL) * 2.5) / 20.0).toFloat()
    }

    fun mute(am: AudioManager) {
        val v = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (v > 0 && savedVol == -1) savedVol = v
        if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
    }

    fun unmute(am: AudioManager) {
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        if (savedVol > 0) { am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol, 0); savedVol = -1 }
    }
}

object Notif {
    private const val CH = "HiFiStream"

    private fun svcPi(ctx: Context, req: Int, act: String) = PendingIntent.getService(
        ctx, req, Intent(ctx, AudioCaptureService::class.java).apply { action = act },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun build(ctx: Context): Notification {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "ESP32 Audio", NotificationManager.IMPORTANCE_LOW))
        val openPi = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val repostPi = PendingIntent.getBroadcast(ctx, 99, Intent(State.ACT_REPOST).setPackage(ctx.packageName), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val msg = when {
            State.espConnected -> "Transferring raw 24-bit • VOL ${State.vol}/${State.MAX_VOL}"
            State.wifiReady -> "Wi-Fi linked — connecting ESP32..."
            else -> "Connecting to ${State.SSID}..."
        }
        return Notification.Builder(ctx, CH)
            .setContentTitle("ESP32 Audio Active").setContentText(msg)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openPi).setDeleteIntent(repostPi)
            .setOngoing(true).setOnlyAlertOnce(true).setAutoCancel(false)
            .addAction(android.R.drawable.ic_media_rew, "VOL -", svcPi(ctx, 3, State.ACT_VOL_DOWN))
            .addAction(android.R.drawable.ic_media_ff, "VOL +", svcPi(ctx, 4, State.ACT_VOL_UP))
            .addAction(android.R.drawable.ic_media_pause, "STOP", svcPi(ctx, 1, State.ACT_STOP))
            .build().apply { flags = flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT }
    }

    fun show(ctx: Context) { if (State.running) (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(State.NOTIF_ID, build(ctx)) }
    fun cancel(ctx: Context) { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(State.NOTIF_ID) }
}

object WifiBridge {
    private var cb: ConnectivityManager.NetworkCallback? = null

    fun connect(ctx: Context) {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        disconnect(ctx)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(State.SSID).setWpa2Passphrase(State.PASS).build())
            .build()
        cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { State.net = n; State.wifiReady = true; Notif.show(ctx.applicationContext) }
            override fun onLost(n: Network) { if (State.net == n) { State.net = null; State.wifiReady = false; State.espConnected = false } }
            override fun onUnavailable() { State.net = null; State.wifiReady = false; State.espConnected = false }
        }
        try { cm.requestNetwork(req, cb!!) } catch (_: Exception) {}
    }

    fun disconnect(ctx: Context) {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        cb = null; State.net = null; State.wifiReady = false; State.espConnected = false
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var pm: MediaProjectionManager
    private lateinit var am: AudioManager
    private lateinit var txt: TextView
    private lateinit var btn: Button
    private lateinit var ovHint: TextView
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { refresh(); h.postDelayed(this, 250) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pad = (28 * resources.displayMetrics.density).toInt()
        txt = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER; setPadding(0, 0, 0, pad) }
        btn = Button(this).apply {
            textSize = 17f; setTextColor(Color.WHITE); setPadding(pad, pad / 2, pad, pad / 2)
            setOnClickListener { if (State.running) startService(Intent(this@MainActivity, AudioCaptureService::class.java).apply { action = State.ACT_STOP }) else startConnect() }
        }
        ovHint = TextView(this).apply {
            text = "Tap here once to enable Floating Volume Pill"
            textSize = 13f; setTextColor(Color.parseColor("#FFB300")); gravity = Gravity.CENTER; setPadding(0, pad, 0, 0)
            setOnClickListener { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121315")); setPadding(pad, pad, pad, pad)
            addView(txt); addView(btn); addView(ovHint)
        })
        askPerms(); refresh()
    }

    private fun refresh() {
        ovHint.visibility = if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
        when {
            !State.running -> { txt.text = "IDLE"; txt.setTextColor(Color.GRAY); btn.text = "CONNECT TO ESP32"; btn.setBackgroundColor(Color.parseColor("#1B5E20")) }
            State.espConnected -> { txt.text = "TRANSFERRING (VOL ${State.vol}/${State.MAX_VOL})"; txt.setTextColor(Color.parseColor("#00E676")); btn.text = "DISCONNECT"; btn.setBackgroundColor(Color.parseColor("#B71C1C")) }
            State.wifiReady -> { txt.text = "WI-FI OK • LINKING ESP32..."; txt.setTextColor(Color.parseColor("#FFB300")); btn.text = "DISCONNECT"; btn.setBackgroundColor(Color.parseColor("#B71C1C")) }
            else -> { txt.text = "CONNECTING ${State.SSID}..."; txt.setTextColor(Color.parseColor("#FFB300")); btn.text = "CANCEL"; btn.setBackgroundColor(Color.parseColor("#B71C1C")) }
        }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (State.running && e.keyCode in intArrayOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) {
            State.mute(am)
            if (e.action == KeyEvent.ACTION_DOWN) {
                val delta = when (e.keyCode) { KeyEvent.KEYCODE_VOLUME_UP -> 1; KeyEvent.KEYCODE_VOLUME_DOWN -> -1; else -> -State.MAX_VOL }
                AudioCaptureService.setVol(this, State.vol + delta); refresh()
            }
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun startConnect() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askPerms(); Toast.makeText(this, "Grant audio permission first", Toast.LENGTH_SHORT).show(); return
        }
        // Wi-Fi popup now opens cleanly AFTER Screen Capture is granted (inside AudioCaptureService.startStream)
        startActivityForResult(pm.createScreenCaptureIntent(), 202)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 202 && res == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(this, Intent(this, AudioCaptureService::class.java).apply {
                action = State.ACT_START; putExtra("RC", res); putExtra("DI", data)
            })
        } else if (req == 202) {
            refresh()
        }
    }

    private fun askPerms() {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (p.isNotEmpty()) ActivityCompat.requestPermissions(this, p.toTypedArray(), 101)
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }
}

class AudioCaptureService : Service() {
    companion object {
        @Volatile var vp: VolumeProvider? = null
        @Volatile var pillTxt: TextView? = null
        private val mainH = Handler(Looper.getMainLooper())

        fun setVol(ctx: Context, newVol: Int) {
            State.vol = newVol.coerceIn(0, State.MAX_VOL)
            vp?.currentVolume = State.vol
            mainH.post { pillTxt?.text = "${State.vol}" }
            Notif.show(ctx.applicationContext)
        }
    }

    private var proj: MediaProjection? = null
    private var rec: AudioRecord? = null
    private var thr: Thread? = null
    private var sess: MediaSession? = null
    private var wm: WindowManager? = null
    private var pillView: View? = null
    private lateinit var am: AudioManager
    @Volatile private var playing = false

    private val volRx = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { if (State.running) State.mute(am) } }
    private val repRx = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { if (i?.action == State.ACT_REPOST && State.running) Notif.show(this@AudioCaptureService) } }
    private val pbCb = object : AudioManager.AudioPlaybackCallback() { override fun onPlaybackConfigChanged(c: MutableList<AudioPlaybackConfiguration>?) { playing = !c.isNullOrEmpty() } }

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        am.registerAudioPlaybackCallback(pbCb, null)
        val f = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(volRx, f, Context.RECEIVER_EXPORTED) else registerReceiver(volRx, f)
        ContextCompat.registerReceiver(this, repRx, IntentFilter(State.ACT_REPOST), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        when (i?.action) {
            State.ACT_STOP -> { stopAll(); return START_NOT_STICKY }
            State.ACT_VOL_UP -> { setVol(this, State.vol + 1); return START_STICKY }
            State.ACT_VOL_DOWN -> { setVol(this, State.vol - 1); return START_STICKY }
            State.ACT_START -> if (!State.running) {
                val n = Notif.build(this)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(State.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                else startForeground(State.NOTIF_ID, n)
                @Suppress("DEPRECATION") val di: Intent? = i.getParcelableExtra("DI")
                if (di != null) startStream(i.getIntExtra("RC", Activity.RESULT_CANCELED), di) else stopAll()
            }
        }
        return START_STICKY
    }

    private fun showPill() {
        if (!Settings.canDrawOverlays(this) || pillView != null) return
        val d = resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - (52 * d).toInt()
            y = (resources.displayMetrics.heightPixels * 0.38f).toInt()
        }
        fun mkBtn(lbl: String, col: Int, sz: Float) = TextView(this).apply {
            text = lbl; textSize = sz; typeface = Typeface.DEFAULT_BOLD; setTextColor(col)
            gravity = Gravity.CENTER; setPadding((12 * d).toInt(), (7 * d).toInt(), (12 * d).toInt(), (7 * d).toInt())
        }
        val bUp = mkBtn("+", Color.WHITE, 18f).apply { setOnClickListener { setVol(this@AudioCaptureService, State.vol + 1) } }
        val mid = mkBtn("${State.vol}", Color.parseColor("#00E676"), 13f).apply {
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
            setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY }
                    MotionEvent.ACTION_MOVE -> { lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt(); try { wm?.updateViewLayout(pillView, lp) } catch (_: Exception) {} }
                }; true
            }
        }
        val bDn = mkBtn("−", Color.WHITE, 18f).apply { setOnClickListener { setVol(this@AudioCaptureService, State.vol - 1) } }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(Color.argb(215, 20, 22, 26)); cornerRadius = 20f * d; setStroke((1.5f * d).toInt(), Color.parseColor("#50555E")) }
            addView(bUp); addView(mid); addView(bDn)
        }
        pillTxt = mid; pillView = box
        try { wm?.addView(box, lp) } catch (_: Exception) { pillView = null; pillTxt = null }
    }

    private fun hidePill() {
        pillView?.let { v -> mainH.post { try { wm?.removeView(v) } catch (_: Exception) {} } }
        pillView = null; pillTxt = null
    }

    private fun openRec(rate: Int): AudioRecord? {
        val p = proj ?: return null
        val cfg = AudioPlaybackCaptureConfiguration.Builder(p).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val r = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min * 2, 32768)).setAudioPlaybackCaptureConfig(cfg).build()
        return if (r.state == AudioRecord.STATE_INITIALIZED) { r.startRecording(); r } else { r.release(); null }
    }

    private fun startStream(rc: Int, di: Intent) {
        proj = (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).getMediaProjection(rc, di)
        var rate = 48000
        for (r in intArrayOf(48000, 44100)) { try { rec = openRec(r); if (rec != null) { rate = r; break } } catch (_: Exception) {} }
        if (rec == null) { stopAll(); return }

        State.running = true; State.mute(am)
        WifiBridge.connect(applicationContext)

        vp = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, State.MAX_VOL, State.vol) {
            override fun onAdjustVolume(d: Int) = setVol(this@AudioCaptureService, State.vol + d.sign)
            override fun onSetVolumeTo(v: Int) = setVol(this@AudioCaptureService, v)
        }
        sess = MediaSession(this, "Esp32Audio").apply {
            setPlaybackToRemote(vp!!); setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0L, 1f).build()); isActive = true
        }
        mainH.post { showPill() }
        Notif.show(this)

        thr = thread(start = true, name = "RawPcm24") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = FloatArray(2048)
            var sock: Socket? = null; var out: OutputStream? = null
            var zeroMs = 0L; var lastMs = SystemClock.elapsedRealtime(); var pingMs = lastMs; var linked = false

            while (State.running) {
                State.mute(am)
                val n = (rec?.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING) ?: -1).let { it - (it % 2) }
                val now = SystemClock.elapsedRealtime(); val dt = now - lastMs; lastMs = now

                if (n <= 0) {
                    zeroMs += dt
                    if (playing && zeroMs > 1000) { try { rec?.stop(); rec?.release() } catch (_: Exception) {}; rec = openRec(rate); zeroMs = 0 }
                    if (out != null && now - pingMs > 250) {
                        try { out.write(ByteArray(60)); pingMs = now } catch (_: Exception) {
                            try { sock?.close() } catch (_: Exception) {}; sock = null; out = null; State.espConnected = false
                            if (linked) { linked = false; Notif.show(this) }
                        }
                    }
                    Thread.sleep(6); continue
                }
                zeroMs = 0
                val g = State.gain()
                val pkt = ByteArray(n * 3); var j = 0; var i = 0
                while (i < n) {
                    var l = buf[i]; var r = buf[i + 1]
                    if (g != 1f) { l *= g; r *= g }
                    val il = (l.coerceIn(-1f, 1f) * 8388607f).roundToInt()
                    val ir = (r.coerceIn(-1f, 1f) * 8388607f).roundToInt()
                    pkt[j++] = (il and 255).toByte(); pkt[j++] = ((il shr 8) and 255).toByte(); pkt[j++] = ((il shr 16) and 255).toByte()
                    pkt[j++] = (ir and 255).toByte(); pkt[j++] = ((ir shr 8) and 255).toByte(); pkt[j++] = ((ir shr 16) and 255).toByte()
                    i += 2
                }
                if (State.wifiReady) {
                    try {
                        if (sock == null || sock.isClosed || !sock.isConnected) {
                            sock = State.net?.socketFactory?.createSocket()?.apply {
                                tcpNoDelay = true
                                sendBufferSize = 65536
                                connect(InetSocketAddress(State.IP, State.PORT), 2000)
                            }
                            out = sock?.getOutputStream()
                        }
                        if (out != null) {
                            out.write(pkt); State.espConnected = true; pingMs = now
                            if (!linked) { linked = true; Notif.show(this) }
                        }
                    } catch (_: Exception) {
                        State.espConnected = false; if (linked) { linked = false; Notif.show(this) }
                        try { sock?.close() } catch (_: Exception) {}; sock = null; out = null
                    }
                }
            }
            try { sock?.close() } catch (_: Exception) {}; State.espConnected = false
        }
    }

    private fun stopAll() {
        State.running = false; State.espConnected = false
        try { thr?.join(500) } catch (_: Exception) {}; thr = null
        try { rec?.stop(); rec?.release() } catch (_: Exception) {}; rec = null
        try { proj?.stop() } catch (_: Exception) {}; proj = null
        vp = null; sess?.let { try { it.isActive = false; it.release() } catch (_: Exception) {} }; sess = null
        hidePill()
        WifiBridge.disconnect(applicationContext); State.unmute(am)
        stopForeground(STOP_FOREGROUND_REMOVE); Notif.cancel(this); stopSelf()
    }

    override fun onDestroy() {
        try { unregisterReceiver(volRx) } catch (_: Exception) {}
        try { unregisterReceiver(repRx) } catch (_: Exception) {}
        am.unregisterAudioPlaybackCallback(pbCb)
        if (State.running) stopAll()
        super.onDestroy()
    }

    override fun onBind(i: Intent?): IBinder? = null
}