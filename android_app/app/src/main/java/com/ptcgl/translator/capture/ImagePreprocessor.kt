package com.ptcgl.translator.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint

/**
 * 异画 / 全图卡（SAR / Full Art）OCR 图像增强器
 * 使用原生 ColorMatrix 去色 + 高对比度拉伸（耗时 < 8ms，零额外库体积），
 * 让花哨全图背景上的白色/描边文字更清晰，大幅提升 ML Kit 识别率。
 */
object ImagePreprocessor {

    fun enhanceForOcr(source: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // 1. 转为灰度消除炫彩全图干扰
        val grayMatrix = ColorMatrix().apply { setSaturation(0f) }

        // 2. 提升对比度（1.65x）并微调亮度偏移，拉大文字与插画背景反差
        val contrast = 1.65f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        grayMatrix.postConcat(contrastMatrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(grayMatrix)
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return out
    }
}
