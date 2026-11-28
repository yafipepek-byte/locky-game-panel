package com.locky.panel

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

// =====================================================================
//  PENYIMPANAN: daftar game (profil) dan riwayat sesi
// =====================================================================

object Store {
    val styles = arrayOf("Titik", "Plus", "Lingkaran", "Celah")
    val colors = intArrayOf(Color.RED, Color.GREEN, Color.CYAN, Color.WHITE, Color.YELLOW)
    val colorNames = arrayOf("Merah", "Hijau", "Cyan", "Putih", "Kuning")

    fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("locky", Context.MODE_PRIVATE)

    class Profile(
        val pkg: String,
        var name: String,
        var crosshair: Boolean = true,
        var monitor: Boolean = true,
        var dnd: Boolean = false,
        var style: Int = 0,
        var color: Int = 0
    )

    class Session(
        val name: String,
        val start: Long,
        val sec: Long,
        val maxTemp: Float,
        val avgPing: Int,
        val maxPing: Int
    )

    private fun b(v: Boolean) = if (v) "1" else "0"

    fun games(c: Context): MutableList<Profile> =
        prefs(c).getString("games", "")!!.lines().mapNotNull { l ->
            val p = l.split("|")
            if (p.size < 7) null
            else Profile(
                p[0], p[1], p[2] == "1", p[3] == "1", p[4] == "1",
                p[5].toIntOrNull() ?: 0, p[6].toIntOrNull() ?: 0
            )
        }.toMutableList()

    fun saveGames(c: Context, list: List<Profile>) {
        prefs(c).edit().putString("games", list.joinToString("\n") {
            "${it.pkg}|${it.name.replace("|", " ")}|${b(it.crosshair)}|${b(it.monitor)}|${b(it.dnd)}|${it.style}|${it.color}"
        }).apply()
    }

    fun sessions(c: Context): List<Session> =
        prefs(c).getString("sessions", "")!!.lines().mapNotNull { l ->
            val p = l.split("|")
            if (p.size < 6) null
            else Session(
                p[0], p[1].toLongOrNull() ?: 0, p[2].toLongOrNull() ?: 0,
                p[3].toFloatOrNull() ?: 0f, p[4].toIntOrNull() ?: -1, p[5].toIntOrNull() ?: -1
            )
        }

    fun addSession(c: Context, s: Session) {
        val all = listOf(s) + sessions(c)
        prefs(c).edit().putString("sessions", all.take(20).joinToString("\n") {
            "${it.name.replace("|", " ")}|${it.start}|${it.sec}|${it.maxTemp}|${it.avgPing}|${it.maxPing}"
        }).apply()
    }

    fun clearSessions(c: Context) {
        prefs(c).edit().remove("sessions").apply()
    }
}

// =====================================================================
//  PING LIVE (latensi TCP)
// =====================================================================

object Ping {
    @Volatile var ms = -1
    @Volatile private var busy = false

    fun measure(c: Context) {
        if (busy) return
        busy = true
        val host = Store.prefs(c).getString("pingHost", "1.1.1.1") ?: "1.1.1.1"
        Thread {
            ms = try {
                val t = System.nanoTime()
                Socket().use { it.connect(InetSocketAddress(host, 443), 2000) }
                ((System.nanoTime() - t) / 1_000_000).toInt()
            } catch (e: Exception) {
                -1
            }
            Perf.addSample(ms)
            busy = false
        }.start()
    }
}

// =====================================================================
//  STATISTIK SISTEM: RAM, baterai, suhu, frekuensi CPU, Hz, ping
// =====================================================================

object Stats {
    // Pair(suhu, true bila dari sensor CPU / false bila dari baterai)
    fun temp(c: Context): Pair<Float, Boolean> {
        var best = -1f
        val zones = File("/sys/class/thermal").listFiles()
        zones?.forEach { z ->
            try {
                if (!z.name.startsWith("thermal_zone")) return@forEach
                val type = File(z, "type").readText().trim().lowercase()
                val ok = type.contains("cpu") || type.contains("soc") ||
                    type.contains("tsens") || type.contains("big") || type.contains("little")
                if (!ok) return@forEach
                var v = File(z, "temp").readText().trim().toFloat()
                if (v > 1000f) v /= 1000f
                if (v in 10f..120f && v > best) best = v
            } catch (e: Exception) {
            }
        }
        if (best > 0) return Pair(best, true)
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return Pair((b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f, false)
    }

    fun freqMhz(): Int {
        var m = -1
        for (i in 0 until Runtime.getRuntime().availableProcessors()) {
            try {
                val v = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                    .readText().trim().toInt() / 1000
                if (v > m) m = v
            } catch (e: Exception) {
            }
        }
        return m
    }

    fun line(c: Context): String {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val gb = 1024f * 1024f * 1024f
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = (b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val (t, isCpu) = temp(c)
        val f = freqMhz()
        val dm = c.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val hz = dm.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 0f
        val ping = Ping.ms
        return String.format(
            Locale.US,
            "RAM %.1f/%.1f GB  BAT %d%%\n%s %.1f°C  %s  %.0f Hz\nPING %s",
            (mi.totalMem - mi.availMem) / gb, mi.totalMem / gb, lvl * 100 / scale,
            if (isCpu) "CPU" else "BAT", t,
            if (f > 0) "$f MHz" else "freq N/A", hz,
            if (ping < 0) "-" else "$ping ms"
        )
    }
}

// =====================================================================
//  MODE PERFORMA: boost RAM, jaringan (jitter/loss), thermal, hemat daya
// =====================================================================

object Perf {
    private val samples = ArrayDeque<Int>()
    private var lastAuto = 0L

    @Synchronized
    fun addSample(ms: Int) {
        samples.addLast(ms)
        while (samples.size > 30) samples.removeFirst()
    }

    @Synchronized
    private fun jitter(): Int {
        val ok = samples.filter { it >= 0 }
        if (ok.size < 2) return -1
        var sum = 0
        for (i in 1 until ok.size) sum += abs(ok[i] - ok[i - 1])
        return sum / (ok.size - 1)
    }

    @Synchronized
    private fun loss(): Int =
        if (samples.isEmpty()) 0 else samples.count { it < 0 } * 100 / samples.size

    private fun net(c: Context): String {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        var s = when {
            caps == null -> "OFFLINE"
            wifi -> "WiFi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Seluler"
            else -> "Jaringan"
        }
        if (wifi) {
            try {
                val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val wi = wm.connectionInfo
                if (wi != null && wi.rssi > -127) s += " ${wi.rssi} dBm ${wi.linkSpeed} Mbps"
            } catch (e: Exception) {
            }
        }
        val j = jitter()
        s += "  JITTER " + (if (j < 0) "-" else "$j ms") + "  LOSS ${loss()}%"
        return s
    }

    private fun thermal(pm: PowerManager): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        val st = pm.currentThermalStatus
        val names = arrayOf("Normal", "Ringan", "Sedang", "Parah", "Kritis", "Darurat", "Mati")
        var s = "THERMAL " + names.getOrElse(st) { "?" }
        if (Build.VERSION.SDK_INT >= 30) {
            val hr = pm.getThermalHeadroom(5)
            if (!hr.isNaN()) s += " • " + (hr * 100).toInt() + "% dari batas"
        }
        if (st >= 2) s += " ⚠ panas, performa bisa turun"
        return s
    }

    // Baris tambahan untuk monitor (diawali \n bila ada isi)
    fun extra(c: Context): String {
        val p = Store.prefs(c)
        val sb = StringBuilder()
        if (p.getBoolean("perfNet", true)) sb.append("\n").append(net(c))
        if (p.getBoolean("perfThermal", true)) {
            val pm = c.getSystemService(PowerManager::class.java)
            thermal(pm)?.let { sb.append("\n").append(it) }
            if (pm.isPowerSaveMode) sb.append("\n⚠ Hemat daya AKTIF (performa turun)")
        }
        return sb.toString()
    }

    private fun availMb(c: Context): Long {
        val am = c.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.availMem / 1048576
    }

    fun boost(c: Context, except: String?): Long {
        val am = c.getSystemService(ActivityManager::class.java)
        val before = availMb(c)
        val home = c.packageManager
            .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            ?.activityInfo?.packageName
        c.packageManager
            .queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
            )
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != except && it != c.packageName && it != home }
            .forEach { am.killBackgroundProcesses(it) }
        return (availMb(c) - before).coerceAtLeast(0)
    }

    fun onGameStart(c: Context, pkg: String) {
        if (Store.prefs(c).getBoolean("perfBoost", true)) boost(c, pkg)
    }

    // Dipanggil tiap detik selama sesi game
    fun onTick(c: Context, pkg: String) {
        if (!Store.prefs(c).getBoolean("perfLow", true)) return
        val am = c.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val pct = mi.availMem * 100 / mi.totalMem
        val now = SystemClock.elapsedRealtime()
        if (pct < 12 && now - lastAuto > 60_000) {
            lastAuto = now
            boost(c, pkg)
        }
    }
}

// =====================================================================
//  CROSSHAIR
// =====================================================================

class CrosshairView(c: Context, var style: Int, var color: Int) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val d = resources.displayMetrics.density
        p.color = color
        p.strokeWidth = 2f * d
        when (style) {
            0 -> {
                p.style = Paint.Style.FILL
                cv.drawCircle(cx, cy, 3f * d, p)
            }
            1 -> {
                p.style = Paint.Style.STROKE
                cv.drawLine(cx - 12 * d, cy, cx + 12 * d, cy, p)
                cv.drawLine(cx, cy - 12 * d, cx, cy + 12 * d, p)
            }
            2 -> {
                p.style = Paint.Style.STROKE
                cv.drawCircle(cx, cy, 10f * d, p)
                p.style = Paint.Style.FILL
                cv.drawCircle(cx, cy, 2f * d, p)
            }
            else -> {
                p.style = Paint.Style.STROKE
                cv.drawLine(cx - 14 * d, cy, cx - 4 * d, cy, p)
                cv.drawLine(cx + 4 * d, cy, cx + 14 * d, cy, p)
                cv.drawLine(cx, cy - 14 * d, cx, cy - 4 * d, p)
                cv.drawLine(cx, cy + 4 * d, cx, cy + 14 * d, p)
                p.style = Paint.Style.FILL
                cv.drawCircle(cx, cy, 1.5f * d, p)
            }
        }
    }
}

// =====================================================================
//  LAYANAN OVERLAY: crosshair, monitor, auto-deteksi game, sesi
// =====================================================================

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var nm: NotificationManager
    private var crosshair: CrosshairView? = null
    private var monitor: TextView? = null
    private val h = Handler(Looper.getMainLooper())

    private var active: Store.Profile? = null
    private var sStart = 0L
    private var maxTemp = 0f
    private var pingSum = 0L
    private var pingN = 0
    private var pingMax = 0
    private var prevFilter = -1
    private var lastCheck = 0L
    private var fg: String? = null

    private val tick = object : Runnable {
        override fun run() {
            Ping.measure(this@OverlayService)
            if (Store.prefs(this@OverlayService).getBoolean("auto", false)) detect()
            monitor?.text = Stats.line(this@OverlayService) + Perf.extra(this@OverlayService)
            active?.let { record(); Perf.onTick(this@OverlayService, it.pkg) }
            h.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        nm = getSystemService(NotificationManager::class.java)
        startFg()
        lastCheck = System.currentTimeMillis() - 3000
        h.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Store.prefs(this).getBoolean("auto", false) && active != null) endSession(false)
        sync()
        return START_STICKY
    }

    private fun startFg() {
        nm.createNotificationChannel(
            NotificationChannel("locky", "Locky Overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "locky")
            .setContentTitle("Locky Game Panel aktif")
            .setContentText("Mode game berjalan")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    // ---------- Deteksi game & sesi ----------

    private fun detect() {
        val now = System.currentTimeMillis()
        val usm = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        val ev = usm.queryEvents(lastCheck, now)
        lastCheck = now
        val e = UsageEvents.Event()
        var changed: String? = null
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) changed = e.packageName
        }
        if (changed == null || changed == fg) return
        fg = changed
        val p = Store.games(this).firstOrNull { it.pkg == changed }
        if (p != null) {
            if (active?.pkg != p.pkg) {
                endSession(false)
                startSession(p)
            }
        } else if (active != null) {
            endSession(true)
        }
    }

    private fun startSession(p: Store.Profile) {
        active = p
        Perf.onGameStart(this, p.pkg)
        sStart = System.currentTimeMillis()
        maxTemp = 0f
        pingSum = 0
        pingN = 0
        pingMax = 0
        if (p.dnd && nm.isNotificationPolicyAccessGranted) {
            prevFilter = nm.currentInterruptionFilter
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        }
        sync()
    }

    private fun endSession(doSync: Boolean) {
        val a = active ?: return
        val sec = (System.currentTimeMillis() - sStart) / 1000
        if (sec >= 15) {
            Store.addSession(
                this,
                Store.Session(
                    a.name, sStart, sec, maxTemp,
                    if (pingN > 0) (pingSum / pingN).toInt() else -1,
                    if (pingN > 0) pingMax else -1
                )
            )
        }
        if (prevFilter != -1) {
            nm.setInterruptionFilter(
                if (prevFilter <= 0) NotificationManager.INTERRUPTION_FILTER_ALL else prevFilter
            )
            prevFilter = -1
        }
        active = null
        if (doSync) sync()
    }

    private fun record() {
        val t = Stats.temp(this).first
        if (t > maxTemp) maxTemp = t
        val p = Ping.ms
        if (p >= 0) {
            pingSum += p
            pingN++
            if (p > pingMax) pingMax = p
        }
    }

    // ---------- Overlay ----------

    private fun params(w: Int, hh: Int, gravity: Int) = WindowManager.LayoutParams(
        w, hh,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity }

    private fun sync() {
        val pr = Store.prefs(this)
        val a = active
        val wantCross = if (a != null) a.crosshair else pr.getBoolean("crosshair", false)
        val wantMon = if (a != null) a.monitor else pr.getBoolean("monitor", false)
        val style = if (a != null) a.style else pr.getInt("style", 0)
        val color = if (a != null) Store.colors[a.color.coerceIn(0, Store.colors.size - 1)]
        else pr.getInt("color", Color.RED)

        if (wantCross) {
            val c = crosshair
            if (c == null) {
                crosshair = CrosshairView(this, style, color).also {
                    wm.addView(it, params(dp(60), dp(60), Gravity.CENTER))
                }
            } else {
                c.style = style
                c.color = color
                c.invalidate()
            }
        } else {
            crosshair?.let { wm.removeView(it) }
            crosshair = null
        }

        if (wantMon) {
            if (monitor == null) {
                monitor = TextView(this).apply {
                    setTextColor(Color.parseColor("#00E676"))
                    textSize = 11f
                    setBackgroundColor(0x99000000.toInt())
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }.also { wm.addView(it, params(-2, -2, Gravity.TOP or Gravity.START)) }
            }
        } else {
            monitor?.let { wm.removeView(it) }
            monitor = null
        }

        if (!pr.getBoolean("auto", false) && !wantCross && !wantMon) stopSelf()
    }

    override fun onDestroy() {
        h.removeCallbacks(tick)
        endSession(false)
        crosshair?.let { wm.removeView(it) }
        monitor?.let { wm.removeView(it) }
        super.onDestroy()
    }
}

// =====================================================================
//  PANEL UTAMA
// =====================================================================

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private lateinit var gamesBox: LinearLayout
    private lateinit var styleBtn: Button
    private lateinit var colorBtn: Button
    private lateinit var pingBtn: Button
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            Ping.measure(this@MainActivity)
            status.text = Stats.line(this@MainActivity) + Perf.extra(this@MainActivity)
            h.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Store.prefs(this)

        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }

        root.addView(ImageView(this).apply {
            setImageResource(R.drawable.locky_panel)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#00E676"))
            textSize = 13f
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(status)

        label(root, "Daftar game")
        gamesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(gamesBox)
        button(root, "+ Tambah game") { addGame() }
        renderGames()

        label(root, "Otomatis")
        addSwitch(root, "Auto-aktif saat game dibuka", "auto") { on ->
            if (on && !hasUsage()) {
                toast("Izinkan 'Akses data penggunaan' untuk Locky, lalu kembali")
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
            refreshService()
        }

        label(root, "Overlay manual (di luar profil game)")
        addSwitch(root, "Crosshair", "crosshair") { refreshService() }
        styleBtn = button(root, "") {
            prefs.edit().putInt("style", (prefs.getInt("style", 0) + 1) % Store.styles.size).apply()
            updateLabels(); refreshService()
        }
        colorBtn = button(root, "") {
            prefs.edit().putInt("ci", (prefs.getInt("ci", 0) + 1) % Store.colors.size).apply()
            updateLabels(); refreshService()
        }
        addSwitch(root, "Monitor (RAM, suhu, CPU, ping, Hz)", "monitor") { refreshService() }

        label(root, "Alat")
        pingBtn = button(root, "") { pingDialog() }
        button(root, "Statistik sesi") { sessionsDialog() }
        button(root, "Bersihkan RAM") {
            val freed = Perf.boost(this, null)
            toast("RAM dibersihkan, bebas ±$freed MB")
        }
        updateLabels()

        perfSection(root)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        h.post(tick)
        if (wantService() && Settings.canDrawOverlays(this)) refreshService()
    }

    override fun onPause() {
        super.onPause()
        h.removeCallbacks(tick)
    }

    // ---------- UI helper ----------

    private fun label(root: LinearLayout, t: String) {
        root.addView(TextView(this).apply {
            text = t
            setTextColor(Color.parseColor("#9E9E9E"))
            textSize = 12f
            setPadding(0, dp(18), 0, dp(4))
        })
    }

    private fun mkButton(t: String, click: () -> Unit) = Button(this).apply {
        text = t
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor("#2A2A2A"))
        setOnClickListener { click() }
    }

    private fun button(root: LinearLayout, t: String, click: () -> Unit): Button {
        val b = mkButton(t, click)
        root.addView(b, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return b
    }

    private fun addSwitch(root: LinearLayout, t: String, key: String, onChange: (Boolean) -> Unit) {
        root.addView(Switch(this).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, dp(10), 0, dp(10))
            isChecked = prefs.getBoolean(key, false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(key, on).apply()
                onChange(on)
            }
        })
    }

    private fun updateLabels() {
        styleBtn.text = "Gaya crosshair: " + Store.styles[prefs.getInt("style", 0)]
        colorBtn.text = "Warna crosshair: " + Store.colorNames[prefs.getInt("ci", 0)]
        pingBtn.text = "Server ping: " + (prefs.getString("pingHost", "1.1.1.1") ?: "1.1.1.1")
    }

    // ---------- Service ----------

    private fun wantService() = prefs.getBoolean("auto", false) ||
        prefs.getBoolean("crosshair", false) || prefs.getBoolean("monitor", false)

    private fun refreshService() {
        if (!wantService()) {
            stopService(Intent(this, OverlayService::class.java))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Izinkan 'Tampil di atas aplikasi lain', lalu kembali")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        prefs.edit().putInt("color", Store.colors[prefs.getInt("ci", 0)]).apply()
        startForegroundService(Intent(this, OverlayService::class.java))
    }

    private fun hasUsage(): Boolean {
        val a = getSystemService(APP_OPS_SERVICE) as AppOpsManager
        return a.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
        ) == AppOpsManager.MODE_ALLOWED
    }

    // ---------- Daftar game & profil ----------

    private fun launchables() = packageManager
        .queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        .filter { it.activityInfo.packageName != packageName }

    private fun renderGames() {
        gamesBox.removeAllViews()
        val list = Store.games(this)
        if (list.isEmpty()) {
            gamesBox.addView(TextView(this).apply {
                text = "Belum ada game. Ketuk + Tambah game."
                setTextColor(Color.parseColor("#9E9E9E"))
            })
        }
        list.forEach { p ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(mkButton("▶  " + p.name) { launchGame(p) },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(mkButton("Profil") { editProfile(p) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            gamesBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun addGame() {
        val have = Store.games(this).map { it.pkg }.toSet()
        val apps = launchables()
            .filter { it.activityInfo.packageName !in have }
            .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
        val names = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pilih game")
            .setItems(names) { _, i ->
                val list = Store.games(this)
                list.add(Store.Profile(apps[i].activityInfo.packageName, names[i]))
                Store.saveGames(this, list)
                renderGames()
            }
            .show()
    }

    private fun editProfile(p: Store.Profile) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
        }
        fun sw(t: String, v: Boolean): Switch {
            val s = Switch(this).apply {
                text = t
                isChecked = v
                setPadding(0, dp(8), 0, dp(8))
            }
            box.addView(s)
            return s
        }
        val cross = sw("Crosshair", p.crosshair)
        val mon = sw("Monitor", p.monitor)
        val dnd = sw("Jangan Ganggu", p.dnd)
        val st = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Store.styles
            )
            setSelection(p.style)
        }
        val co = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Store.colorNames
            )
            setSelection(p.color)
        }
        box.addView(st)
        box.addView(co)

        AlertDialog.Builder(this)
            .setTitle("Profil: " + p.name)
            .setView(box)
            .setPositiveButton("Simpan") { _, _ ->
                p.crosshair = cross.isChecked
                p.monitor = mon.isChecked
                p.dnd = dnd.isChecked
                p.style = st.selectedItemPosition
                p.color = co.selectedItemPosition
                val all = Store.games(this)
                val idx = all.indexOfFirst { it.pkg == p.pkg }
                if (idx >= 0) all[idx] = p
                Store.saveGames(this, all)
                if (p.dnd) {
                    val nm = getSystemService(NotificationManager::class.java)
                    if (!nm.isNotificationPolicyAccessGranted) {
                        toast("Izinkan akses Jangan Ganggu untuk Locky")
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    }
                }
            }
            .setNeutralButton("Hapus") { _, _ ->
                Store.saveGames(this, Store.games(this).filter { it.pkg != p.pkg })
                renderGames()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun launchGame(p: Store.Profile) {
        Perf.boost(this, p.pkg)
        val i = packageManager.getLaunchIntentForPackage(p.pkg)
        if (i == null) {
            toast("Game tidak ditemukan")
            return
        }
        if (!prefs.getBoolean("auto", false)) {
            toast("Aktifkan 'Auto-aktif' agar profil game berjalan")
        }
        startActivity(i)
    }

    // ---------- Alat ----------

    private fun pingDialog() {
        val et = EditText(this).apply {
            setText(prefs.getString("pingHost", "1.1.1.1"))
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("Server ping (host atau IP, port 443)")
            .setView(et)
            .setPositiveButton("Simpan") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isNotEmpty()) prefs.edit().putString("pingHost", v).apply()
                updateLabels()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun sessionsDialog() {
        val list = Store.sessions(this)
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        val msg = if (list.isEmpty()) "Belum ada sesi. Sesi tercatat otomatis saat game dari daftar dibuka (minimal 15 detik)."
        else list.joinToString("\n\n") { s ->
            val avg = if (s.avgPing < 0) "-" else "${s.avgPing} ms"
            val mx = if (s.maxPing < 0) "-" else "${s.maxPing} ms"
            s.name + "\n" + fmt.format(Date(s.start)) + " • " + (s.sec / 60) + " mnt " + (s.sec % 60) + " dtk\n" +
                "Suhu maks " + String.format(Locale.US, "%.1f", s.maxTemp) + "°C • Ping rata-rata " + avg + " (maks " + mx + ")"
        }
        AlertDialog.Builder(this)
            .setTitle("Statistik sesi")
            .setMessage(msg)
            .setPositiveButton("Tutup", null)
            .setNeutralButton("Hapus riwayat") { _, _ -> Store.clearSessions(this) }
            .show()
    }
}

// =====================================================================
//  BAGIAN "MODE PERFORMA" DI PANEL
// =====================================================================

fun Activity.perfSection(root: LinearLayout) {
    val act = this
    val d = resources.displayMetrics.density

    root.addView(TextView(act).apply {
        text = "Mode Performa"
        setTextColor(Color.parseColor("#9E9E9E"))
        textSize = 12f
        setPadding(0, (18 * d).toInt(), 0, (4 * d).toInt())
    })

    fun sw(t: String, key: String) {
        root.addView(Switch(act).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            isChecked = Store.prefs(act).getBoolean(key, true)
            setOnCheckedChangeListener { _, on ->
                Store.prefs(act).edit().putBoolean(key, on).apply()
            }
        })
    }

    fun btn(t: String, click: () -> Unit) {
        root.addView(Button(act).apply {
            text = t
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setOnClickListener { click() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = (8 * d).toInt()
        })
    }

    sw("Boost RAM otomatis saat game dibuka", "perfBoost")
    sw("Boost ulang saat RAM menipis (<12%)", "perfLow")
    sw("Info jaringan di monitor (WiFi, jitter, loss)", "perfNet")
    sw("Peringatan thermal & hemat daya", "perfThermal")

    btn("Boost sekarang") {
        val freed = Perf.boost(act, null)
        Toast.makeText(act, "Boost selesai, bebas ±$freed MB", Toast.LENGTH_LONG).show()
    }

    btn("Izinkan jalan di latar (abaikan optimasi baterai)") {
        val pm = act.getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(act.packageName)) {
            Toast.makeText(act, "Sudah diizinkan", Toast.LENGTH_SHORT).show()
        } else {
            act.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + act.packageName)
                )
            )
        }
    }
}
