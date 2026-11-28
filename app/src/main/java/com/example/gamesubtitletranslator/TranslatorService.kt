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

     private fun dragListener(onMove: (Int, Int) -> Unit) = object : View.OnTouchListener {
        var lx = 0f
        var ly = 0f
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lx = e.rawX; ly = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    onMove((e.rawX - lx).toInt(), (e.rawY - ly).toInt())
                    lx = e.rawX
                    ly = e.rawY
                }
            }
            return true
        }
    }

    private fun buildOverlay() {
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        frameView = View(this).apply {
            background = GradientDrawable().apply {
                setStroke(dp(2), Color.GREEN)
                setColor(Color.TRANSPARENT)
            }
        }
        frameLp = WindowManager.LayoutParams(
            10, 10, type, base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        frameLp.width = (sw * 0.6f).toInt()
        frameLp.height = (sh * 0.12f).toInt()
        frameLp.x = (sw * 0.2f).toInt()
        frameLp.y = (sh * 0.78f).toInt()
        wm.addView(frameView, frameLp)

        resultText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(dp(10), dp(4), dp(10), dp(8))
            text = "অনুবাদ এখানে দেখাবে"
        }
        fun btn(t: String) = TextView(this).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val move = btn("✥")
        move.setOnTouchListener(dragListener { dx, dy ->
            frameLp.x = (frameLp.x + dx).coerceIn(0, maxOf(0, sw - frameLp.width))
            frameLp.y = (frameLp.y + dy).coerceIn(0, maxOf(0, sh - frameLp.height))
            applyFrame()
        })
        val size = btn("⇲")
        size.setOnTouchListener(dragListener { dx, dy ->
            frameLp.width = (frameLp.width + dx).coerceIn(dp(120), maxOf(dp(120), sw - frameLp.x))
            frameLp.height = (frameLp.height + dy).coerceIn(dp(30), maxOf(dp(30), sh - frameLp.y))
            applyFrame()
        })
        langBtn = btn("ভাষা: " + langs[0].second)
        langBtn.setOnClickListener {
            langIndex = (langIndex + 1) % langs.size
            langBtn.text = "ভাষা: " + langs[langIndex].second
            if (lastText.isNotEmpty()) translate(lastText)
        }
        val stop = btn("✕")
        stop.setOnClickListener { stopSelf() }

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(move)
        bar.addView(size)
        bar.addView(langBtn)
        bar.addView(stop)

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 0, 0, 0))
                cornerRadius = dp(10).toFloat()
            }
        }
        panel.addView(bar)
        panel.addView(resultText)
        panelLp = WindowManager.LayoutParams(
            dp(320), WindowManager.LayoutParams.WRAP_CONTENT, type, base,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        panelLp.x = frameLp.x
        panelLp.y = (frameLp.y - dp(116)).coerceAtLeast(0)
        wm.addView(panel, panelLp)
        panel.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot) panel.post { layoutPanel() }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            checkSize()
            if (!busy) {
                busy = true
                val x = frameLp.x
                val y = frameLp.y
                val w = frameLp.width
                val h = frameLp.height
                worker.execute {
                    var started = false
                    try {
                        started = process(x, y, w, h)
                    } catch (e: Exception) {
                    } finally {
                        if (!started) busy = false
                    }
                }
            }
            main.postDelayed(this, 400)
        }
    }

    private fun process(x: Int, y: Int, w: Int, h: Int): Boolean {
        val r = reader ?: return false
        val img = r.acquireLatestImage() ?: return false
        val inset = 4
        val cx = (x + inset).coerceIn(0, img.width - 1)
        val cy = (y + inset).coerceIn(0, img.height - 1)
        val cw = (w - inset * 2).coerceAtMost(img.width - cx).coerceAtLeast(1)
        val ch = (h - inset * 2).coerceAtMost(img.height - cy).coerceAtLeast(1)
        val px = IntArray(cw * ch)
        try {
            val p = img.planes[0]
            val buf = p.buffer
            val ps = p.pixelStride
            val rs = p.rowStride
            for (row in 0 until ch) {
                for (col in 0 until cw) {
                    val o = (cy + row) * rs + (cx + col) * ps
                    val rr = buf.get(o).toInt() and 0xff
                    val gg = buf.get(o + 1).toInt() and 0xff
                    val bb = buf.get(o + 2).toInt() and 0xff
                    px[row * cw + col] = Color.rgb(rr, gg, bb)
                }
            }
        } finally {
            img.close()
        }
        val small = IntArray(32 * 8)
        for (sy in 0 until 8) {
            for (sx in 0 until 32) {
                val c = px[(sy * ch / 8) * cw + (sx * cw / 32)]
                small[sy * 32 + sx] =
                    (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
            }
        }
        val prev = lastSmall
        var changed = prev == null
        if (prev != null) {
            var d = 0
            for (i in small.indices) d += Math.abs(small[i] - prev[i])
            changed = d / small.size > 10
        }
        lastSmall = small
        if (changed) {
            stableDone = false
            return false
        }
        if (stableDone) return false
        stableDone = true
        val bmp = Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { handleText(it.text) }
            .addOnCompleteListener { busy = false }
        return true
    }

    private fun handleText(raw: String) {
        val t = raw.replace(Regex("\\*[^*]*\\*"), " ")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (t.length < 2 || t == lastText) return
        lastText = t
        translate(t)
    }

    private fun translate(t: String) {
        val code = langs[langIndex].first
        val tr = translators.getOrPut(code) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage("en")
                    .setTargetLanguage(code)
                    .build()
            )
        }
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                tr.translate(t).addOnSuccessListener { res ->
                    if (code == langs[langIndex].first && t == lastText) {
                        resultText.text = res
                    }
                }
            }
            .addOnFailureListener {
                resultText.text = "ভাষার ফাইল নামানো যায়নি, ইন্টারনেট দেখো"
            }
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        try {
            if (::frameView.isInitialized) wm.removeView(frameView)
            if (::panel.isInitialized) wm.removeView(panel)
        } catch (e: Exception) {
        }
        display?.release()
        reader?.close()
        projection?.stop()
        translators.values.forEach { it.close() }
        recognizer.close()
        worker.shutdown()
        super.onDestroy()
    }
}   
