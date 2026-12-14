package com.bestllc.batterymonitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.File
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    companion object {
        const val ALERT_CHANNEL_ID = "best_bms_critical_alerts"
        const val PREFS_NAME = "best_bms_native_vault"
        const val KEY_STATE_JSON = "state_json_v6_3"
        const val LEGACY_KEY_V6_2 = "state_json_v6_2"
    }

    private lateinit var webView: WebView
    private lateinit var bleManager: NativeBleManager
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    @Volatile
    private var alarmThread: Thread? = null
    @Volatile
    private var alarmRunning: Boolean = false
    @Volatile
    private var activeAlarmTrack: AudioTrack? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ -> }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        val uri = res.data?.data
        if (res.resultCode == Activity.RESULT_OK && uri != null) {
            cb?.onReceiveValue(arrayOf(uri))
        } else {
            cb?.onReceiveValue(null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureAlertNotificationChannel()
        WebView.setWebContentsDebuggingEnabled(true)

        // Single-source-of-truth WindowInsets handling so bottom nav & header never sit under Android system bars
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#061326"))
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#061326"))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = true
                allowContentAccess = true
                textZoom = 100
            }
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback
                    return try {
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
                        }
                        fileChooserLauncher.launch(Intent.createChooser(intent, "Select BEST Backup JSON"))
                        true
                    } catch (_: Exception) {
                        fileUploadCallback = null
                        false
                    }
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("BEST Battery Monitor")
                        .setMessage(message ?: "")
                        .setPositiveButton("OK") { _, _ -> result?.confirm() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Confirm")
                        .setMessage(message ?: "")
                        .setPositiveButton("OK") { _, _ -> result?.confirm() }
                        .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    val input = EditText(this@MainActivity).apply {
                        setText(defaultValue ?: "")
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(message ?: "Input")
                        .setView(input)
                        .setPositiveButton("Save") { _, _ -> result?.confirm(input.text.toString()) }
                        .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }
            }
        }

        bleManager = NativeBleManager(
            context = this,
            onRequestPermissions = { requestNeededPermissionsIfMissing() },
            onRequestEnableBt = {
                try {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: Exception) {}
            },
            onScanDeviceFound = { mac, name, rssi, isJbd ->
                val m = JSONObject.quote(mac)
                val n = JSONObject.quote(name)
                evalJs("if(window.__onNativeScanDevice)window.__onNativeScanDevice($m,$n,$rssi,$isJbd);")
            },
            onSlotStateChanged = { slotKey, state, mac, name ->
                val sk = JSONObject.quote(slotKey)
                val st = JSONObject.quote(state)
                val m = JSONObject.quote(mac)
                val n = JSONObject.quote(name)
                evalJs("if(window.__onNativeBleState)window.__onNativeBleState($sk,$st,$m,$n);")
            },
            onSlotBytesReceived = { slotKey, hexBytes ->
                val sk = JSONObject.quote(slotKey)
                val hx = JSONObject.quote(hexBytes)
                evalJs("if(window.__onNativeBleBytes)window.__onNativeBleBytes($sk,$hx);")
            }
        )

        BleKeepAliveService.onBackgroundTick = {
            evalJs("if(window.__onNativeBackgroundTick)window.__onNativeBackgroundTick();")
        }

        webView.addJavascriptInterface(JsBridge(), "BestNativeBle")
        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootContainer)
        webView.loadUrl("file:///android_asset/index.html")

        // Request permissions after WebView attaches so touch focus is never lost on startup
        webView.postDelayed({ requestNeededPermissionsIfMissing() }, 900L)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){return window.__handleAndroidBack ? Boolean(window.__handleAndroidBack()) : false;})()"
                ) { res ->
                    if (res != "true") {
                        finish()
                    }
                }
            }
        })
    }

    override fun onDestroy() {
        if (isFinishing) {
            stopNativeAlarmInternal()
            BleKeepAliveService.onBackgroundTick = null
            stopWatchServiceSafely()
            bleManager.disconnectAll()
        }
        super.onDestroy()
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {}
        }
    }

    private fun requestNeededPermissionsIfMissing() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun ensureAlertNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            ALERT_CHANNEL_ID,
            "BEST Low-Wh Reserve Alarms",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Critical Low-Wh battery reserve threshold alarms"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 500L, 150L, 500L, 150L, 700L)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    private fun stopWatchServiceSafely() {
        if (!BleKeepAliveService.isRunning) return
        try {
            stopService(Intent(this, BleKeepAliveService::class.java))
        } catch (_: Exception) {}
    }

    private fun startNativeAlarmInternal(style: String) {
        stopNativeAlarmInternal()
        if (style == "silent") return
        alarmRunning = true
        val isKlaxon = style == "klaxon"

        alarmThread = Thread {
            val sampleRate = 22050
            val totalSamples = (sampleRate * 1.15).toInt()
            val pcm = ShortArray(totalSamples)

            if (isKlaxon) {
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / sampleRate.toDouble()
                    val localT = if (t < 0.54) t else (t - 0.54)
                    if (localT <= 0.48 && t < 1.08) {
                        val freq = if (localT < 0.36) (580.0 + (localT / 0.36) * 1100.0) else 2420.0
                        val s1 = if (sin(2.0 * Math.PI * freq * t) >= 0.0) 0.55 else -0.55
                        val s2 = sin(2.0 * Math.PI * (freq * 1.5) * t) * 0.35
                        pcm[i] = ((s1 + s2) * Short.MAX_VALUE.toDouble()).toInt().coerceIn(-32760, 32760).toShort()
                    }
                }
            } else {
                val pulses = doubleArrayOf(0.00, 0.14, 0.28, 0.42, 0.72, 0.86)
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / sampleRate.toDouble()
                    val on = pulses.any { p -> t >= p && t <= (p + 0.095) }
                    if (on) {
                        val hi = if (sin(2.0 * Math.PI * 2420.0 * t) >= 0.0) 0.52 else -0.52
                        val det = sin(2.0 * Math.PI * 2442.0 * t) * 0.24
                        val sub = if (sin(2.0 * Math.PI * 1210.0 * t) >= 0.0) 0.18 else -0.18
                        pcm[i] = ((hi + det + sub) * Short.MAX_VALUE.toDouble()).toInt().coerceIn(-32760, 32760).toShort()
                    }
                }
            }

            try {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.setLoopPoints(0, pcm.size, -1)
                activeAlarmTrack = track
                track.play()

                val startedAt = System.currentTimeMillis()
                while (alarmRunning && (System.currentTimeMillis() - startedAt) < 90_000L) {
                    Thread.sleep(200L)
                }
            } catch (_: Exception) {
            } finally {
                try { activeAlarmTrack?.stop() } catch (_: Exception) {}
                try { activeAlarmTrack?.release() } catch (_: Exception) {}
                activeAlarmTrack = null
                alarmRunning = false
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun stopNativeAlarmInternal() {
        alarmRunning = false
        try { activeAlarmTrack?.stop() } catch (_: Exception) {}
        try { activeAlarmTrack?.release() } catch (_: Exception) {}
        activeAlarmTrack = null
        alarmThread?.interrupt()
        alarmThread = null
    }

    inner class JsBridge {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun getAppVersion(): String = "6.3"

        @JavascriptInterface
        fun requestAppPermissions() {
            runOnUiThread { requestNeededPermissionsIfMissing() }
        }

        @JavascriptInterface
        fun saveStateJson(json: String) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STATE_JSON, json)
                .apply()
        }

        @JavascriptInterface
        fun loadStateJson(): String {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cur = prefs.getString(KEY_STATE_JSON, "") ?: ""
            if (cur.length > 10) return cur
            return prefs.getString(LEGACY_KEY_V6_2, "") ?: ""
        }

        @JavascriptInterface
        fun startScan() {
            bleManager.startScan()
        }

        @JavascriptInterface
        fun stopScan() {
            bleManager.stopScan()
        }

        @JavascriptInterface
        fun connectMac(slotKey: String, mac: String) {
            bleManager.connectMac(slotKey, mac)
        }

        @JavascriptInterface
        fun disconnectSlot(slotKey: String) {
            bleManager.disconnectSlot(slotKey)
        }

        @JavascriptInterface
        fun disconnectAll() {
            bleManager.disconnectAll()
        }

        @JavascriptInterface
        fun writeHex(slotKey: String, hexPayload: String, forceWithResponse: Boolean): Boolean {
            return bleManager.writeHex(slotKey, hexPayload, forceWithResponse)
        }

        @JavascriptInterface
        fun startNativeAlarm(style: String) {
            startNativeAlarmInternal(style)
        }

        @JavascriptInterface
        fun stopNativeAlarm() {
            stopNativeAlarmInternal()
        }

        @JavascriptInterface
        fun setKeepScreenOn(keepOn: Boolean) {
            runOnUiThread {
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun setBackgroundService(enable: Boolean, title: String, subtitle: String) {
            runOnUiThread {
                if (!enable) {
                    stopWatchServiceSafely()
                    return@runOnUiThread
                }
                if (!bleManager.hasBlePermissions()) {
                    requestNeededPermissionsIfMissing()
                    return@runOnUiThread
                }
                try {
                    val intent = Intent(this@MainActivity, BleKeepAliveService::class.java).apply {
                        action = BleKeepAliveService.ACTION_START
                        putExtra(BleKeepAliveService.EXTRA_TITLE, title)
                        putExtra(BleKeepAliveService.EXTRA_SUBTITLE, subtitle)
                    }
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun updateServiceStatus(title: String, subtitle: String) {
            if (!BleKeepAliveService.isRunning) return
            runOnUiThread {
                try {
                    val intent = Intent(this@MainActivity, BleKeepAliveService::class.java).apply {
                        action = BleKeepAliveService.ACTION_UPDATE
                        putExtra(BleKeepAliveService.EXTRA_TITLE, title)
                        putExtra(BleKeepAliveService.EXTRA_SUBTITLE, subtitle)
                    }
                    startService(intent)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun postNotification(title: String, body: String, critical: Boolean) {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestNeededPermissionsIfMissing()
                    return@runOnUiThread
                }
                val launchIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val pi = PendingIntent.getActivity(
                    this@MainActivity,
                    1,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(this@MainActivity, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_bolt)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(if (critical) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(if (critical) 9911 else 9912, notif)
            }
        }

        @JavascriptInterface
        fun vibratePattern(msCsv: String) {
            try {
                val timings = listOf(0L) + msCsv.split(",").mapNotNull { it.trim().toLongOrNull() }
                if (timings.size < 2) return
                val vib = getVibrator() ?: return
                vib.vibrate(VibrationEffect.createWaveform(timings.toLongArray(), -1))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun stopVibrate() {
            try {
                getVibrator()?.cancel()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun shareCsv(filename: String, csvContent: String) {
            shareFile(filename, "text/csv", csvContent)
        }

        @JavascriptInterface
        fun shareFile(filename: String, mimeType: String, content: String) {
            runOnUiThread {
                try {
                    val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "BEST_BMS_Export.txt" }
                    val outFile = File(cacheDir, safeName)
                    outFile.writeText(content, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        outFile
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType.ifBlank { "text/plain" }
                        putExtra(Intent.EXTRA_SUBJECT, safeName)
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "Export $safeName"))
                } catch (_: Exception) {}
            }
        }

        private fun getVibrator(): Vibrator? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }
    }
}
