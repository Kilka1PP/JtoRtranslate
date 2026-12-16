package com.jp.translator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, TranslatorService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            startForegroundService(serviceIntent)
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("jp_translator_prefs", Context.MODE_PRIVATE)

        val scrollView = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        scrollView.addView(layout)

        statusText = TextView(this).apply {
            text = "Проверка офлайн-словаря..."
            textSize = 15f
            setPadding(0, 0, 0, 24)
        }
        layout.addView(statusText)

        // --- Кнопки управления ---
        val startBtn = Button(this).apply {
            text = "Запустить переводчик экрана"
            setOnClickListener { checkPermissionsAndStart() }
        }
        val stopBtn = Button(this).apply {
            text = "Остановить"
            setOnClickListener {
                stopService(Intent(this@MainActivity, TranslatorService::class.java))
                statusText.text = "Остановлено."
            }
        }
        layout.addView(startBtn)
        layout.addView(stopBtn)

        // --- Раздел: Выбор переводчика ---
        layout.addView(makeSectionTitle("Переводчик"))
        val engineGroup = RadioGroup(this)
        val rbOffline = RadioButton(this).apply { id = 101; text = "Офлайн (ML Kit — быстро, без интернета)" }
        val rbOnline = RadioButton(this).apply { id = 102; text = "Онлайн (Google Translate — точнее)" }
        engineGroup.addView(rbOffline)
        engineGroup.addView(rbOnline)
        engineGroup.check(if (prefs.getBoolean("use_online", false)) 102 else 101)
        engineGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putBoolean("use_online", checkedId == 102).apply()
        }
        layout.addView(engineGroup)

        // --- Раздел: Цвет фона плашек ---
        layout.addView(makeSectionTitle("Цвет фона текста"))
        val bgGroup = RadioGroup(this)
        val rbBgAuto = RadioButton(this).apply { id = 201; text = "Авто (подстраивается под экран)" }
        val rbBgDark = RadioButton(this).apply { id = 202; text = "Тёмный (графитовый)" }
        val rbBgLight = RadioButton(this).apply { id = 203; text = "Светлый (белый)" }
        val rbBgGlass = RadioButton(this).apply { id = 204; text = "Полупрозрачный тёмный" }
        bgGroup.addView(rbBgAuto)
        bgGroup.addView(rbBgDark)
        bgGroup.addView(rbBgLight)
        bgGroup.addView(rbBgGlass)

        val savedBg = prefs.getString("bg_mode", "auto")
        bgGroup.check(
            when (savedBg) {
                "dark" -> 202
                "light" -> 203
                "glass" -> 204
                else -> 201
            }
        )
        bgGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                202 -> "dark"
                203 -> "light"
                204 -> "glass"
                else -> "auto"
            }
            prefs.edit().putString("bg_mode", mode).apply()
        }
        layout.addView(bgGroup)

        // --- Раздел: Внешний вид и анимация ---
        layout.addView(makeSectionTitle("Дизайн и эффекты"))

        val contrastSwitch = Switch(this).apply {
            text = "Высокая контрастность текста"
            isChecked = prefs.getBoolean("high_contrast", true)
            setPadding(0, 16, 0, 16)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean("high_contrast", isChecked).apply()
            }
        }
        layout.addView(contrastSwitch)

        val fadeSwitch = Switch(this).apply {
            text = "Плавное появление плашек"
            isChecked = prefs.getBoolean("smooth_fade", true)
            setPadding(0, 16, 0, 16)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean("smooth_fade", isChecked).apply()
            }
        }
        layout.addView(fadeSwitch)

        setContentView(scrollView)
        downloadModel()
    }

    private fun makeSectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 36, 0, 12)
        }
    }

    private fun downloadModel() {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
        val translator = Translation.getClient(options)
        statusText.text = "Загрузка офлайн-словаря JA -> RU..."
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { statusText.text = "Словарь готов! Можно запускать." }
            .addOnFailureListener { statusText.text = "Ошибка загрузки словаря: ${it.message}" }
    }

    private fun checkPermissionsAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите показ поверх других окон", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }
}
