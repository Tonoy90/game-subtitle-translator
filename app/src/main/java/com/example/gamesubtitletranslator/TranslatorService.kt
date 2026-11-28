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

    private lateinit var boxView: TextView
    private lateinit var boxBg: GradientDrawable
    private lateinit var boxLp: WindowManager.LayoutParams
    private lateinit var bar: LinearLayout
    private lateinit var barLp: WindowManager.LayoutParams
    private lateinit var dot: TextView
    private lateinit var dotLp: WindowManager.LayoutParams
    private lateinit var langBtn: TextView
    private lateinit var editBtn: TextView

    private val langs = listOf(
        "bn" to "বাংলা", "hi" to "হিন্দি", "es" to "স্প্যানিশ",
        "ar" to "আরবি", "ja" to "জাপানি", "fr" to "ফরাসি",
        "id" to "ইন্দোনেশীয়", "tr" to "তুর্কি", "ru" to "রুশ"
    )
    private var langIndex = 0
    private val translators = HashMap<String, Translator>()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var fontSp = 20f
    @Volatile private var lastFrame: Bitmap? = null
    private var lastEnglish = ""
    private var covering = false
    private var editMode = false
    private var hidden = false
    private var emptyCount = 0
    @Volatile private var busy = false
    @Volatile private var running = false

    private val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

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
            lastFrame = null
            resetBox()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun resetBox() {
        boxLp.width = (sw * 0.6f).toInt()
        boxLp.height = (sh * 0.14f).toInt()
        boxLp.x = (sw * 0.2f).toInt()
        boxLp.y = (sh * 0.76f).toInt()
        applyBox()
    }

    private fun applyBox() {
        wm.updateViewLayout(boxView, boxLp)
        barLp.x = boxLp.x
        barLp.y = (boxLp.y - dp(46)).coerceAtLeast(0)
        wm.updateViewLayout(bar, barLp)
        dotLp.x = boxLp.x
        dotLp.y = (boxLp.y - dp(46)).coerceAtLeast(0)
        wm.updateViewLayout(dot, dotLp)
    }

    private fun refreshBox() {
        val stroke = when {
            hidden -> 0
            editMode -> dp(3)
            else -> dp(2)
        }
        val color = when {
            hidden -> Color.TRANSPARENT
            editMode -> Color.YELLOW
            else -> Color.GREEN
        }
        boxBg.setStroke(stroke, color)
        boxLp.flags = if (editMode) baseFlags
        else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        applyBox()
    }

    private fun showBox(text: String) {
        covering = text.isNotEmpty()
        boxView.text = text
        boxBg.setColor(if (covering) Color.argb(245, 10, 10, 10) else Color.TRANSPARENT)
    }

    private fun buildOverlay() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        boxBg = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(2), Color.GREEN)
            cornerRadius = dp(6).toFloat()
        }
        boxView = TextView(this).apply {
            background = boxBg
            setTextColor(Color.WHITE)
            textSize = fontSp
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        boxLp = WindowManager.LayoutParams(
            (sw * 0.6f).toInt(), (sh * 0.14f).toInt(), type,
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (sw * 0.2f).toInt()
            y = (sh * 0.76f).toInt()
        }
        wm.addView(boxView, boxLp)

        boxView.setOnTouchListener(object : View.OnTouchListener {
            var lx = 0f
            var ly = 0f
            var resizing = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lx = e.rawX
                        ly = e.rawY
                        resizing = e.x > v.width - dp(60) && e.y > v.height - dp(60)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - lx).toInt()
                        val dy = (e.rawY - ly).toInt()
                        lx = e.rawX
                        ly = e.rawY
                        if (resizing) {
                            boxLp.width = (boxLp.width + dx)
                                .coerceIn(dp(120), maxOf(dp(120), sw - boxLp.x))
                            boxLp.height = (boxLp.height + dy)
                                .coerceIn(dp(40), maxOf(dp(40), sh - boxLp.y))
                        } else {
                            boxLp.x = (boxLp.x + dx).coerceIn(0, maxOf(0, sw - boxLp.width))
                            boxLp.y = (boxLp.y + dy).coerceIn(0, maxOf(0, sh - boxLp.height))
                        }
                        applyBox()
                    }
                }
                return true
            }
        })

        fun btn(t: String) = TextView(this).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        editBtn = btn("✎ সাজাও")
        editBtn.setOnClickListener {
            editMode = !editMode
            editBtn.text = if (editMode) "✔ ঠিক আছে" else "✎ সাজাও"
            if (editMode && !covering) {
                boxView.text = "বক্স টেনে সরাও, ডান-নিচের কোণা টেনে মাপ বদলাও"
            }
            if (!editMode && !covering) boxView.text = ""
            refreshBox()
        }

        langBtn = btn("ভাষা: " + langs[0].second)
        langBtn.setOnClickListener {
            langIndex = (langIndex + 1) % langs.size
            langBtn.text = "ভাষা: " + langs[langIndex].second
            if (lastEnglish.isNotEmpty()) translate(lastEnglish)
        }

        val smaller = btn("A-")
        smaller.setOnClickListener {
            fontSp = (fontSp - 2f).coerceIn(12f, 40f)
            boxView.textSize = fontSp
        }
        val bigger = btn("A+")
        bigger.setOnClickListener {
            fontSp = (fontSp + 2f).coerceIn(12f, 40f)
            boxView.textSize = fontSp
        }
        val hide = btn("✕ লুকাও")
        hide.setOnClickListener {
            if (editMode) {
                editMode = false
                editBtn.text = "✎ সাজাও"
                if (!covering) boxView.text = ""
            }
            hidden = true
            bar.visibility = View.GONE
            dot.visibility = View.VISIBLE
            refreshBox()
        }
        val stop = btn("বন্ধ")
        stop.setOnClickListener { stopSelf() }

        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 0, 0, 0))
                cornerRadius = dp(10).toFloat()
            }
        }
        bar.addView(editBtn)
        bar.addView(langBtn)
        bar.addView(smaller)
        bar.addView(bigger)
        bar.addView(hide)
        bar.addView(stop)

        barLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type, baseFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = boxLp.x
            y = (boxLp.y - dp(46)).coerceAtLeast(0)
        }
        wm.addView(bar, barLp)

        dot = TextView(this).apply {
            text = "●"
            setTextColor(Color.WHITE)
            textSize = 16f
            alpha = 0.7f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(150, 0, 0, 0))
            }
            visibility = View.GONE
        }
        dot.setOnClickListener {
            hidden = false
            bar.visibility = View.VISIBLE
            dot.visibility = View.GONE
            refreshBox()
        }
        dotLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type, baseFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = boxLp.x
            y = (boxLp.y - dp(46)).coerceAtLeast(0)
        }
        wm.addView(dot, dotLp)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            checkSize()
            if (!busy && !editMode) {
                busy = true
                if (covering) {
                    boxView.alpha = 0f
                    main.postDelayed({ grab(true) }, 300)
                } else {
                    grab(false)
                }
            }
            main.postDelayed(this, if (covering) 1200L else 500L)
        }
    }

    private fun grab(fresh: Boolean) {
        if (!running) {
            busy = false
            return
        }
        val inset = dp(4)
        val x = boxLp.x + inset
        val y = boxLp.y + inset
        val w = boxLp.width - inset * 2
        val h = boxLp.height - inset * 2
        worker.execute {
            var bmp: Bitmap? = null
            try {
                bmp = crop(x, y, w, h, fresh)
            } catch (e: Exception) {
            }
            main.post { boxView.alpha = 1f }
            if (bmp == null || !running) {
                busy = false
                return@execute
            }
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { handleText(it.text) }
                .addOnCompleteListener { busy = false }
        }
    }

    private fun crop(x: Int, y: Int, w: Int, h: Int, fresh: Boolean): Bitmap? {
        val r = reader ?: return null
        val img = r.acquireLatestImage()
        var frame: Bitmap? = null
        if (img != null) {
            try {
                val p = img.planes[0]
                val full = Bitmap.createBitmap(
                    p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888
                )
                full.copyPixelsFromBuffer(p.buffer)
                frame = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
                lastFrame = frame
            } finally {
                img.close()
            }
        } else if (!fresh) {
            frame = lastFrame
        }
        val f = frame ?: return null
        val cx = x.coerceIn(0, f.width - 1)
        val cy = y.coerceIn(0, f.height - 1)
        val cw = w.coerceAtMost(f.width - cx).coerceAtLeast(1)
        val ch = h.coerceAtMost(f.height - cy).coerceAtLeast(1)
        return Bitmap.createBitmap(f, cx, cy, cw, ch)
    }

    private fun handleText(raw: String) {
        val t = raw.replace(Regex("\\*[^*]*\\*"), " ")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (t.length < 2) {
            emptyCount++
            if (emptyCount >= 3) {
                lastEnglish = ""
                if (covering) main.post { showBox("") }
            }
            return
        }
        emptyCount = 0
        if (t == lastEnglish) return
        lastEnglish = t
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
                    if (running && code == langs[langIndex].first && t == lastEnglish) {
                        showBox(res)
                    }
                }
            }
            .addOnFailureListener {
                showBox("ভাষার ফাইল নামানো যায়নি, ইন্টারনেট দেখো")
            }
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        try {
            if (::boxView.isInitialized) wm.removeView(boxView)
            if (::bar.isInitialized) wm.removeView(bar)
            if (::dot.isInitialized) wm.removeView(dot)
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
