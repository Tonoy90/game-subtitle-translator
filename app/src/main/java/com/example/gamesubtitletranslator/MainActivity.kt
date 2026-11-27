package com.example.gamesubtitletranslator

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val languages = linkedMapOf(
        "বাংলা" to "bn",
        "हिन्दी" to "hi",
        "اردو" to "ur",
        "العربية" to "ar",
        "Español" to "es",
        "Français" to "fr",
        "Bahasa Indonesia" to "id"
    )

    private var targetLang = "bn"

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_START
                    putExtra(CaptureService.EXTRA_CODE, result.resultCode)
                    putExtra(CaptureService.EXTRA_DATA, result.data)
                    putExtra(CaptureService.EXTRA_LANG, targetLang)
                }
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, "চালু হয়েছে। এখন গেমে যাও।", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "অনুমতি দেওয়া হয়নি", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("prefs", Context.MODE_PRIVATE)
        targetLang = prefs.getString("target_lang", "bn") ?: "bn"

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "Game Subtitle Translator"
            textSize = 22f
        }

        val label = TextView(this).apply {
            text = "ইংরেজি থেকে অনুবাদ হবে:"
            setPadding(0, pad, 0, 0)
        }

        val spinner = Spinner(this)
        val names = languages.keys.toList()
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val currentIndex = languages.values.indexOf(targetLang).coerceAtLeast(0)
        spinner.setSelection(currentIndex)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                targetLang = languages.values.toList()[pos]
                prefs.edit().putString("target_lang", targetLang).apply()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val startBtn = Button(this).apply {
            text = "চালু করো"
            setOnClickListener { startTranslating() }
        }

        val stopBtn = Button(this).apply {
            text = "বন্ধ করো"
            setOnClickListener {
                val intent = Intent(this@MainActivity, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_STOP
                }
                startService(intent)
            }
        }

        root.addView(title)
        root.addView(label)
        root.addView(spinner)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }

    private fun startTranslating() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "অন্য অ্যাপের ওপর দেখানোর অনুমতি দাও", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
