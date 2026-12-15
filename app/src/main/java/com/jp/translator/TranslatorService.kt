package com.jp.translator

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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class TranslatedBlock(
    val rect: Rect,
    val text: String,
    val bgColor: Int,
    val textColor: Int,
    val textSize: Float
)

data class DetectedText(
    val text: String,
    val rect: Rect,
    val bgColor: Int,
    val textColor: Int,
    val textSize: Float
)

class TranslatorService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: TranslationOverlayView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentWidth = 0
    private var currentHeight = 0
    private var isProcessing = false
    private var isRunning = false

    // Храним текст с прошлого кадра для проверки неподвижности
    private var previousDetected: List<DetectedText> = emptyList()
    private var displayedKeys: Set<String> = emptySet()

    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val translator = Translation.getClient(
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
            if (!isProcessing && imageReader != null) {
                captureCleanFrame()
            }
            mainHandler.postDelayed(this, 1000)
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
        mainHandler.postDelayed(scanLoop, 800)

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "jp_translator_channel"
        val channel = NotificationChannel(channelId, "Screen Translator", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Переводчик активен")
            .setContentText("Распознавание неподвижного японского текста")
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
                previousDetected = emptyList()
                displayedKeys = emptySet()
                overlayView.updateBlocks(emptyList())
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

    private fun captureCleanFrame() {
        isProcessing = true
        val hadOverlay = displayedKeys.isNotEmpty()

        // Прячем плашки на мгновение, чтобы OCR увидел чистый японский текст
        if (hadOverlay) {
            overlayView.visibility = View.INVISIBLE
        }

        val delayMs = if (hadOverlay) 45L else 0L
        mainHandler.postDelayed({
            val image = imageReader?.acquireLatestImage()
            if (hadOverlay) {
                overlayView.visibility = View.VISIBLE
            }

            if (image == null) {
                // Если нового кадра нет, экран полностью статичен — оставляем всё как есть
                isProcessing = false
                return@postDelayed
            }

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

            val bitmap = if (rowPadding > 0) {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, currentWidth, currentHeight)
                fullBitmap.recycle()
                cropped
            } else {
                fullBitmap
            }

            processBitmap(bitmap)
        }, delayMs)
    }

    private fun isValidJapanese(text: String): Boolean {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return false
        if (clean.length == 1 && kanjiRegex.matches(clean)) return true
        val jpCount = japaneseRegex.findAll(clean).count()
        return jpCount >= 2 && (jpCount.toFloat() / clean.length) >= 0.45f
    }

    private fun isTextStationary(curr: DetectedText, prevList: List<DetectedText>): Boolean {
        return prevList.any { prev ->
            prev.text == curr.text &&
                    abs(prev.rect.left - curr.rect.left) < 30 &&
                    abs(prev.rect.top - curr.rect.top) < 30
        }
    }

    private fun extractColors(bitmap: Bitmap, rect: Rect): Pair<Int, Int> {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) return Color.rgb(25, 25, 25) to Color.WHITE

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
        val bgColor = Color.argb(255, bgR, bgG, bgB)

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
        val bgLum = (0.299 * bgR + 0.587 * bgG + 0.114 * bgB) / 255.0

        val textColor = if (topContrast.isNotEmpty()) {
            val tR = topContrast.sumOf { Color.red(it.first) } / topContrast.size
            val tG = topContrast.sumOf { Color.green(it.first) } / topContrast.size
            val tB = topContrast.sumOf { Color.blue(it.first) } / topContrast.size
            val textLum = (0.299 * tR + 0.587 * tG + 0.114 * tB) / 255.0
            if (abs(bgLum - textLum) < 0.35) {
                if (bgLum < 0.5) Color.WHITE else Color.BLACK
            } else {
                Color.rgb(tR, tG, tB)
            }
        } else {
            if (bgLum < 0.5) Color.WHITE else Color.BLACK
        }

        return bgColor to textColor
    }

    private fun processBitmap(bitmap: Bitmap) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val currentDetected = visionText.textBlocks.mapNotNull { block ->
                    val box = block.boundingBox ?: return@mapNotNull null
                    if (!isValidJapanese(block.text)) return@mapNotNull null

                    val (bgColor, textColor) = extractColors(bitmap, box)
                    val avgLineHeight = block.lines
                        .mapNotNull { it.boundingBox?.height() }
                        .average()
                        .takeIf { !it.isNaN() }
                        ?.toFloat() ?: box.height().toFloat()
                    val textSize = (avgLineHeight * 0.85f).coerceIn(26f, 48f)

                    DetectedText(block.text, box, bgColor, textColor, textSize)
                }
                bitmap.recycle()

                // Берём только тот текст, который не двигался с прошлого кадра
                val stationaryBlocks = currentDetected.filter { isTextStationary(it, previousDetected) }
                previousDetected = currentDetected

                if (stationaryBlocks.isEmpty()) {
                    if (displayedKeys.isNotEmpty()) {
                        displayedKeys = emptySet()
                        overlayView.updateBlocks(emptyList())
                    }
                    isProcessing = false
                    return@addOnSuccessListener
                }

                // Проверяем, изменился ли набор неподвижного текста на экране
                val newKeys = stationaryBlocks.map {
                    "${it.text}_${it.rect.left / 20}_${it.rect.top / 20}"
                }.toSet()

                if (newKeys == displayedKeys) {
                    isProcessing = false
                    return@addOnSuccessListener
                }

                val translatedResults = mutableListOf<TranslatedBlock>()
                var completed = 0

                for (item in stationaryBlocks) {
                    val cached = translationCache[item.text]
                    if (cached != null) {
                        translatedResults.add(
                            TranslatedBlock(item.rect, cached, item.bgColor, item.textColor, item.textSize)
                        )
                        completed++
                        if (completed == stationaryBlocks.size) {
                            displayedKeys = newKeys
                            overlayView.updateBlocks(translatedResults)
                            isProcessing = false
                        }
                    } else {
                        translator.translate(item.text)
                            .addOnSuccessListener { ruText ->
                                translationCache[item.text] = ruText
                                translatedResults.add(
                                    TranslatedBlock(item.rect, ruText, item.bgColor, item.textColor, item.textSize)
                                )
                            }
                            .addOnCompleteListener {
                                completed++
                                if (completed == stationaryBlocks.size) {
                                    displayedKeys = newKeys
                                    overlayView.updateBlocks(translatedResults)
                                    isProcessing = false
                                }
                            }
                    }
                }
            }
            .addOnFailureListener {
                isProcessing = false
                bitmap.recycle()
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        mainHandler.removeCallbacks(scanLoop)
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

    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val textPaint = TextPaint().apply {
        isAntiAlias = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            onScreenResized(w, h)
        }
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(viewLocation)
        val offsetX = viewLocation[0]
        val offsetY = viewLocation[1]
        val maxScreenWidth = width - 24

        for (block in blocks) {
            val rect = block.rect
            val left = (rect.left - offsetX).coerceAtLeast(8)
            val top = (rect.top - offsetY).coerceAtLeast(8)
            val availableWidth = (maxScreenWidth - left).coerceAtLeast(140)
            val boxWidth = maxOf(rect.width() + 24, 140).coerceAtMost(availableWidth)

            bgPaint.color = block.bgColor
            textPaint.color = block.textColor
            textPaint.textSize = block.textSize

            val staticLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, textPaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.05f)
                .build()

            val bgLeft = (left - 12).toFloat().coerceAtLeast(0f)
            val bgTop = (top - 6).toFloat().coerceAtLeast(0f)
            val bgRight = (left + maxOf(boxWidth, rect.width()) + 12).toFloat()
            val bgBottom = (top + maxOf(staticLayout.height, rect.height()) + 6).toFloat()

            canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, 10f, 10f, bgPaint)

            canvas.save()
            canvas.translate(left.toFloat(), top.toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }
}
