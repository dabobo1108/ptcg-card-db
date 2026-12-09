package com.ptcgl.translator.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.ptcgl.translator.capture.RoiCropper
import com.ptcgl.translator.capture.ScreenCaptureService
import com.ptcgl.translator.model.RoiConfig
import kotlin.math.abs

/**
 * 可视化 ROI 识别框编辑器（全屏半透明覆盖层）
 * - 支持直接覆盖在游戏卡牌放大界面上进行所见即所得校准
 * - 拖动框内移动位置，拖动四角手柄缩放尺寸
 * - 横屏与竖屏配置独立保存，互不干扰
 */
class RoiSelectorOverlay(
    private val context: Context,
    private val onFinished: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: View? = null

    fun show() {
        if (rootView != null) return

        val dm = context.resources.displayMetrics
        val isLandscape = dm.widthPixels > dm.heightPixels
        val initialRoi = loadSavedRoi(context, dm.widthPixels, dm.heightPixels)

        val container = FrameLayout(context)
        val roiView = RoiDrawView(context, initialRoi)
        container.addView(
            roiView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#DD111827"))
            setPadding(24, 16, 24, 16)
        }

        val btnSave = Button(context).apply {
            text = if (isLandscape) "保存横屏框选" else "保存竖屏框选"
            setOnClickListener {
                val r = roiView.getCurrentRoi()
                saveRoi(context, isLandscape, r)
                Toast.makeText(context, "已保存自定义识别区域", Toast.LENGTH_SHORT).show()
                dismiss()
            }
        }

        val btnReset = Button(context).apply {
            text = "恢复默认"
            setOnClickListener {
                clearSavedRoi(context, isLandscape)
                val def = RoiCropper.computeAdaptiveCardRoi(dm.widthPixels, dm.heightPixels)
                roiView.setRoi(def)
                Toast.makeText(context, "已恢复自适应默认区域", Toast.LENGTH_SHORT).show()
            }
        }

        val btnCancel = Button(context).apply {
            text = "取消"
            setOnClickListener { dismiss() }
        }

        bar.addView(btnSave)
        bar.addView(btnReset)
        bar.addView(btnCancel)

        val barParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = 36
        }
        container.addView(bar, barParams)

        val wmParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        windowManager.addView(container, wmParams)
        rootView = container
    }

    fun dismiss() {
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        onFinished()
    }

    private class RoiDrawView(context: Context, initial: RoiConfig) : View(context) {
        private var roi: RoiConfig = initial
        private val rect = RectF()

        private val shadePaint = Paint().apply {
            color = Color.parseColor("#66000000")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint().apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
        }
        private val handlePaint = Paint().apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        private val textPaint = Paint().apply {
            color = Color.WHITE
            textSize = 36f
            isAntiAlias = true
        }

        private var dragMode = MODE_NONE
        private var lastX = 0f
        private var lastY = 0f

        fun setRoi(newRoi: RoiConfig) {
            roi = newRoi
            updateRectFromRoi()
            invalidate()
        }

        fun getCurrentRoi(): RoiConfig {
            val w = width.coerceAtLeast(1).toFloat()
            val h = height.coerceAtLeast(1).toFloat()
            return RoiConfig(
                leftRatio = (rect.left / w).coerceIn(0f, 0.90f),
                topRatio = (rect.top / h).coerceIn(0f, 0.90f),
                rightRatio = (rect.right / w).coerceIn(0.10f, 1f),
                bottomRatio = (rect.bottom / h).coerceIn(0.10f, 1f)
            )
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateRectFromRoi()
        }

        private fun updateRectFromRoi() {
            if (width <= 0 || height <= 0) return
            rect.set(
                width * roi.leftRatio,
                height * roi.topRatio,
                width * roi.rightRatio,
                height * roi.bottomRatio
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            // 四周半透明遮罩，中间镂空清晰可见卡牌
            canvas.drawRect(0f, 0f, w, rect.top, shadePaint)
            canvas.drawRect(0f, rect.bottom, w, h, shadePaint)
            canvas.drawRect(0f, rect.top, rect.left, rect.bottom, shadePaint)
            canvas.drawRect(rect.right, rect.top, w, rect.bottom, shadePaint)

            canvas.drawRect(rect, borderPaint)

            val r = 20f
            canvas.drawCircle(rect.left, rect.top, r, handlePaint)
            canvas.drawCircle(rect.right, rect.top, r, handlePaint)
            canvas.drawCircle(rect.left, rect.bottom, r, handlePaint)
            canvas.drawCircle(rect.right, rect.bottom, r, handlePaint)

            val info = "拖动框内移动 · 拖四角缩放 (${rect.width().toInt()}×${rect.height().toInt()})"
            canvas.drawText(info, 36f, 84f, textPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            val hit = 56f

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragMode = when {
                        abs(x - rect.left) < hit && abs(y - rect.top) < hit -> MODE_TL
                        abs(x - rect.right) < hit && abs(y - rect.top) < hit -> MODE_TR
                        abs(x - rect.left) < hit && abs(y - rect.bottom) < hit -> MODE_BL
                        abs(x - rect.right) < hit && abs(y - rect.bottom) < hit -> MODE_BR
                        rect.contains(x, y) -> MODE_MOVE
                        else -> MODE_NONE
                    }
                    lastX = x
                    lastY = y
                    return dragMode != MODE_NONE
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = x - lastX
                    val dy = y - lastY
                    val minSize = 180f
                    val w = width.toFloat()
                    val h = height.toFloat()

                    when (dragMode) {
                        MODE_MOVE -> {
                            val clampedDx = dx.coerceIn(-rect.left, w - rect.right)
                            val clampedDy = dy.coerceIn(-rect.top, h - rect.bottom)
                            rect.offset(clampedDx, clampedDy)
                        }
                        MODE_TL -> {
                            rect.left = (rect.left + dx).coerceIn(0f, rect.right - minSize)
                            rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minSize)
                        }
                        MODE_TR -> {
                            rect.right = (rect.right + dx).coerceIn(rect.left + minSize, w)
                            rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minSize)
                        }
                        MODE_BL -> {
                            rect.left = (rect.left + dx).coerceIn(0f, rect.right - minSize)
                            rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minSize, h)
                        }
                        MODE_BR -> {
                            rect.right = (rect.right + dx).coerceIn(rect.left + minSize, w)
                            rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minSize, h)
                        }
                    }
                    lastX = x
                    lastY = y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = MODE_NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        companion object {
            private const val MODE_NONE = 0
            private const val MODE_MOVE = 1
            private const val MODE_TL = 2
            private const val MODE_TR = 3
            private const val MODE_BL = 4
            private const val MODE_BR = 5
        }
    }

    companion object {
        fun loadSavedRoi(context: Context, width: Int, height: Int): RoiConfig {
            val isLandscape = width > height
            val prefix = if (isLandscape) "roi_land_" else "roi_port_"
            val prefs = context.getSharedPreferences(ScreenCaptureService.PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains("${prefix}left")) {
                return RoiCropper.computeAdaptiveCardRoi(width, height)
            }
            return RoiConfig(
                leftRatio = prefs.getFloat("${prefix}left", 0.30f),
                topRatio = prefs.getFloat("${prefix}top", 0.05f),
                rightRatio = prefs.getFloat("${prefix}right", 0.70f),
                bottomRatio = prefs.getFloat("${prefix}bottom", 0.95f)
            )
        }

        fun saveRoi(context: Context, isLandscape: Boolean, roi: RoiConfig) {
            val prefix = if (isLandscape) "roi_land_" else "roi_port_"
            val prefs = context.getSharedPreferences(ScreenCaptureService.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putFloat("${prefix}left", roi.leftRatio)
                .putFloat("${prefix}top", roi.topRatio)
                .putFloat("${prefix}right", roi.rightRatio)
                .putFloat("${prefix}bottom", roi.bottomRatio)
                .apply()
        }

        fun clearSavedRoi(context: Context, isLandscape: Boolean) {
            val prefix = if (isLandscape) "roi_land_" else "roi_port_"
            val prefs = context.getSharedPreferences(ScreenCaptureService.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .remove("${prefix}left")
                .remove("${prefix}top")
                .remove("${prefix}right")
                .remove("${prefix}bottom")
                .apply()
        }
    }
}
