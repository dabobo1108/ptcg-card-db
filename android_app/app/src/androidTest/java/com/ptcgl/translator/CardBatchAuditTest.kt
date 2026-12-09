package com.ptcgl.translator

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ptcgl.translator.capture.RoiCropper
import com.ptcgl.translator.model.LlmConfig
import com.ptcgl.translator.model.TranslationResult
import com.ptcgl.translator.overlay.CardTextHighlighter
import com.ptcgl.translator.translate.TranslationPipeline
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * 轨道 B：全卡面真机批量 OCR + 翻译 + 悬浮窗效果质检
 * 从 androidTest/assets/batch_cards/ 读取 GitHub Actions 预置的官方英文卡图（不受 App 重装清理影响），
 * 逐张跑完真实 ML Kit OCR 与纯中文翻译管线，输出 CSV 报表与渲染对比图。
 */
@RunWith(AndroidJUnit4::class)
class CardBatchAuditTest {

    private val tag = "PTCGL_BATCH_AUDIT"
    private val disabledLlm = LlmConfig(enabled = false, baseUrl = "", apiKey = "", model = "")
    private val allowedEnTokens = Regex("""\b(ex|EX|HP|VSTAR|VMAX|GX|ACE|SPEC|V)\b""")
    private val longEnWord = Regex("""[A-Za-z]{4,}""")

    private fun hasUntranslatedEnglish(text: String): Boolean {
        val cleaned = allowedEnTokens.replace(text, "")
        return longEnWord.containsMatchIn(cleaned)
    }

    private fun csvEscape(raw: String): String {
        val clean = raw.replace("\r", " ").replace("\n", " | ").replace("\"", "\"\"")
        return "\"$clean\""
    }

    private fun renderPreviewComposite(
        croppedCard: Bitmap,
        result: TranslationResult?,
        outFile: File
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetCtx = instrumentation.targetContext
        var cardPanelBmp: Bitmap? = null

        instrumentation.runOnMainSync {
            val view = LayoutInflater.from(targetCtx).inflate(R.layout.layout_translation_card, null)
            view.findViewById<TextView>(R.id.tv_card_title)?.text = result?.title ?: "未识别"
            view.findViewById<TextView>(R.id.tv_source_badge)?.text =
                if (result != null) "${result.sourceBadge} · ${result.latencyMs}ms" else "FAILED"
            view.findViewById<TextView>(R.id.tv_card_body)?.text =
                CardTextHighlighter.format(result?.body ?: "OCR 未命中任何卡牌")

            val panelWidth = 720
            val wSpec = View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST)
            view.measure(wSpec, hSpec)
            val panelHeight = view.measuredHeight.coerceAtLeast(320)
            view.layout(0, 0, panelWidth, panelHeight)

            val bmp = Bitmap.createBitmap(panelWidth, panelHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            view.draw(canvas)
            cardPanelBmp = bmp
        }

        val panel = cardPanelBmp ?: return
        val scaledCardW = 540
        val scaledCardH = (croppedCard.height * (scaledCardW.toFloat() / croppedCard.width.coerceAtLeast(1))).toInt()
        val scaledCard = Bitmap.createScaledBitmap(croppedCard, scaledCardW, scaledCardH.coerceAtLeast(1), true)

        val totalW = scaledCardW + panel.width + 48
        val totalH = maxOf(scaledCard.height, panel.height) + 48
        val combined = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val c = Canvas(combined)
        c.drawColor(Color.parseColor("#10141C"))
        c.drawBitmap(scaledCard, 16f, 24f, null)
        c.drawBitmap(panel, (scaledCardW + 32).toFloat(), 24f, null)

        FileOutputStream(outFile).use { fos ->
            combined.compress(Bitmap.CompressFormat.PNG, 90, fos)
        }
        scaledCard.recycle()
        panel.recycle()
        combined.recycle()
    }

    @Test
    fun runBatchCardAuditOnRealEmulator() = runBlocking {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val testCtx = InstrumentationRegistry.getInstrumentation().context

        val manifestText = try {
            testCtx.assets.open("batch_cards/manifest.json").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            Log.i(tag, "No batch_cards/manifest.json bundled in androidTest assets; skipping batch audit.")
            return@runBlocking
        }

        val externalRoot = targetCtx.getExternalFilesDir(null)
        val outputDir = File(externalRoot, "batch_results").apply { mkdirs() }
        val previewsDir = File(outputDir, "previews").apply { mkdirs() }
        val csvFile = File(outputDir, "card_audit_report.csv")
        val summaryFile = File(outputDir, "summary.txt")

        val pipeline = TranslationPipeline(targetCtx)
        val items = JSONArray(manifestText)

        val csvLines = mutableListOf(
            "card_id,set_id,ptcgl_code,local_id,expected_en,expected_zh,actual_title,source_badge,latency_ms,matched,pure_chinese,status,body_preview"
        )

        var total = 0
        var matchedCount = 0
        var pureCnCount = 0
        var passSamplesSaved = 0
        var failSamplesSaved = 0

        for (i in 0 until items.length()) {
            val obj = items.getJSONObject(i)
            val fileName = obj.getString("file")
            val cardId = obj.getString("card_id")
            val setId = obj.getString("set_id")
            val ptcglCode = obj.getString("ptcgl_code")
            val localId = obj.getString("local_id")
            val expectedEn = obj.optString("name_en", "")
            val expectedZh = obj.optString("name_zh", "")

            val fullBmp = try {
                testCtx.assets.open("batch_cards/$fileName").use { BitmapFactory.decodeStream(it) }
            } catch (_: Exception) {
                null
            } ?: continue

            val cropped = RoiCropper.cropForCardZoom(fullBmp)
            fullBmp.recycle()

            val result = pipeline.processBitmap(
                bitmap = cropped,
                llmConfig = disabledLlm,
                requireZoomedCard = false
            )
            total++

            val actualTitle = result?.title ?: ""
            val actualBody = result?.body ?: ""
            val badge = result?.sourceBadge ?: "NONE"
            val latency = result?.latencyMs ?: -1L

            val localIdNorm = localId.trimStart('0').ifEmpty { "0" }
            val matched = result != null && (
                (expectedZh.isNotBlank() && actualTitle.contains(expectedZh)) ||
                (actualTitle.contains(ptcglCode, ignoreCase = true) && actualTitle.contains("#$localIdNorm"))
            )
            val pureCn = result != null && !hasUntranslatedEnglish(actualBody) && actualBody.isNotBlank()

            if (matched) matchedCount++
            if (pureCn) pureCnCount++

            val status = when {
                matched && pureCn -> "PASS"
                matched && !pureCn -> "MIXED_EN"
                else -> "MISMATCH"
            }

            if (status == "PASS" && passSamplesSaved < 6) {
                renderPreviewComposite(cropped, result, File(previewsDir, "PASS_${cardId}.png"))
                passSamplesSaved++
            } else if (status != "PASS" && failSamplesSaved < 30) {
                renderPreviewComposite(cropped, result, File(previewsDir, "${status}_${cardId}.png"))
                failSamplesSaved++
            }
            cropped.recycle()

            csvLines.add(
                listOf(
                    csvEscape(cardId),
                    csvEscape(setId),
                    csvEscape(ptcglCode),
                    csvEscape(localId),
                    csvEscape(expectedEn),
                    csvEscape(expectedZh),
                    csvEscape(actualTitle),
                    csvEscape(badge),
                    latency.toString(),
                    matched.toString(),
                    pureCn.toString(),
                    status,
                    csvEscape(actualBody.take(180))
                ).joinToString(",")
            )
            Log.i(tag, "[$total/${items.length()}] $cardId ($expectedEn) => $status | $actualTitle | ${latency}ms")
        }

        csvFile.writeText(csvLines.joinToString("\n") + "\n", Charsets.UTF_8)

        val matchRate = if (total > 0) matchedCount * 100.0 / total else 0.0
        val pureRate = if (total > 0) pureCnCount * 100.0 / total else 0.0
        val summaryText = buildString {
            appendLine("=== PTCG Live Translator Android 14 Batch Audit Summary ===")
            appendLine("Total cards tested : $total")
            appendLine("Exact OCR+DB match : $matchedCount / $total (${"%.1f".format(matchRate)}%)")
            appendLine("Pure Chinese body  : $pureCnCount / $total (${"%.1f".format(pureRate)}%)")
            appendLine("Saved PASS previews: $passSamplesSaved")
            appendLine("Saved FAIL previews: $failSamplesSaved")
        }
        summaryFile.writeText(summaryText, Charsets.UTF_8)
        Log.i(tag, summaryText)

        assertTrue("Expected at least 1 card tested in batch audit", total > 0)
    }
}
