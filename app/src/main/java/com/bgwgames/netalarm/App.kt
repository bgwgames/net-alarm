package com.bgwgames.netalarm

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.concurrent.thread

/**
 * How it works: the phone downloads its person's alarms from the server and schedules them with
 * AlarmManager.setAlarmClock (fires even when the phone is asleep). It re-syncs every ~5-10 minutes,
 * and while ringing it checks the server every 3 s so someone else can stop it remotely with the password.
 */
object Sync {
    @Volatile var lastRun = 0L

    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun http(c: Context, method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val p = prefs(c)
        val conn = URL(p.getString("server", "")!!.trimEnd('/') + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.requestMethod = method
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("x-token", p.getString("token", ""))
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = conn.responseCode
        val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

    // Kept so the alarm can still be stopped with the right password if the server is unreachable.
    fun savePassword(c: Context, pw: String) {
        val salt = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
        prefs(c).edit().putString("salt", salt).putString("pwHash", sha(salt + pw)).apply()
    }

    fun checkLocal(c: Context, pw: String): Boolean {
        val p = prefs(c)
        val salt = p.getString("salt", null) ?: return false
        return MessageDigest.isEqual(sha(salt + pw).toByteArray(), p.getString("pwHash", "")!!.toByteArray())
    }

    fun alarmPi(c: Context, id: String, label: String = "", sound: String = ""): PendingIntent =
        PendingIntent.getBroadcast(
            c, 0,
            Intent(c, AlarmReceiver::class.java).setAction("ring").setData(Uri.parse("alarm:$id"))
                .putExtra("label", label).putExtra("sound", sound),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun syncPi(c: Context) = PendingIntent.getBroadcast(
        c, 1, Intent(c, AlarmReceiver::class.java).setAction("sync"),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openAppPi(c: Context) =
        PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun scheduleNextSync(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val at = System.currentTimeMillis() + 5 * 60_000
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, syncPi(c))
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, syncPi(c))
        }
    }

    /** Next time an alarm at "HH:MM" on these days (0 = Sunday, empty = any day) happens. */
    fun nextTime(time: String, days: List<Int>, now: LocalDateTime = LocalDateTime.now()): LocalDateTime {
        val (h, m) = time.split(":").map { it.toInt() }
        var t = now.toLocalDate().atTime(h, m)
        while (t <= now || (days.isNotEmpty() && t.dayOfWeek.value % 7 !in days)) t = t.plusDays(1)
        return t
    }

    /** Network call: run off the main thread. */
    @Synchronized
    fun run(c: Context) {
        lastRun = System.currentTimeMillis()
        scheduleNextSync(c)
        val p = prefs(c)
        val me = p.getString("me", "")!!
        if (me.isEmpty() || p.getString("token", "").isNullOrEmpty()) return
        val (code, text) = try { http(c, "GET", "/api/state") } catch (e: Exception) { return }
        if (code != 200) return

        val am = c.getSystemService(AlarmManager::class.java)
        val alarms = JSONObject(text).getJSONArray("alarms")
        val ignore = p.getStringSet("ignore", emptySet())!!.toMutableSet()
        val scheduled = mutableSetOf<String>()
        for (i in 0 until alarms.length()) {
            val a = alarms.getJSONObject(i)
            if (a.getString("member") != me) continue
            val id = a.getString("id")
            val label = a.optString("label").ifEmpty { a.getString("time") }
            val sound = a.optString("sound")
            if (!a.getBoolean("ringing")) ignore.remove(id)
            else if (id !in ignore) RingService.start(c, id, label, sound)
            if (!a.getBoolean("enabled")) continue

            val days = a.getJSONArray("days").let { d -> List(d.length()) { d.getInt(it) } }
            val at = nextTime(a.getString("time"), days).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val pi = alarmPi(c, id, label, sound)
            try {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, openAppPi(c)), pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
            scheduled += id
        }
        for (id in p.getStringSet("scheduled", emptySet())!! - scheduled) am.cancel(alarmPi(c, id))
        p.edit().putStringSet("scheduled", scheduled).putStringSet("ignore", ignore).apply()
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == "ring") {
            val id = i.data?.schemeSpecificPart ?: return
            RingService.start(c, id, i.getStringExtra("label").orEmpty(), i.getStringExtra("sound").orEmpty())
            return
        }
        val done = goAsync()
        thread { try { Sync.run(c) } finally { done.finish() } }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED && i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val done = goAsync()
        thread { try { Sync.run(c) } finally { done.finish() } }
    }
}

class RingService : Service() {
    companion object {
        @Volatile var instance: RingService? = null

        fun start(c: Context, id: String, label: String, sound: String) {
            val i = Intent(c, RingService::class.java).putExtra("id", id).putExtra("label", label).putExtra("sound", sound)
            try {
                c.startForegroundService(i)
            } catch (e: Exception) {
                // Android refused a background start: show the full-screen alarm, which starts the service itself.
                c.getSystemService(NotificationManager::class.java).notify(1, notification(c, i))
            }
        }

        fun notification(c: Context, ring: Intent): Notification {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("ring", "Alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // we play our own sound
                setBypassDnd(true)
            })
            val open = PendingIntent.getActivity(
                c, 2, Intent(c, RingActivity::class.java).putExtras(ring).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return Notification.Builder(c, "ring")
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("WAKE UP")
                .setContentText(ring.getStringExtra("label"))
                .setCategory(Notification.CATEGORY_ALARM)
                .setOngoing(true)
                .setFullScreenIntent(open, true)
                .setContentIntent(open)
                .build()
        }
    }

    var id = ""
        private set
    @Volatile private var running = false
    private var sawRinging = false
    private var wake: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null

    override fun onBind(i: Intent?): IBinder? = null

    private fun foreground(n: Notification) {
        if (Build.VERSION.SDK_INT < 34) return startForeground(1, n)
        try {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } catch (e: Exception) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val p = Sync.prefs(this)
        // After Android kills and restarts us, i is null: resume the alarm that was ringing.
        val ring = i ?: Intent().putExtra("id", p.getString("ringId", null))
            .putExtra("label", p.getString("ringLabel", "")).putExtra("sound", p.getString("ringSound", ""))
        val newId = ring.getStringExtra("id")
        try { foreground(notification(this, if (running) Intent().putExtra("id", id) else ring)) } catch (e: Exception) {}
        if (running) return START_STICKY // already ringing
        if (newId == null) { stopSelf(); return START_NOT_STICKY }

        id = newId
        running = true
        instance = this
        val sound = ring.getStringExtra("sound").orEmpty()
        p.edit().putString("ringId", id).putString("ringLabel", ring.getStringExtra("label"))
            .putString("ringSound", sound).apply()
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "netalarm:ring").apply { acquire(2 * 60 * 60_000L) }
        getSystemService(Vibrator::class.java).vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 1000, 200), 0), alarmAttrs()
        )
        if (!playFile(sound)) thread { siren() }
        thread { watch() }
        return START_STICKY
    }

    private fun alarmAttrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    /** Loops a file from the sounds/ folder. False if there is none, so the siren plays instead. */
    private fun playFile(name: String): Boolean {
        if (name.isEmpty()) return false
        return try {
            player = MediaPlayer().apply {
                setAudioAttributes(alarmAttrs())
                assets.openFd(name).use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                isLooping = true
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    // Harsh dual-tone siren, generated so it works with no sound files at all.
    private fun siren() {
        val rate = 44100
        val track = AudioTrack.Builder()
            .setAudioAttributes(alarmAttrs())
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(rate)
            .build()
        val buf = ShortArray(rate / 10)
        var t = 0.0
        var p1 = 0.0
        var p2 = 0.0
        track.play()
        while (running) {
            for (i in buf.indices) {
                val f1 = if ((t * 3) % 1 < 0.5) 1700.0 else 500.0
                val f2 = if ((t * 7.3) % 1 < 0.5) 1400.0 else 400.0
                p1 = (p1 + f1 / rate) % 1
                p2 = (p2 + f2 / rate) % 1
                val s = (if (p1 < 0.5) 0.6 else -0.6) + (p2 * 2 - 1) * 0.6
                buf[i] = (s.coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()
                t += 1.0 / rate
            }
            track.write(buf, 0, buf.size)
        }
        track.stop()
        track.release()
    }

    /** Keeps the volume maxed and stops if someone stopped this alarm from another device. */
    private fun watch() {
        val audio = getSystemService(AudioManager::class.java)
        while (running) {
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            } catch (e: Exception) {}
            try {
                val (code, text) = Sync.http(this, "GET", "/api/state")
                if (code == 200) {
                    val arr = JSONObject(text).getJSONArray("alarms")
                    val ringing = (0 until arr.length()).map { arr.getJSONObject(it) }
                        .any { it.getString("id") == id && it.getBoolean("ringing") }
                    // A locally scheduled alarm can start a few seconds before the server marks it ringing.
                    if (ringing) sawRinging = true else if (sawRinging) return stopRing()
                }
            } catch (e: Exception) {}
            Thread.sleep(3000)
        }
    }

    @Synchronized
    fun stopRing() {
        if (!running) return
        running = false
        instance = null
        player?.run { stop(); release() }
        player = null
        getSystemService(Vibrator::class.java).cancel()
        wake?.let { if (it.isHeld) it.release() }
        Sync.prefs(this).edit().remove("ringId").remove("ringLabel").remove("ringSound").apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        val app = applicationContext
        thread { Sync.run(app) } // schedules the next repeat
    }

    override fun onDestroy() {
        running = false
        instance = null
        player?.release()
        super.onDestroy()
    }
}

class RingActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val startId = intent.getStringExtra("id")
        if (RingService.instance == null && startId != null)
            RingService.start(this, startId, intent.getStringExtra("label").orEmpty(), intent.getStringExtra("sound").orEmpty())

        val title = TextView(this).apply { text = "WAKE UP"; textSize = 56f; gravity = Gravity.CENTER }
        val sub = TextView(this).apply { text = intent.getStringExtra("label"); textSize = 22f; gravity = Gravity.CENTER }
        val pw = EditText(this).apply {
            hint = "Password to stop"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setBackgroundColor(Color.WHITE); setTextColor(Color.BLACK); setHintTextColor(Color.GRAY)
        }
        val stop = Button(this).apply { text = "STOP"; textSize = 28f }
        val err = TextView(this).apply { textSize = 20f; gravity = Gravity.CENTER }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            listOf(title, sub, pw, stop, err).forEach { addView(it) }
        }
        setContentView(root)

        stop.setOnClickListener {
            val password = pw.text.toString()
            val ringId = RingService.instance?.id ?: startId.orEmpty()
            pw.setText("")
            stop.isEnabled = false
            err.text = "Checking…"
            thread {
                val ok = try {
                    val (code, _) = Sync.http(this, "POST", "/api/dismiss", JSONObject().put("id", ringId).put("password", password))
                    if (code == 200) true else if (code == 401) false else offline(ringId, password)
                } catch (e: Exception) {
                    offline(ringId, password)
                }
                runOnUiThread {
                    stop.isEnabled = true
                    if (ok) { RingService.instance?.stopRing(); finish() } else err.text = "Wrong password"
                }
            }
        }

        var flash = false
        var ticks = 0
        ui.post(object : Runnable {
            override fun run() {
                // Close once stopped (also when stopped from another device); give the service 5 s to start.
                if (RingService.instance == null && ++ticks > 20) return finish()
                flash = !flash
                root.setBackgroundColor(if (flash) Color.RED else Color.WHITE)
                val fg = if (flash) Color.WHITE else Color.RED
                title.setTextColor(fg); sub.setTextColor(fg); err.setTextColor(fg)
                ui.postDelayed(this, 250)
            }
        })
    }

    /** Server unreachable: check the saved password and stop ignoring the server's "ringing" for this alarm. */
    private fun offline(id: String, pw: String): Boolean {
        if (!Sync.checkLocal(this, pw)) return false
        val p = Sync.prefs(this)
        p.edit().putStringSet("ignore", p.getStringSet("ignore", emptySet())!! + id).apply()
        return true
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("Back must not dismiss the alarm")
    override fun onBackPressed() {}

    // Volume buttons do nothing while ringing.
    override fun onKeyDown(code: Int, e: KeyEvent?): Boolean =
        code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE || super.onKeyDown(code, e)
}

/** The app is the server's web page plus native alarms; the page hands its login and "this phone is" to us. */
class MainActivity : Activity() {
    private lateinit var web: WebView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(applicationContext), "Android")
        setContentView(web)
        askPermissions()
        val server = Sync.prefs(this).getString("server", "")!!
        if (server.isEmpty()) askServer() else web.loadUrl(server)
        val app = applicationContext
        thread { Sync.run(app) }
    }

    private fun askServer() {
        val input = EditText(this).apply {
            hint = "https://xxxx.trycloudflare.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Sync.prefs(this@MainActivity).getString("server", ""))
        }
        AlertDialog.Builder(this)
            .setTitle("Alarm server address")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Save") { _, _ ->
                var url = input.text.toString().trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
                Sync.prefs(this).edit().putString("server", url).apply()
                web.loadUrl(url)
            }
            .show()
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        // Without this Android cuts the network while the phone sleeps, so remote alarms arrive late.
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        if (Build.VERSION.SDK_INT >= 34 && !getSystemService(NotificationManager::class.java).canUseFullScreenIntent())
            startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add("Change server")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        askServer()
        return true
    }
}

class Bridge(private val c: Context) {
    @JavascriptInterface
    fun setConfig(token: String, me: String) {
        val p = Sync.prefs(c)
        val changed = token != p.getString("token", "") || me != p.getString("me", "")
        if (changed) p.edit().putString("token", token).putString("me", me).apply()
        if (changed || System.currentTimeMillis() - Sync.lastRun > 30_000) thread { Sync.run(c) }
    }

    @JavascriptInterface
    fun setPassword(pw: String) = Sync.savePassword(c, pw)
}
