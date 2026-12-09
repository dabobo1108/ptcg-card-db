package com.ptcgl.translator.capture

import android.graphics.Bitmap
import com.ptcgl.translator.model.RoiConfig
import kotlin.math.max
import kotlin.math.min

/**
 * 宽高比自适应 ROI 裁剪器 v1.7（已用 1280x2772 实机放大卡截图逐像素标定）
 * - 竖屏模式（1280x2772）：PTCG Live 单卡放大视图位于屏幕上方 y=0.07~0.72（下方 0.72~0.95 为白底附加状态栏），
 *   精确框住顶部「BASIC + 卡名 + HP」到底部「系列码 + 卡号」，彻底避免旧版 y=0.18 切掉卡名的缺陷。
 * - 横屏模式（2772x1280）：按卡牌真实纵横比动态居中框选。
 */
object RoiCropper {

    fun computeAdaptiveCardRoi(width: Int, height: Int): RoiConfig {
        return if (width > height) {
            val cardTop = 0.04f
            val cardBottom = 0.96f
            val expectedWidthPx = height * (cardBottom - cardTop) * 0.86f
            val halfWidthRatio = ((expectedWidthPx / width.toFloat()) / 2f).coerceIn(0.18f, 0.34f)
            RoiConfig(
                leftRatio = (0.5f - halfWidthRatio).coerceAtLeast(0.05f),
                topRatio = cardTop,
                rightRatio = (0.5f + halfWidthRatio).coerceAtMost(0.95f),
                bottomRatio = cardBottom
            )
        } else {
            // 实机 1280x2772 竖屏精确标定：完整覆盖卡名顶部(0.07)至底部卡号(0.72)，避开底部白底状态栏
            RoiConfig(
                leftRatio = 0.04f,
                topRatio = 0.07f,
                rightRatio = 0.96f,
                bottomRatio = 0.72f
            )
        }
    }

    fun cropForCardZoom(source: Bitmap, customRoi: RoiConfig? = null): Bitmap {
        val roi = customRoi ?: computeAdaptiveCardRoi(source.width, source.height)
        val left = (source.width * roi.leftRatio).toInt().coerceIn(0, source.width - 1)
        val top = (source.height * roi.topRatio).toInt().coerceIn(0, source.height - 1)
        val right = (source.width * roi.rightRatio).toInt().coerceIn(left + 1, source.width)
        val bottom = (source.height * roi.bottomRatio).toInt().coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    fun computeAverageHash(bitmap: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        val grays = IntArray(64)
        var sum = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val p = small.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val gray = (r * 30 + g * 59 + b * 11) / 100
                grays[y * 8 + x] = gray
                sum += gray
            }
        }
        small.recycle()
        val avg = sum / 64
        var hash = 0L
        for (i in 0 until 64) {
            if (grays[i] >= avg) {
                hash = hash or (1L shl i)
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun isScreenUnchanged(prevHash: Long, currHash: Long, threshold: Int = 4): Boolean =
        prevHash != 0L && hammingDistance(prevHash, currHash) <= max(0, min(threshold, 64))
}
