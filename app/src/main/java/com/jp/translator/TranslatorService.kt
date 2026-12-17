package com.jp.translator

import android.animation.ValueAnimator
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

data class TranslatedBlock(
    val rect: Rect,
    val text: String,
    val bgColor: Int,
    val textColor: Int,
    val strokeColor: Int,
    val borderColor: Int,
    val textSize: Float,
    val isVertical: Boolean = false
)

class TranslatorService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: TranslationOverlayView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newFixedThreadPool(3)

    private var currentWidth = 0
    private var currentHeight = 0
    private var isProcessing = false
    private var isRunning = false

    private var hasOverlay = false
    private var stableSignature: IntArray? = null

    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val offlineTranslator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
    )

    private val japaneseRegex = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FAF]")
    private val kanjiRegex = Regex("[\\u4E00-\\u9FAF]")
    private val translationCache = ConcurrentHashMap<String, String>()

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val nextDelay = if (!isProcessing && imageReader != null) {
                checkAndProcessFrame()
            } else {
                500L
            }
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        setupOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = intent.getParcelableExtra<Intent>("DATA") ?: return START_NOT_STICKY

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                stopSelf()
            }
        }, mainHandler)

        val (w, h) = getRealScreenSize()
        setupOrResizeVirtualDisplay(w, h)

        isRunning = true
        mainHandler.removeCallbacks(scanLoop)
        mainHandler.postDelayed(scanLoop, 600)

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "jp_translator_channel"
        val channel = NotificationChannel(channelId, "Screen Translator", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Переводчик активен")
            .setContentText("Перевод японского текста в реальном времени")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupOverlay() {
        overlayView = TranslationOverlayView(this) { newW, newH ->
            if (mediaProjection != null && (newW != currentWidth || newH != currentHeight)) {
                hasOverlay = false
                stableSignature = null
                overlayView.updateBlocks(emptyList(), false)
                setupOrResizeVirtualDisplay(newW, newH)
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        windowManager.addView(overlayView, params)
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun setupOrResizeVirtualDisplay(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return

        currentWidth = width
        currentHeight = height
        val density = resources.displayMetrics.densityDpi

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        if (virtualDisplay == null) {
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "ScreenTranslator", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, null
            )
        } else {
            virtualDisplay?.resize(width, height, density)
            virtualDisplay?.surface = newReader.surface
        }

        imageReader = newReader
        oldReader?.close()
    }

    private fun acquireBitmap(): Bitmap? {
        val image = imageReader?.acquireLatestImage() ?: return null
        val planes = image.planes
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val rowPadding = rowStride - pixelStride * currentWidth

        val fullBitmap = Bitmap.createBitmap(
            currentWidth + rowPadding / pixelStride,
            currentHeight,
            Bitmap.Config.ARGB_8888
        )
        fullBitmap.copyPixelsFromBuffer(buffer)
        image.close()

        return if (rowPadding > 0) {
            val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, currentWidth, currentHeight)
            fullBitmap.recycle()
            cropped
        } else {
            fullBitmap
        }
    }

    private fun getFrameSignature(bitmap: Bitmap): IntArray {
        val grid = 10
        val sig = IntArray(grid * grid)
        var idx = 0
        for (x in 0 until grid) {
            for (y in 0 until grid) {
                val px = (bitmap.width * (x + 0.5f) / grid).toInt().coerceIn(0, bitmap.width - 1)
                val py = (bitmap.height * (y + 0.5f) / grid).toInt().coerceIn(0, bitmap.height - 1)
                sig[idx++] = bitmap.getPixel(px, py)
            }
        }
        return sig
    }

        private fun hasScreenChanged(oldSig: IntArray, newSig: IntArray): Boolean {
        if (oldSig.size != newSig.size) return true
        var changedPoints = 0
        for (i in newSig.indices) {
            val diff = abs(Color.red(oldSig[i]) - Color.red(newSig[i])) +
                    abs(Color.green(oldSig[i]) - Color.green(newSig[i])) +
                    abs(Color.blue(oldSig[i]) - Color.blue(newSig[i]))
            if (diff > 30) changedPoints++
        }
        // Срабатывает уже при изменении 6% экрана (даже если закрылось маленькое окно)
        return changedPoints > (newSig.size * 0.06f)
    }

    private fun checkAndProcessFrame(): Long {
        val bitmap = acquireBitmap() ?: return 250L
        val currentSig = getFrameSignature(bitmap)

        if (hasOverlay) {
            if (stableSignature == null) {
                stableSignature = currentSig
                bitmap.recycle()
                return 250L
            }
            if (!hasScreenChanged(stableSignature!!, currentSig)) {
                bitmap.recycle()
                return 250L
            }
            hasOverlay = false
            stableSignature = null
            overlayView.updateBlocks(emptyList(), false)
            bitmap.recycle()
            return 80L
        }

        isProcessing = true
        processBitmap(bitmap)
        return 250L
    }

    private fun isValidJapanese(text: String): Boolean {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return false
        if (clean.length == 1 && kanjiRegex.matches(clean)) return true
        val jpCount = japaneseRegex.findAll(clean).count()
        return jpCount >= 2 && (jpCount.toFloat() / clean.length) >= 0.45f
    }

    private fun computeBlockStyle(
        bitmap: Bitmap,
        rect: Rect,
        bgMode: String,
        highContrast: Boolean
    ): IntArray {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1

        // 1. Определяем цвет фона по настройкам
        val bgColor = when (bgMode) {
            "dark" -> Color.argb(245, 24, 26, 30)
            "light" -> Color.argb(245, 246, 247, 250)
            "glass" -> Color.argb(190, 18, 20, 24)
            else -> {
                if (maxX <= 0 || maxY <= 0) {
                    Color.argb(245, 24, 26, 30)
                } else {
                    val margin = 8
                    val bgSamples = mutableListOf<Int>()
                    val steps = 6
                    for (i in 0..steps) {
                        val x = (rect.left + (rect.width() * i) / steps).coerceIn(0, maxX)
                        val yTop = (rect.top - margin).coerceIn(0, maxY)
                        val yBot = (rect.bottom + margin).coerceIn(0, maxY)
                        bgSamples.add(bitmap.getPixel(x, yTop))
                        bgSamples.add(bitmap.getPixel(x, yBot))
                    }
                    val yMid = rect.centerY().coerceIn(0, maxY)
                    bgSamples.add(bitmap.getPixel((rect.left - margin).coerceIn(0, maxX), yMid))
                    bgSamples.add(bitmap.getPixel((rect.right + margin).coerceIn(0, maxX), yMid))

                    val bgR = bgSamples.sumOf { Color.red(it) } / bgSamples.size
                    val bgG = bgSamples.sumOf { Color.green(it) } / bgSamples.size
                    val bgB = bgSamples.sumOf { Color.blue(it) } / bgSamples.size
                    Color.argb(248, bgR, bgG, bgB)
                }
            }
        }

        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val bgLum = (0.299 * bgR + 0.587 * bgG + 0.114 * bgB) / 255.0

        // 2. Определяем цвет текста (строгий контраст или из оригинала)
        val textColor = if (highContrast || bgMode != "auto" || maxX <= 0 || maxY <= 0) {
            if (bgLum < 0.52) Color.WHITE else Color.rgb(20, 22, 26)
        } else {
            val interior = mutableListOf<Pair<Int, Int>>()
            val grid = 6
            for (ix in 1 until grid) {
                for (iy in 1 until grid) {
                    val px = (rect.left + (rect.width() * ix) / grid).coerceIn(0, maxX)
                    val py = (rect.top + (rect.height() * iy) / grid).coerceIn(0, maxY)
                    val p = bitmap.getPixel(px, py)
                    val dr = Color.red(p) - bgR
                    val dg = Color.green(p) - bgG
                    val db = Color.blue(p) - bgB
                    interior.add(p to (dr * dr + dg * dg + db * db))
                }
            }
            val topContrast = interior.sortedByDescending { it.second }.take(6).filter { it.second > 2500 }
            if (topContrast.isNotEmpty()) {
                val tR = topContrast.sumOf { Color.red(it.first) } / topContrast.size
                val tG = topContrast.sumOf { Color.green(it.first) } / topContrast.size
                val tB = topContrast.sumOf { Color.blue(it.first) } / topContrast.size
                Color.rgb(tR, tG, tB)
            } else {
                if (bgLum < 0.52) Color.WHITE else Color.rgb(20, 22, 26)
            }
        }

        // 3. Цвет обводки текста и тонкой рамки карточки
        val textLum = (0.299 * Color.red(textColor) + 0.587 * Color.green(textColor) + 0.114 * Color.blue(textColor)) / 255.0
        val strokeColor = if (textLum > 0.5) Color.argb(190, 0, 0, 0) else Color.argb(180, 255, 255, 255)
        val borderColor = if (bgLum < 0.52) Color.argb(65, 255, 255, 255) else Color.argb(55, 0, 0, 0)

        return intArrayOf(bgColor, textColor, strokeColor, borderColor)
    }

    private fun translateText(text: String, useOnline: Boolean, onResult: (String) -> Unit) {
        val cacheKey = (if (useOnline) "on:" else "off:") + text
        val cached = translationCache[cacheKey]
        if (cached != null) {
            onResult(cached)
            return
        }

        if (useOnline) {
            networkExecutor.execute {
                val onlineRes = fetchGoogleTranslate(text)
                if (!onlineRes.isNullOrBlank()) {
                    translationCache[cacheKey] = onlineRes
                    mainHandler.post { onResult(onlineRes) }
                } else {
                    // Если нет сети — подстраховываемся офлайн-словарём
                    mainHandler.post { translateOffline(text, cacheKey, onResult) }
                }
            }
        } else {
            translateOffline(text, cacheKey, onResult)
        }
    }

    private fun translateOffline(text: String, cacheKey: String, onResult: (String) -> Unit) {
        offlineTranslator.translate(text)
            .addOnSuccessListener { ruText ->
                translationCache[cacheKey] = ruText
                onResult(ruText)
            }
            .addOnFailureListener {
                onResult(text)
            }
    }

    private fun fetchGoogleTranslate(text: String): String? {
        return try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=ja&tl=ru&dt=t&q=$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode == 200) {
                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val jsonArray = JSONArray(response).getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until jsonArray.length()) {
                    sb.append(jsonArray.getJSONArray(i).getString(0))
                }
                sb.toString()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun processBitmap(bitmap: Bitmap) {
        val prefs = getSharedPreferences("jp_translator_prefs", Context.MODE_PRIVATE)
        val useOnline = prefs.getBoolean("use_online", false)
        val bgMode = prefs.getString("bg_mode", "auto") ?: "auto"
        val highContrast = prefs.getBoolean("high_contrast", true)
        val smoothFade = prefs.getBoolean("smooth_fade", true)

        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val jpBlocks = visionText.textBlocks.filter {
                    it.boundingBox != null && isValidJapanese(it.text)
                }

                if (jpBlocks.isEmpty()) {
                    bitmap.recycle()
                    isProcessing = false
                    return@addOnSuccessListener
                }

                    val prepared = jpBlocks.map { block ->
                    val box = block.boundingBox!!
                    val colors = computeBlockStyle(bitmap, box, bgMode, highContrast)

                    // Проверяем, расположен ли текст вертикально
                    val hasHorizontalLines = block.lines.any { line ->
                        val lb = line.boundingBox
                        lb != null && lb.width() > lb.height() * 1.3f
                    }
                    val isVertical = !hasHorizontalLines && box.height() > box.width() * 1.4f && block.text.length >= 2

                    val textSize = if (isVertical) {
                        (box.width() * 0.65f).coerceIn(22f, 44f)
                    } else {
                        val avgLineHeight = block.lines
                            .mapNotNull { it.boundingBox?.height() }
                            .average()
                            .takeIf { !it.isNaN() }
                            ?.toFloat() ?: box.height().toFloat()
                        (avgLineHeight * 0.85f).coerceIn(26f, 48f)
                    }

                    Triple(block.text, box, Triple(colors, textSize, isVertical))
                }
                bitmap.recycle()

                val translatedResults = mutableListOf<TranslatedBlock>()
                var completed = 0

                for ((origText, box, styleTriple) in prepared) {
                    val (colors, textSize, isVertical) = styleTriple
                    translateText(origText, useOnline) { ruText ->
                        translatedResults.add(
                            TranslatedBlock(
                                rect = box,
                                text = ruText,
                                bgColor = colors[0],
                                textColor = colors[1],
                                strokeColor = colors[2],
                                borderColor = colors[3],
                                textSize = textSize,
                                isVertical = isVertical
                            )
                        )
                        completed++
                        if (completed == prepared.size) {
                            overlayView.updateBlocks(translatedResults, smoothFade)
                            hasOverlay = true
                            stableSignature = null
                            isProcessing = false
                        }
                    }
                }
            }
            .addOnFailureListener {
                bitmap.recycle()
                isProcessing = false
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        mainHandler.removeCallbacks(scanLoop)
        networkExecutor.shutdownNow()
        virtualDisplay?.release()
        mediaProjection?.stop()
        imageReader?.close()
        if (::overlayView.isInitialized) {
            windowManager.removeView(overlayView)
        }
    }
}

class TranslationOverlayView(
    context: Context,
    private val onScreenResized: (Int, Int) -> Unit
) : View(context) {
    private var blocks: List<TranslatedBlock> = emptyList()
    private val viewLocation = IntArray(2)
    private var fadeAnimator: ValueAnimator? = null

    private val shadowPaint = Paint().apply {
        color = Color.argb(75, 0, 0, 0)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        isAntiAlias = true
    }
    private val textFillPaint = TextPaint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val textStrokePaint = TextPaint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            onScreenResized(w, h)
        }
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>, smoothFade: Boolean) {
        fadeAnimator?.cancel()
        blocks = newBlocks
        if (smoothFade && newBlocks.isNotEmpty()) {
            alpha = 0f
            invalidate()
            fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 180L
                addUpdateListener { anim ->
                    alpha = anim.animatedValue as Float
                }
                start()
            }
        } else {
            alpha = 1f
            postInvalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(viewLocation)
        val offsetX = viewLocation[0]
        val offsetY = viewLocation[1]
        val maxAllowedWidth = (width - 32).coerceAtLeast(160)

        for (block in blocks) {
            val rect = block.rect

            bgPaint.color = block.bgColor
            borderPaint.color = block.borderColor

            textFillPaint.color = block.textColor
            textFillPaint.textSize = block.textSize

            textStrokePaint.color = block.strokeColor
            textStrokePaint.textSize = block.textSize

            if (block.isVertical) {
                val singleLineWidth = textFillPaint.measureText(block.text).toInt() + 10
                val maxVertLen = (height - 32).coerceAtLeast(160)
                val desiredLen = maxOf(singleLineWidth, rect.height()).coerceAtMost(maxVertLen)

                val fillLayout = StaticLayout.Builder
                    .obtain(block.text, 0, block.text.length, textFillPaint, desiredLen)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.05f)
                    .build()

                val strokeLayout = StaticLayout.Builder
                    .obtain(block.text, 0, block.text.length, textStrokePaint, desiredLen)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.05f)
                    .build()

                val actualW = (0 until fillLayout.lineCount)
                    .maxOfOrNull { fillLayout.getLineWidth(it) }
                    ?.toInt() ?: desiredLen
                val boxW = maxOf(actualW, rect.height()) + 20f
                val boxH = maxOf(fillLayout.height, rect.width()) + 12f
                val cx = (rect.centerX() - offsetX).toFloat()
                val cy = (rect.centerY() - offsetY).toFloat()
                    .coerceIn(boxW / 2f + 8f, (height - boxW / 2f - 8f).coerceAtLeast(boxW / 2f + 8f))
                val radius = 14f

                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(90f)

                val halfW = boxW / 2f
                val halfH = boxH / 2f
                canvas.drawRoundRect(-halfW + 4f, -halfH - 2f, halfW + 4f, halfH - 2f, radius, radius, shadowPaint)
                canvas.drawRoundRect(-halfW, -halfH, halfW, halfH, radius, radius, bgPaint)
                canvas.drawRoundRect(-halfW, -halfH, halfW, halfH, radius, radius, borderPaint)

                canvas.translate(-desiredLen / 2f, -fillLayout.height / 2f)
                strokeLayout.draw(canvas)
                fillLayout.draw(canvas)
                canvas.restore()
                continue
            }       

            // Измеряем реальную ширину русского текста в одну строку
            val singleLineWidth = textFillPaint.measureText(block.text).toInt() + 10

            // Для однострочных пунктов меню расширяем карточку в ширину, чтобы не было переносов
            val desiredWidth = if (rect.height() < 80) {
                maxOf(singleLineWidth, rect.width()).coerceAtMost(maxAllowedWidth)
            } else {
                maxOf(rect.width() + 40, minOf(singleLineWidth, 650)).coerceAtMost(maxAllowedWidth)
            }

            // Если карточка у правого края экрана — сдвигаем влево, чтобы слово не рвалось
            val rawLeft = rect.left - offsetX
            val maxLeft = (width - desiredWidth - 16).coerceAtLeast(12)
            val left = rawLeft.coerceIn(12, maxLeft)

            val fillLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, textFillPaint, desiredWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.05f)
                .build()

            val strokeLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, textStrokePaint, desiredWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.05f)
                .build()

            // Центрируем текст по вертикальному центру оригинального японского блока
            val contentHeight = fillLayout.height
            val centerY = rect.centerY() - offsetY
            val maxTop = (height - contentHeight - 10).coerceAtLeast(10)
            val drawTop = (centerY - contentHeight / 2).coerceIn(10, maxTop)

            // Подгоняем ширину карточки вплотную под реальную ширину текста
            val actualTextWidth = (0 until fillLayout.lineCount)
                .maxOfOrNull { fillLayout.getLineWidth(it) }
                ?.toInt() ?: desiredWidth

            val bgLeft = (minOf(left, rawLeft) - 10).toFloat().coerceAtLeast(2f)
            val bgRight = (maxOf(left + actualTextWidth, rect.right - offsetX) + 10).toFloat()
            val bgTop = (minOf(drawTop, rect.top - offsetY) - 4).toFloat().coerceAtLeast(2f)
            val bgBottom = (maxOf(drawTop + contentHeight, rect.bottom - offsetY) + 4).toFloat()
            val radius = 14f

            canvas.drawRoundRect(bgLeft + 2f, bgTop + 4f, bgRight + 2f, bgBottom + 4f, radius, radius, shadowPaint)
            canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, radius, radius, bgPaint)
            canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, radius, radius, borderPaint)

            canvas.save()
            canvas.translate(left.toFloat(), drawTop.toFloat())
            strokeLayout.draw(canvas)
            fillLayout.draw(canvas)
            canvas.restore()
        }
    }
}
            
