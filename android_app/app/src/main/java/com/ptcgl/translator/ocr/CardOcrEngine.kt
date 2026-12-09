package com.ptcgl.translator.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.ptcgl.translator.model.OcrParseResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 端侧离线英文 OCR 引擎 v1.6
 * 关键修复（根治“乱跳识别场上卡牌”）：
 * 1. 按文本框像素高度（字号大小）降序排列候选卡名：当前放大查看或正在打出的卡牌字号永远最大，
 *    彻底压制背景场上小字卡牌的干扰。
 * 2. 精确判定 isZoomedCardView（单卡放大态）：根据最大标题字号占比 + 卡牌底部结构特征判断，
 *    自动跟随模式只在真正放大单卡时触发更新，绝不在对战桌面上乱跳。
 */
class CardOcrEngine {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private val setCodeAndNumRegex = Regex(
        """\b([A-Z]{2,4})(?:EN)?\s*0*(\d{1,3})\s*(?:/\s*\d{1,3})?\b"""
    )
    private val pureFractionRegex = Regex("""\b0*(\d{1,3})\s*/\s*(\d{2,3})\b""")

    private val headerNoiseTokens = setOf(
        "BASIC", "STAGE 1", "STAGE 2", "STAGE1", "STAGE2",
        "TRAINER", "ITEM", "SUPPORTER", "STADIUM", "POKEMON TOOL",
        "ENERGY", "BASIC ENERGY", "SPECIAL ENERGY", "VSTAR", "VMAX",
        "ACE SPEC", "TERA", "ANCIENT", "FUTURE", "EX", "RULE BOX",
        "ABILITY", "POKEMON", "CLOSE", "DONE", "BACK", "END", "TURN",
        "WEAKNESS", "RESISTANCE", "RETREAT", "ATTACHED TOOLS", "ATTACHED ENERGY"
    )

    suspend fun recognizeAndParse(bitmap: Bitmap): OcrParseResult {
        val visionText = recognizeRaw(bitmap)
        return parseVisionText(visionText, bitmap.height)
    }

    private suspend fun recognizeRaw(bitmap: Bitmap): Text =
        suspendCancellableCoroutine { cont ->
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { err ->
                    if (cont.isActive) cont.resumeWithException(err)
                }
        }

    private fun parseVisionText(visionText: Text, imageHeight: Int): OcrParseResult {
        val allLines = visionText.textBlocks.flatMap { it.lines }
        val orderedByTop = allLines.sortedBy { it.boundingBox?.top ?: Int.MAX_VALUE }
        val lineTexts = orderedByTop.map { it.text.trim() }.filter { it.isNotEmpty() }
        val fullText = lineTexts.joinToString("\n")
        val fullLower = fullText.lowercase()

        // 1. 提取底部系列码 + 卡号
        var detectedCode: String? = null
        var detectedNum: String? = null
        val bottomThreshold = (imageHeight * 0.55f).toInt()
        val bottomLines = orderedByTop
            .filter { (it.boundingBox?.top ?: 0) >= bottomThreshold }
            .map { it.text.uppercase() }

        for (line in bottomLines.reversed()) {
            val normalizedLine = line
                .replace("PFLEN", "PFL ")
                .replace("MEGEN", "MEG ")
                .replace("SVIEN", "SVI ")
            val match = setCodeAndNumRegex.find(normalizedLine)
            if (match != null) {
                val code = match.groupValues[1]
                if (code !in setOf("HP", "NO", "HT", "WT", "EX", "LV", "EN")) {
                    detectedCode = code
                    detectedNum = match.groupValues[2].toIntOrNull()?.toString()
                    break
                }
            }
        }

        if (detectedNum == null) {
            for (line in bottomLines.reversed()) {
                val frac = pureFractionRegex.find(line)
                if (frac != null) {
                    detectedNum = frac.groupValues[1].toIntOrNull()?.toString()
                    break
                }
            }
        }

        // 2. 按文本框高度（字号）从大到小排序提取候选卡名，确保主视觉大卡永远排第一
        val scoredCandidates = allLines
            .mapNotNull { line ->
                val boxH = line.boundingBox?.height() ?: 0
                val cleaned = cleanCandidateCardName(line.text)
                if (cleaned.length in 3..32 && boxH > 0) Triple(cleaned, boxH, line.boundingBox?.top ?: 0)
                else null
            }
            .sortedByDescending { it.second }

        val candidates = linkedSetOf<String>()
        var maxTitleHeightRatio = 0f
        for ((cleaned, boxH, _) in scoredCandidates) {
            val ratio = boxH.toFloat() / imageHeight.coerceAtLeast(1).toFloat()
            if (ratio > maxTitleHeightRatio) maxTitleHeightRatio = ratio
            candidates.add(cleaned)
            if (cleaned.length >= 5 && cleaned[0].isUpperCase() && cleaned[1].isUpperCase() && cleaned[2].isLowerCase()) {
                candidates.add(cleaned.substring(1))
            }
            if (candidates.size >= 12) break
        }

        // 3. 判定是否为“单卡放大视图”：有大字号标题（>= 2.6% 图高）且具备卡面结构标志（weakness/retreat/Illus/卡号），且无 END TURN 桌面字样
        val hasBoardNoise = fullLower.contains("end\nturn") || fullLower.contains("end turn")
        val hasCardStructure = detectedCode != null ||
            detectedNum != null ||
            fullLower.contains("weakness") ||
            fullLower.contains("retreat") ||
            fullLower.contains("illus.")
        val isZoomed = !hasBoardNoise && (maxTitleHeightRatio >= 0.026f || (detectedCode != null && detectedNum != null)) && hasCardStructure

        return OcrParseResult(
            rawText = fullText,
            candidateSetCode = detectedCode,
            candidateLocalNumber = detectedNum,
            candidateCardNames = candidates.toList(),
            lines = lineTexts,
            isZoomedCardView = isZoomed
        )
    }

    private fun cleanCandidateCardName(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("Evolves from", ignoreCase = true)) return ""
        if (s.startsWith("Put ", ignoreCase = true)) return ""
        if (s.startsWith("This ", ignoreCase = true)) return ""
        if (s.startsWith("During ", ignoreCase = true)) return ""
        if (s.startsWith("According ", ignoreCase = true)) return ""
        s = s.replace(Regex("""^\d+\s+"""), "")
        s = s.replace(Regex("""(?i)^(BASIC|STAGE\s*[12]|TRAINER|ITEM|SUPPORTER|STADIUM|TERA)\s+"""), "")
        s = s.replace(Regex("""(?i)\bHP\s*\d{2,3}\b"""), "")
        s = s.replace(Regex("""(?i)\b\d{2,3}\s*HP\b"""), "")
        s = s.replace(Regex("""(?i)([a-z])ex\s*\d{2,3}$"""), "$1 ex")
        s = s.replace(Regex("""(?i)([a-z])ex$"""), "$1 ex")
        s = s.replace(Regex("""(?i)([a-z])\d{2,3}$"""), "$1")
        s = s.replace(Regex("""\s+\d{1,3}[+\-×x]?$"""), "")
        s = s.replace(Regex("""\s+"""), " ").trim()
        if (s.uppercase() in headerNoiseTokens) return ""
        if (s.all { it.isDigit() || !it.isLetterOrDigit() }) return ""
        return s
    }

    fun close() {
        recognizer.close()
    }
}
