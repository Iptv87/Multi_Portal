package com.example.portalscannerdual

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object ScanBus {
    val results = mutableListOf<DualResult>()
    var portal1: String = ""
    var portal2: String = ""
    var startMac: String = ""
    var endMac: String = ""
    var lastScannedMac: String = ""
    var progressText: String = "Idle"
    var percent: Int = 0
    var found1: Int = 0
    var found2: Int = 0
    var scannedCount: Int = 0
    var totalCount: Int = 0
    var startTime: String = ""
    var endTime: String = ""
    var scanning: Boolean = false
    var paused: Boolean = false
    var onUpdate: (() -> Unit)? = null
    val cancelled = AtomicBoolean(false)

    private const val CACHE_FILE = "scan_cache_dual.json"

    fun emit() { onUpdate?.invoke() }

    fun reset() {
        results.clear()
        portal1 = ""
        portal2 = ""
        startMac = ""
        endMac = ""
        lastScannedMac = ""
        progressText = "Idle"
        percent = 0
        found1 = 0
        found2 = 0
        scannedCount = 0
        totalCount = 0
        startTime = ""
        endTime = ""
        scanning = false
        paused = false
        cancelled.set(false)
    }

    fun clearAll(ctx: Context) {
        reset()
        try {
            File(ctx.filesDir, CACHE_FILE).delete()
        } catch (_: Exception) {}
        emit()
    }

    fun recount() {
        found1 = results.count { it.result1?.valid == true }
        found2 = results.count { it.result2?.valid == true }
    }

    private fun resultToJson(r: ScanResult?): JSONObject? {
        if (r == null) return null
        return JSONObject().apply {
            put("mac", r.mac)
            put("valid", r.valid)
            put("expires", r.expires)
            put("info", r.info)
            put("host", r.host)
        }
    }

    private fun jsonToResult(o: JSONObject?): ScanResult? {
        if (o == null) return null
        return ScanResult(
            o.optString("mac"),
            o.optBoolean("valid"),
            o.optString("expires"),
            o.optString("info"),
            o.optString("host")
        )
    }

    fun saveCache(ctx: Context) {
        try {
            val arr = JSONArray()
            results.forEach { d ->
                arr.put(JSONObject().apply {
                    put("mac", d.mac)
                    put("r1", resultToJson(d.result1))
                    put("r2", resultToJson(d.result2))
                })
            }
            val root = JSONObject().apply {
                put("portal1", portal1)
                put("portal2", portal2)
                put("startMac", startMac)
                put("endMac", endMac)
                put("lastScannedMac", lastScannedMac)
                put("percent", percent)
                put("found1", found1)
                put("found2", found2)
                put("scannedCount", scannedCount)
                put("totalCount", totalCount)
                put("startTime", startTime)
                put("endTime", endTime)
                put("results", arr)
            }
            File(ctx.filesDir, CACHE_FILE).writeText(root.toString())
        } catch (_: Exception) {}
    }

    fun loadCache(ctx: Context) {
        try {
            val f = File(ctx.filesDir, CACHE_FILE)
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            portal1 = root.optString("portal1", "")
            portal2 = root.optString("portal2", "")
            startMac = root.optString("startMac", "")
            endMac = root.optString("endMac", "")
            lastScannedMac = root.optString("lastScannedMac", "")
            percent = root.optInt("percent", 0)
            found1 = root.optInt("found1", 0)
            found2 = root.optInt("found2", 0)
            scannedCount = root.optInt("scannedCount", 0)
            totalCount = root.optInt("totalCount", 0)
            startTime = root.optString("startTime", "")
            endTime = root.optString("endTime", "")
            val arr = root.optJSONArray("results") ?: JSONArray()
            results.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                results.add(
                    DualResult(
                        o.optString("mac"),
                        jsonToResult(o.optJSONObject("r1")),
                        jsonToResult(o.optJSONObject("r2"))
                    )
                )
            }
            recount()
            if (results.isNotEmpty() || portal1.isNotEmpty()) {
                progressText = "Loaded cached: ${results.size} results | Scanned ${scannedCount}"
            }
        } catch (_: Exception) {}
    }
}

class ScanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private val CHANNEL_ID = "scan_channel"
    private val FG_ID = 1001
    private val RESULT_ID = 1002
    private val REPORT_ID = 1003

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private val contentIntent: PendingIntent by lazy {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (ScanBus.results.isEmpty() && !ScanBus.scanning) {
            ScanBus.loadCache(this)
            ScanBus.emit()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Portal Scanner Dual",
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "Scan progress and results"
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun fgNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Portal Scanner Dual")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p1 = intent?.getStringExtra("portal1") ?: return START_NOT_STICKY
        val p2 = intent.getStringExtra("portal2") ?: ""
        val prefix = intent.getStringExtra("prefix") ?: "00:1A:79"
        val startHex = intent.getIntExtra("startHex", 0)
        val endHex = intent.getIntExtra("endHex", 255)
        val concurrency = intent.getIntExtra("concurrency", 4)
        val delayMs = intent.getLongExtra("delayMs", 400L)
        val startMac = intent.getStringExtra("startMac") ?: ""
        val endMac = intent.getStringExtra("endMac") ?: ""

        startForeground(FG_ID, fgNotification("Starting dual scan..."))

        ScanBus.reset()
        ScanBus.portal1 = p1
        ScanBus.portal2 = p2
        ScanBus.startMac = startMac
        ScanBus.endMac = endMac
        ScanBus.totalCount = endHex - startHex + 1
        ScanBus.startTime = dateFmt.format(Date())
        ScanBus.endTime = ""
        ScanBus.scanning = true
        ScanBus.paused = false
        ScanBus.emit()

        val scanner = StalkerScanner()
        job?.cancel()
        job = scope.launch {
            var sinceSave = 0
            var lastSaveMs = 0L

            scanner.scanDualRange(
                portal1 = p1,
                portal2 = p2,
                prefix = prefix,
                startHex = startHex,
                endHex = endHex,
                concurrencyPerHost = concurrency,
                delayMs = delayMs,
                onProgress = { tested, total, pct, mac ->
                    ScanBus.percent = pct
                    ScanBus.scannedCount = tested
                    ScanBus.totalCount = total
                    ScanBus.lastScannedMac = mac
                    ScanBus.progressText = "Tested $tested/$total ($pct%) | $mac"
                    ScanBus.emit()

                    // Persist frequently so background kill does not lose data
                    sinceSave++
                    val now = System.currentTimeMillis()
                    if (sinceSave >= 10 || now - lastSaveMs > 1000L) {
                        sinceSave = 0
                        lastSaveMs = now
                        ScanBus.saveCache(this@ScanService)
                    }

                    val nm = getSystemService(NotificationManager::class.java)
                    val state = if (ScanBus.paused) "Paused" else "Scanning"
                    nm.notify(
                        FG_ID,
                        fgNotification("$state $pct% — H1:${ScanBus.found1} H2:${ScanBus.found2}")
                    )
                },
                onValidFound = { dual ->
                    ScanBus.results.add(dual)
                    ScanBus.recount()
                    ScanBus.saveCache(this@ScanService)
                    ScanBus.emit()
                    val nm = getSystemService(NotificationManager::class.java)
                    val parts = mutableListOf<String>()
                    dual.result1?.let { if (it.valid) parts.add("H1: ${it.expires.ifEmpty { "active" }}") }
                    dual.result2?.let { if (it.valid) parts.add("H2: ${it.expires.ifEmpty { "active" }}") }
                    nm.notify(
                        RESULT_ID,
                        NotificationCompat.Builder(this@ScanService, CHANNEL_ID)
                            .setContentTitle("Valid MAC found!")
                            .setContentText("${dual.mac} — ${parts.joinToString(" | ")}")
                            .setSmallIcon(android.R.drawable.stat_notify_chat)
                            .setAutoCancel(true)
                            .setContentIntent(contentIntent)
                            .build()
                    )
                },
                isPaused = { ScanBus.paused },
                isCancelled = { ScanBus.cancelled.get() }
            )

            if (ScanBus.endTime.isEmpty()) {
                ScanBus.endTime = dateFmt.format(Date())
            }
            ScanBus.scanning = false
            ScanBus.paused = false
            ScanBus.recount()
            ScanBus.progressText =
                "Done — Scanned ${ScanBus.scannedCount} | H1:${ScanBus.found1} H2:${ScanBus.found2}"
            ScanBus.percent = 100
            ScanBus.saveCache(this@ScanService)
            ScanBus.emit()

            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                REPORT_ID,
                NotificationCompat.Builder(this@ScanService, CHANNEL_ID)
                    .setContentTitle("Scan finished")
                    .setContentText(
                        "End: ${ScanBus.endTime} | Scanned: ${ScanBus.scannedCount} | " +
                            "Found H1:${ScanBus.found1} H2:${ScanBus.found2}"
                    )
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true)
                    .setContentIntent(contentIntent)
                    .build()
            )

            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ScanBus.saveCache(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ScanBus.saveCache(this)
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
