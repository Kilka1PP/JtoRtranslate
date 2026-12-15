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
import android.view.View
import android.view.WindowManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import java.util.concurrent.ConcurrentHashMap

class TranslatorService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: TranslationOverlayView

    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
    )

    private val japaneseRegex = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FAF]")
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
        startScreenCapture()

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
        overlayView = TranslationOverlayView(this)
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

    private fun isMostlyJapanese(text: String): Boolean {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return false
        val jpCount = japaneseRegex.findAll(clean).count()
        return jpCount >= 2 && (jpCount.toFloat() / clean.length) >= 0.35f
    }

    private fun startScreenCapture() {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        val mainHandler = Handler(Looper.getMainLooper())

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ScreenTranslator", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()

            if (isProcessing || now - lastProcessTime < 900) {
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

            val bitmap = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            image.close()

            processBitmap(bitmap)
        }, mainHandler)
    }

    private fun processBitmap(bitmap: Bitmap) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val jpBlocks = visionText.textBlocks.filter { isMostlyJapanese(it.text) }
                if (jpBlocks.isEmpty()) {
                    overlayView.updateBlocks(emptyList())
                    isProcessing = false
                    bitmap.recycle()
                    return@addOnSuccessListener
                }

                val translatedResults = mutableListOf<Pair<Rect, String>>()
                var completed = 0

                for (block in jpBlocks) {
                    val box = block.boundingBox
                    if (box == null) {
                        completed++
                        continue
                    }

                    val cached = translationCache[block.text]
                    if (cached != null) {
                        translatedResults.add(box to cached)
                        completed++
                        if (completed == jpBlocks.size) {
                            overlayView.updateBlocks(translatedResults)
                            isProcessing = false
                            bitmap.recycle()
                        }
                    } else {
                        translator.translate(block.text)
                            .addOnSuccessListener { ruText ->
                                translationCache[block.text] = ruText
                                translatedResults.add(box to ruText)
                            }
                            .addOnCompleteListener {
                                completed++
                                if (completed == jpBlocks.size) {
                                    overlayView.updateBlocks(translatedResults)
                                    isProcessing = false
                                    bitmap.recycle()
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

class TranslationOverlayView(context: Context) : View(context) {
    private var blocks: List<Pair<Rect, String>> = emptyList()
    private val viewLocation = IntArray(2)

    private val bgPaint = Paint().apply {
        color = Color.argb(225, 18, 18, 18)
        style = Paint.Style.FILL
    }
    private val textPaint = TextPaint().apply {
        color = Color.WHITE
        textSize = 34f
        isAntiAlias = true
    }

    fun updateBlocks(newBlocks: List<Pair<Rect, String>>) {
        blocks = newBlocks
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(viewLocation)
        val offsetX = viewLocation[0]
        val offsetY = viewLocation[1]
        val maxScreenWidth = width - 24

        for ((rect, text) in blocks) {
            val left = (rect.left - offsetX).coerceAtLeast(12)
            val top = (rect.top - offsetY).coerceAtLeast(12)
            val availableWidth = (maxScreenWidth - left).coerceAtLeast(180)
            val boxWidth = rect.width().coerceIn(200, availableWidth)

            val staticLayout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.05f)
                .build()

            val bgRight = (left + boxWidth + 16).toFloat()
            val bgBottom = (top + staticLayout.height + 16).toFloat()

            canvas.drawRoundRect(
                (left - 8).toFloat(),
                (top - 8).toFloat(),
                bgRight,
                bgBottom,
                14f,
                14f,
                bgPaint
            )

            canvas.save()
            canvas.translate(left.toFloat(), top.toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }
}
