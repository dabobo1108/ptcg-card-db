package com.ptcgl.translator.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.ptcgl.translator.R
import com.ptcgl.translator.model.LlmConfig
import com.ptcgl.translator.model.RoiConfig
import com.ptcgl.translator.overlay.FloatingOverlayManager
import com.ptcgl.translator.overlay.QuickSearchOverlay
import com.ptcgl.translator.overlay.RoiSelectorOverlay
import com.ptcgl.translator.translate.TranslationPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 屏幕采集与翻译前台保活服务 v1.6
 * 核心根治“点开新卡却显示上一张旧卡”的底层 Bug：
 * - 挂载独立后台 HandlerThread + OnImageAvailableListener 实时排空 ImageReader 缓冲队列，
 *   平时 0 拷贝直接 close()，彻底杜绝旧帧堆积在缓冲区。
 * - 每次点击精灵球或自动跟随检测时，通过 pendingFrameDeferred 拿取【此刻最新鲜的实时帧】，
 *   100% 保证所见即所译！
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isBusy = AtomicBoolean(false)

    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private val pendingFrame = AtomicReference<CompletableDeferred<Bitmap?>?>(null)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private lateinit var overlayManager: FloatingOverlayManager
    private lateinit var pipeline: TranslationPipeline
    private var roiEditor: RoiSelectorOverlay? = null
    private var quickSearch: QuickSearchOverlay? = null

    private var autoFollowJob: Job? = null
    private var lastRecognizedHash: Long = 0L
    private var lastRecognizedTitle: String = ""

    private var captureWidth = 1280
    private var captureHeight = 2772
    private var captureDensity = 440

    override fun onCreate() {
        super.onCreate()
        frameThread = HandlerThread("PTCGLFrameDrain").apply { start() }
        frameHandler = Handler(frameThread!!.looper)

        pipeline = TranslationPipeline(this)
        overlayManager = FloatingOverlayManager(
            context = this,
            onTriggerCapture = { triggerSingleCaptureAndTranslate(isManual = true) },
            onOpenRoiEditor = { openVisualRoiEditor() },
            onOpenQuickSearch = { openQuickSearchPopup() },
            onAutoFollowChanged = { enabled ->
                if (enabled) startAutoFollowLoop() else stopAutoFollowLoop()
            },
            onCardExplicitlyClosed = {
                stopAutoFollowLoop()
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_DB -> {
                pipeline.reloadDatabase()
                return START_NOT_STICKY
            }
            ACTION_OPEN_ROI -> {
                openVisualRoiEditor()
                return START_NOT_STICKY
            }
        }

        val notification = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            setupMediaProjection(resultCode, resultData)
            overlayManager.showFloatingBall()
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun createDrainingImageReader(width: Int, height: Int): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            val waiter = pendingFrame.getAndSet(null)
            if (waiter != null && waiter.isActive) {
                val bmp = imageToBitmap(img)
                img.close()
                waiter.complete(bmp)
            } else {
                // 平时立刻排空丢弃，0 内存拷贝，彻底消灭旧帧缓存积压！
                img.close()
            }
        }, frameHandler)
        return reader
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val imgWidth = image.width
            val imgHeight = image.height
            val rowPadding = rowStride - pixelStride * imgWidth

            val raw = Bitmap.createBitmap(
                imgWidth + rowPadding / pixelStride,
                imgHeight,
                Bitmap.Config.ARGB_8888
            )
            raw.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(raw, 0, 0, imgWidth, imgHeight)
            if (cropped !== raw) raw.recycle()
            cropped
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 抓取绝对新鲜的当前实时帧（通过隐藏/恢复悬浮层或等待新帧触发 SurfaceFlinger 刷新）
     */
    private suspend fun captureFreshBitmap(hideOverlayBriefly: Boolean): Bitmap? {
        val waiter = CompletableDeferred<Bitmap?>()
        pendingFrame.set(waiter)
        if (hideOverlayBriefly) {
            overlayManager.setOverlayVisible(false)
        }
        val bmp = withTimeoutOrNull(400L) { waiter.await() }
        pendingFrame.compareAndSet(waiter, null)
        if (hideOverlayBriefly) {
            overlayManager.setOverlayVisible(true)
        }
        return bmp
    }

    private fun startAutoFollowLoop() {
        if (!overlayManager.isAutoFollowOn()) return
        if (autoFollowJob?.isActive == true) return
        overlayManager.setPokeballActiveState(true)

        autoFollowJob = serviceScope.launch {
            var pendingHash = 0L
            while (isActive && overlayManager.isAutoFollowOn()) {
                delay(900L)
                if (isBusy.get() || roiEditor != null || quickSearch != null) continue

                ensureDisplayMatchesScreenSize()
                val frame = captureFreshBitmap(hideOverlayBriefly = false) ?: continue
                val roiBmp = cropTargetRegion(frame)
                val currHash = RoiCropper.computeAverageHash(roiBmp)
                val changedFromLast = lastRecognizedHash == 0L ||
                    RoiCropper.hammingDistance(lastRecognizedHash, currHash) >= 8

                if (changedFromLast) {
                    if (pendingHash != 0L && RoiCropper.hammingDistance(pendingHash, currHash) <= 4) {
                        pendingHash = 0L
                        processCroppedBitmap(roiBmp, currHash, isManual = false)
                    } else {
                        pendingHash = currHash
                    }
                } else {
                    pendingHash = 0L
                }

                if (roiBmp !== frame) roiBmp.recycle()
                frame.recycle()
            }
            overlayManager.setPokeballActiveState(false)
        }
    }

    private fun stopAutoFollowLoop() {
        autoFollowJob?.cancel()
        autoFollowJob = null
        overlayManager.setPokeballActiveState(false)
    }

    private fun openVisualRoiEditor() {
        stopAutoFollowLoop()
        quickSearch?.dismiss()
        overlayManager.setOverlayVisible(false)
        roiEditor?.dismiss()
        roiEditor = RoiSelectorOverlay(this) {
            roiEditor = null
            overlayManager.setOverlayVisible(true)
        }.also { it.show() }
    }

    private fun openQuickSearchPopup() {
        roiEditor?.dismiss()
        quickSearch?.dismiss()
        quickSearch = QuickSearchOverlay(
            context = this,
            scope = serviceScope,
            dbHelper = pipeline.dbHelper
        ) {
            quickSearch = null
        }.also { it.show() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ensureDisplayMatchesScreenSize()
    }

    private fun readRealScreenSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), density)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), dm.densityDpi)
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        val (w, h, d) = readRealScreenSize()
        captureWidth = w
        captureHeight = h
        captureDensity = d

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)?.apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (width > 0 && height > 0 && (width != captureWidth || height != captureHeight)) {
                        rebuildSurface(width, height, captureDensity)
                    }
                }
            }, mainHandler)
        }

        imageReader = createDrainingImageReader(captureWidth, captureHeight)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PTCGLTranslatorDisplay",
            captureWidth,
            captureHeight,
            captureDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            mainHandler
        )
    }

    private fun ensureDisplayMatchesScreenSize(): Boolean {
        val (w, h, d) = readRealScreenSize()
        if (w == captureWidth && h == captureHeight) return false
        rebuildSurface(w, h, d)
        return true
    }

    @Synchronized
    private fun rebuildSurface(newWidth: Int, newHeight: Int, newDensity: Int) {
        val vd = virtualDisplay ?: return
        captureWidth = newWidth
        captureHeight = newHeight
        captureDensity = newDensity

        val oldReader = imageReader
        val newReader = createDrainingImageReader(captureWidth, captureHeight)
        imageReader = newReader
        vd.resize(captureWidth, captureHeight, captureDensity)
        vd.surface = newReader.surface
        oldReader?.close()
    }

    private fun cropTargetRegion(fullBitmap: Bitmap): Bitmap {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val useCardZoomRoi = prefs.getBoolean(KEY_USE_ROI, true)
        return if (useCardZoomRoi) {
            val savedRoi = RoiSelectorOverlay.loadSavedRoi(
                this,
                fullBitmap.width,
                fullBitmap.height
            )
            RoiCropper.cropForCardZoom(fullBitmap, savedRoi)
        } else {
            RoiCropper.cropForCardZoom(fullBitmap, RoiConfig.FULL_SCREEN)
        }
    }

    private fun triggerSingleCaptureAndTranslate(isManual: Boolean) {
        if (!isBusy.compareAndSet(false, true)) return

        serviceScope.launch {
            try {
                val resized = ensureDisplayMatchesScreenSize()
                if (resized) delay(120L)

                val fullBitmap = captureFreshBitmap(hideOverlayBriefly = true) ?: return@launch
                val targetBitmap = cropTargetRegion(fullBitmap)
                val hash = RoiCropper.computeAverageHash(targetBitmap)
                runPipelineAndShow(targetBitmap, hash, isManual)

                if (targetBitmap !== fullBitmap) targetBitmap.recycle()
                fullBitmap.recycle()

                if (isManual && overlayManager.isAutoFollowOn()) {
                    startAutoFollowLoop()
                }
            } finally {
                isBusy.set(false)
            }
        }
    }

    private suspend fun processCroppedBitmap(croppedBitmap: Bitmap, hash: Long, isManual: Boolean) {
        if (!isBusy.compareAndSet(false, true)) return
        try {
            runPipelineAndShow(croppedBitmap, hash, isManual)
        } finally {
            isBusy.set(false)
        }
    }

    private suspend fun runPipelineAndShow(croppedBitmap: Bitmap, hash: Long, isManual: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val llmConfig = LlmConfig(
            enabled = prefs.getBoolean(KEY_LLM_ENABLED, false),
            baseUrl = prefs.getString(KEY_LLM_BASE_URL, "https://api.deepseek.com/v1") ?: "",
            apiKey = prefs.getString(KEY_LLM_API_KEY, "") ?: "",
            model = prefs.getString(KEY_LLM_MODEL, "deepseek-chat") ?: "deepseek-chat"
        )

        // 自动跟随模式严格要求处于单卡放大态，绝不在对战桌面上乱跳识别！
        val result = pipeline.processBitmap(
            bitmap = croppedBitmap,
            llmConfig = llmConfig,
            requireZoomedCard = !isManual
        ) ?: return

        lastRecognizedHash = hash

        if (!isManual && result.sourceBadge == "提示") {
            return
        }
        if (!isManual && result.title == lastRecognizedTitle && overlayManager.isCardVisible()) {
            return
        }
        lastRecognizedTitle = result.title
        overlayManager.showTranslationCard(result)
    }

    private fun buildForegroundNotification(): Notification {
        val channelId = "ptcgl_translator_channel"
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(channelId) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "PTCG 实时翻译保活服务",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("点击精灵球查卡（零旧帧延迟），放大新卡自动跟随切换")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAutoFollowLoop()
        serviceScope.cancel()
        roiEditor?.dismiss()
        quickSearch?.dismiss()
        overlayManager.destroy()
        pipeline.close()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        frameThread?.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.ptcgl.translator.ACTION_START"
        const val ACTION_STOP = "com.ptcgl.translator.ACTION_STOP"
        const val ACTION_RELOAD_DB = "com.ptcgl.translator.ACTION_RELOAD_DB"
        const val ACTION_OPEN_ROI = "com.ptcgl.translator.ACTION_OPEN_ROI"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val NOTIFICATION_ID = 20261

        const val PREFS_NAME = "ptcgl_translator_prefs"
        const val KEY_USE_ROI = "use_card_zoom_roi"
        const val KEY_LLM_ENABLED = "llm_enabled"
        const val KEY_LLM_BASE_URL = "llm_base_url"
        const val KEY_LLM_API_KEY = "llm_api_key"
        const val KEY_LLM_MODEL = "llm_model"
        const val KEY_DB_UPDATE_URL = "db_update_url"
    }
}
