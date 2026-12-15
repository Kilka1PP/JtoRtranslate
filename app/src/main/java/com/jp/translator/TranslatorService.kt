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

class TranslatorService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: TranslationOverlayView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentWidth = 0
    private var currentHeight = 0
    private var activeBlocks: List<TranslatedBlock> = emptyList()
    private var lastFrameSignature: IntArray? = null

    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
    )

    private val japaneseRegex = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FAF]")
    private val kanjiRegex = Regex("[\\u4E00-\\u9FAF]")
    private val cyrillicRegex = Regex("[\\u0400-\\u04FF]")
    private val translationCache = ConcurrentHashMap<String, String>()
    private var lastProcessTime = 0L
    private var isProcessing = false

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

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "jp_translator_channel"
        val channel = NotificationChannel(channelId, "Screen Translator", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Переводчик активен")
            .setContentText("Распознавание японского текста в реальном времени")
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
                activeBlocks = emptyList()
                lastFrameSignature = null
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

    private fun isValidJapanese(text: String): Boolean {
        // Игнорируем блоки, если в них уже есть кириллица (наш собственный перевод)
        if (cyrillicRegex.containsMatchIn(text)) return false
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return false
        // Разрешаем одиночные кандзи (например, 低, 中, 高)
        if (clean.length == 1 && kanjiRegex.matches(clean)) return true
        val jpCount = japaneseRegex.findAll(clean).count()
        return jpCount >= 2 && (jpCount.toFloat() / clean.length) >= 0.45f
    }

    private fun setupOrResizeVirtualDisplay(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return

        currentWidth = width
        currentHeight = height
        val density = resources.displayMetrics.densityDpi

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        newReader.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()

            if (isProcessing || now - lastProcessTime < 750) {
                image.close()
                return@setOnImageAvailableListener
            }

            isProcessing = true
            lastProcessTime = now

            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * width

            val fullBitmap = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)
            image.close()

            // Обрезаем технический отступ справа, чтобы координаты не съезжали
            val bitmap = if (rowPadding > 0) {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
                fullBitmap.recycle()
                cropped
            } else {
                fullBitmap
            }

            processBitmap(bitmap)
        }, mainHandler)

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

    private fun getFrameSignature(bitmap: Bitmap): IntArray {
        val grid = 8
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

    private fun hasScreenChanged(oldSig: IntArray?, newSig: IntArray): Boolean {
        if (oldSig == null || oldSig.size != newSig.size) return true
        var changedPoints = 0
        for (i in newSig.indices) {
            val diff = abs(Color.red(oldSig[i]) - Color.red(newSig[i])) +
                    abs(Color.green(oldSig[i]) - Color.green(newSig[i])) +
                    abs(Color.blue(oldSig[i]) - Color.blue(newSig[i]))
            if (diff > 35) changedPoints++
        }
        // Если изменилось больше 15% контрольных точек (прокрутка, новое окно) — сбрасываем старые плашки
        return changedPoints > (newSig.size * 0.15f)
    }

    private fun sampleBorderColor(bitmap: Bitmap, rect: Rect): Int {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) return Color.rgb(25, 25, 25)

        val margin = 10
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
        return Color.argb(255, bgR, bgG, bgB)
    }

    private fun extractColors(bitmap: Bitmap, rect: Rect): Pair<Int, Int> {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) return Color.rgb(25, 25, 25) to Color.WHITE

        val bgColor = sampleBorderColor(bitmap, rect)
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)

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

    private fun overlapsActiveBlock(rect: Rect, existing: List<TranslatedBlock>): Boolean {
        for (block in existing) {
            val padded = Rect(
                block.rect.left - 16,
                block.rect.top - 12,
                block.rect.right + 16,
                block.rect.bottom + 12
            )
            if (Rect.intersects(padded, rect)) return true
        }
        return false
    }

    private fun processBitmap(bitmap: Bitmap) {
        val currentSig = getFrameSignature(bitmap)
        val screenChanged = hasScreenChanged(lastFrameSignature, currentSig)

        if (screenChanged) {
            lastFrameSignature = currentSig
            activeBlocks = emptyList()
            overlayView.updateBlocks(emptyList())
        }

        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val jpBlocks = visionText.textBlocks.filter { block ->
                    val box = block.boundingBox ?: return@filter false
                    isValidJapanese(block.text) && !overlapsActiveBlock(box, activeBlocks)
                }

                if (jpBlocks.isEmpty()) {
                    isProcessing = false
                    bitmap.recycle()
                    return@addOnSuccessListener
                }

                val prepared = jpBlocks.map { block ->
                    val box = block.boundingBox!!
                    val (bgColor, textColor) = extractColors(bitmap, box)
                    val avgLineHeight = block.lines
                        .mapNotNull { it.boundingBox?.height() }
                        .average()
                        .takeIf { !it.isNaN() }
                        ?.toFloat() ?: box.height().toFloat()
                    val textSize = (avgLineHeight * 0.78f).coerceIn(24f, 44f)
                    Triple(block.text, box, Triple(bgColor, textColor, textSize))
                }
                bitmap.recycle()

                val newResults = activeBlocks.toMutableList()
                var completed = 0

                for ((origText, box, style) in prepared) {
                    val (bgColor, textColor, textSize) = style
                    val cached = translationCache[origText]
                    if (cached != null) {
                        newResults.add(TranslatedBlock(box, cached, bgColor, textColor, textSize))
                        completed++
                        if (completed == prepared.size) {
                            activeBlocks = newResults
                            overlayView.updateBlocks(activeBlocks)
                            isProcessing = false
                        }
                    } else {
                        translator.translate(origText)
                            .addOnSuccessListener { ruText ->
                                translationCache[origText] = ruText
                                newResults.add(TranslatedBlock(box, ruText, bgColor, textColor, textSize))
                            }
                            .addOnCompleteListener {
                                completed++
                                if (completed == prepared.size) {
                                    activeBlocks = newResults
                                    overlayView.updateBlocks(activeBlocks)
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

            val bgLeft = (left - 14).toFloat().coerceAtLeast(0f)
            val bgTop = (top - 8).toFloat().coerceAtLeast(0f)
            val bgRight = (left + maxOf(boxWidth, rect.width()) + 14).toFloat()
            val bgBottom = (top + maxOf(staticLayout.height, rect.height()) + 8).toFloat()

            canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, 10f, 10f, bgPaint)

            canvas.save()
            canvas.translate(left.toFloat(), top.toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }
}
