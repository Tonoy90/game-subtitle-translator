package com.example.gamesubtitletranslator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

class TranslatorService : Service() {

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var sw = 0
    private var sh = 0
    private var dpi = 0

    private lateinit var frameView: View
    private lateinit var panel: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var langBtn: TextView
    private lateinit var frameLp: WindowManager.LayoutParams
    private lateinit var panelLp: WindowManager.LayoutParams

    private val langs = listOf(
        "bn" to "বাংলা", "hi" to "হিন্দি", "es" to "স্প্যানিশ",
        "ar" to "আরবি", "ja" to "জাপানি", "fr" to "ফরাসি",
        "id" to "ইন্দোনেশীয়", "tr" to "তুর্কি", "ru" to "রুশ"
    )
    private var langIndex = 0
    private val translators = HashMap<String, Translator>()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var lastSmall: IntArray? = null
    private var stableDone = true
    private var lastText = ""
    @Volatile private var busy = false
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        startFg()
        val code = intent.getIntExtra("code", 0)
        val data = intent.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }, main)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        readSize()
        setupCapture()
        buildOverlay()
        running = true
        main.postDelayed(tick, 400)
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("tr", "Translator", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "tr")
            .setContentTitle("অনুবাদ চলছে")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun readSize() {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        sw = m.widthPixels
        sh = m.heightPixels
        dpi = m.densityDpi
    }

    private fun setupCapture() {
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        display = projection!!.createVirtualDisplay(
            "cap", sw, sh, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, null
        )
    }

    private fun checkSize() {
        val ow = sw
        val oh = sh
        readSize()
        if (ow != sw || oh != sh) {
            reader?.close()
            reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            display?.resize(sw, sh, dpi)
            display?.surface = reader!!.surface
            lastSmall = null
            resetFrame()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun resetFrame() {
        frameLp.width = (sw * 0.6f).toInt()
        frameLp.height = (sh * 0.12f).toInt()
        frameLp.x = (sw * 0.2f).toInt()
        frameLp.y = (sh * 0.78f).toInt()
        applyFrame()
    }

    private fun applyFrame() {
        wm.updateViewLayout(frameView, frameLp)
        layoutPanel()
    }

    private fun layoutPanel() {
        val w = maxOf(frameLp.width, dp(320)).coerceAtMost(sw)
        val h = if (panel.height > 0) panel.height else dp(110)
        panelLp.width = w
        panelLp.x = frameLp.x.coerceAtMost(sw - w)
        panelLp.y = (frameLp.y - h - dp(6)).coerceAtLeast(0)
        wm.updateViewLayout(panel, panelLp)
    }

    private fun dragListener(onMove:
