package com.ptcgl.translator.translate

import android.content.Context
import android.graphics.Bitmap
import com.ptcgl.translator.capture.ImagePreprocessor
import com.ptcgl.translator.model.CardRecord
import com.ptcgl.translator.model.LlmConfig
import com.ptcgl.translator.model.OcrParseResult
import com.ptcgl.translator.model.TranslationResult
import com.ptcgl.translator.ocr.CardOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 四级纯中文翻译管道 v1.6：
 * - 严格消除中英混杂：哪怕命中 L1 卡库，只要正文中仍残留英文长词（如 dex_rule_partial），
 *   自动通过「缓存 -> L3 AI（若开启）-> L2.5 免费端侧 ML Kit 离线翻译」逐行补全为纯简体中文并持久化缓存！
 * - 单卡聚焦锁定：优先展示字号最大的主视觉卡牌，彻底杜绝场上小卡干扰跳跃。
 */
class TranslationPipeline(context: Context) {

    private val ocrEngine = CardOcrEngine()
    val dbHelper = CardDatabaseHelper(context)
    private val uiTranslator = UiDictionaryTranslator(context)
    private val offlineTranslator = OfflineMlKitTranslator(uiTranslator)
    private val llmClient = LlmFallbackClient(context)

    private val allowedEnTokens = Regex("""\b(ex|EX|HP|VSTAR|VMAX|GX|ACE|SPEC|V)\b""")
    private val untranslatedEnRegex = Regex("""[A-Za-z]{4,}""")

    init {
        offlineTranslator.predownloadModelAsync()
    }

    fun reloadDatabase() {
        dbHelper.reloadDatabase()
    }

    suspend fun processBitmap(
        bitmap: Bitmap,
        llmConfig: LlmConfig,
        requireZoomedCard: Boolean = false
    ): TranslationResult? {
        val t0 = System.currentTimeMillis()
        var parsed = ocrEngine.recognizeAndParse(bitmap)

        // 自动跟随模式下：若当前不是单卡放大视图，直接静默跳过，绝不在对战桌面上乱跳！
        if (requireZoomedCard && !parsed.isZoomedCardView) {
            return null
        }

        var matchedCard = withContext(Dispatchers.IO) { lookupDominantCard(parsed) }
        var enhancedUsed = false

        // 异画全图卡双通道增强复检
        if (matchedCard == null) {
            val enhancedBmp = withContext(Dispatchers.Default) {
                ImagePreprocessor.enhanceForOcr(bitmap)
            }
            try {
                val parsed2 = ocrEngine.recognizeAndParse(enhancedBmp)
                if (requireZoomedCard && !parsed2.isZoomedCardView) {
                    return null
                }
                val matched2 = withContext(Dispatchers.IO) { lookupDominantCard(parsed2) }
                if (matched2 != null) {
                    parsed = parsed2
                    matchedCard = matched2
                    enhancedUsed = true
                } else if (parsed.rawText.isBlank() && parsed2.rawText.isNotBlank()) {
                    parsed = parsed2
                }
            } finally {
                enhancedBmp.recycle()
            }
        }

        if (parsed.rawText.isBlank()) {
            return if (requireZoomedCard) null else TranslationResult(
                title = "未识别到英文文本",
                body = "请放大卡牌后点击精灵球识别，或长按精灵球校准识别框。",
                sourceBadge = "提示",
                latencyMs = System.currentTimeMillis() - t0
            )
        }

        return resolveParsedText(parsed, matchedCard, enhancedUsed, llmConfig, t0)
    }

    private suspend fun resolveParsedText(
        parsed: OcrParseResult,
        matchedCard: CardRecord?,
        enhancedUsed: Boolean,
        llmConfig: LlmConfig,
        startMs: Long
    ): TranslationResult = withContext(Dispatchers.IO) {
        if (matchedCard != null && matchedCard.hasChineseText()) {
            val rawBody = matchedCard.buildChineseBody()
            val cleanBody = if (containsUntranslatedEnglish(rawBody)) {
                polishMixedLinesToPureChinese(rawBody, llmConfig)
            } else {
                rawBody
            }
            val badge = when {
                enhancedUsed -> "L1 本地卡库·异画增强"
                matchedCard.zhSource == "dex_rule_partial" -> "L1 卡库+离线补全"
                else -> "L1 本地卡库"
            }
            return@withContext TranslationResult(
                title = "${matchedCard.nameZh} (${matchedCard.ptcglCode} #${matchedCard.localId})",
                body = cleanBody,
                sourceBadge = badge,
                latencyMs = System.currentTimeMillis() - startMs
            )
        }

        val uiResult = uiTranslator.tryTranslateUi(parsed.lines)
        if (uiResult != null) {
            return@withContext TranslationResult(
                title = "界面提示",
                body = uiResult,
                sourceBadge = "L2 界面词典",
                latencyMs = System.currentTimeMillis() - startMs
            )
        }

        val cacheKeyText = matchedCard?.let {
            buildString {
                append(it.nameEn)
                if (it.abilitiesEn.isNotBlank()) append("\n").append(it.abilitiesEn)
                if (it.attacksEn.isNotBlank()) append("\n").append(it.attacksEn)
                if (it.effectEn.isNotBlank()) append("\n").append(it.effectEn)
            }
        } ?: parsed.rawText

        val cached = dbHelper.getCachedTranslation(cacheKeyText)
        if (!cached.isNullOrBlank()) {
            return@withContext TranslationResult(
                title = matchedCard?.nameZh ?: matchedCard?.nameEn ?: parsed.primaryCardName ?: "译文结果",
                body = cached,
                sourceBadge = "本地缓存",
                latencyMs = System.currentTimeMillis() - startMs
            )
        }

        val aiTranslated = llmClient.translate(cacheKeyText, llmConfig)
        if (!aiTranslated.isNullOrBlank()) {
            dbHelper.putCachedTranslation(cacheKeyText, aiTranslated, llmConfig.model)
            return@withContext TranslationResult(
                title = matchedCard?.nameZh ?: matchedCard?.nameEn ?: parsed.primaryCardName ?: "AI 翻译",
                body = aiTranslated,
                sourceBadge = "L3 AI 翻译",
                latencyMs = System.currentTimeMillis() - startMs
            )
        }

        val offlineCn = offlineTranslator.translateOffline(cacheKeyText)
        if (!offlineCn.isNullOrBlank()) {
            dbHelper.putCachedTranslation(cacheKeyText, offlineCn, "mlkit_offline")
            return@withContext TranslationResult(
                title = matchedCard?.nameZh ?: matchedCard?.nameEn ?: parsed.primaryCardName ?: "离线翻译",
                body = offlineCn,
                sourceBadge = "L2.5 离线神经网络",
                latencyMs = System.currentTimeMillis() - startMs
            )
        }

        val glossaryText = uiTranslator.applyGlossaryFallback(cacheKeyText)
        TranslationResult(
            title = matchedCard?.nameZh ?: matchedCard?.nameEn ?: parsed.primaryCardName ?: "离线术语辅助",
            body = glossaryText,
            sourceBadge = "离线词表兜底",
            latencyMs = System.currentTimeMillis() - startMs
        )
    }

    private fun containsUntranslatedEnglish(text: String): Boolean {
        val stripped = allowedEnTokens.replace(text, "")
        return untranslatedEnRegex.containsMatchIn(stripped)
    }

    /**
     * 对仍含英文残留的卡面正文执行二次全中文化并缓存，彻底消灭中英混杂
     */
    private suspend fun polishMixedLinesToPureChinese(rawBody: String, llmConfig: LlmConfig): String {
        val cached = dbHelper.getCachedTranslation("polish::$rawBody")
        if (!cached.isNullOrBlank()) return cached

        val lines = rawBody.lines()
        val out = mutableListOf<String>()
        for (line in lines) {
            if (!containsUntranslatedEnglish(line)) {
                out.add(line)
            } else {
                val translated = llmClient.translate(line, llmConfig)
                    ?: offlineTranslator.translateOffline(line)
                    ?: uiTranslator.applyGlossaryFallback(line)
                out.add(translated)
            }
        }
        val finalResult = out.joinToString("\n")
        if (!containsUntranslatedEnglish(finalResult)) {
            dbHelper.putCachedTranslation("polish::$rawBody", finalResult, "polished_cn")
        }
        return finalResult
    }

    /**
     * 单卡主视觉聚焦检索：只锁定当前画面字号最大、最核心的那一张卡
     */
    private fun lookupDominantCard(parsed: OcrParseResult): CardRecord? {
        val fullLower = parsed.rawText.lowercase()

        // 1. 精确卡号直查（增加卡名一致性校验，防止全图卡漏读百位如 MEG 163->063 错配成噗噗猪）
        if (!parsed.candidateSetCode.isNullOrBlank() && !parsed.candidateLocalNumber.isNullOrBlank()) {
            val byCode = dbHelper.findByCodeAndNumber(parsed.candidateSetCode, parsed.candidateLocalNumber)
            if (byCode != null) {
                val enNorm = FuzzyMatcher.normalizeName(byCode.nameEn)
                val tokens = enNorm.split(" ").filter { it.length >= 4 && it != "mega" }
                val nameConsistent = parsed.candidateCardNames.isEmpty() ||
                    tokens.any { fullLower.contains(it) } ||
                    parsed.candidateCardNames.any { FuzzyMatcher.similarity(it, byCode.nameEn) >= 0.45 }
                if (nameConsistent) return byCode
            }
        }

        // 2. 构建修饰词优先候选列表（若画面含 Mega / ex / N's / Lillie's / Iono's / Hop's，优先匹配带修饰词版本）
        val expandedCandidates = linkedSetOf<String>()
        val hasMega = fullLower.contains("mega ")
        val hasEx = Regex("""\bex\b""").containsMatchIn(fullLower)
        val ownerPrefixes = listOf("N's ", "Lillie's ", "Iono's ", "Hop's ", "Team Rocket's ", "Marnie's ")
            .filter { fullLower.contains(it.lowercase()) }

        for (name in parsed.candidateCardNames) {
            val low = name.lowercase()
            if (hasMega && !low.startsWith("mega ")) {
                if (hasEx && !low.endsWith(" ex")) expandedCandidates.add("Mega $name ex")
                expandedCandidates.add("Mega $name")
            }
            for (op in ownerPrefixes) {
                if (!low.startsWith(op.lowercase())) {
                    if (hasEx && !low.endsWith(" ex")) expandedCandidates.add("$op$name ex")
                    expandedCandidates.add("$op$name")
                }
            }
            if (hasEx && !low.endsWith(" ex")) {
                expandedCandidates.add("$name ex")
            }
            expandedCandidates.add(name)
        }

        // 3. 按字号与修饰词优先级遍历候选卡名 + 招式上下文精准消歧
        for (name in expandedCandidates) {
            val exact = dbHelper.findBestPrintByNameAndContext(name, fullLower, parsed.candidateLocalNumber)
            if (exact != null) return exact
        }
        for (name in expandedCandidates) {
            val fuzzy = dbHelper.findByFuzzyName(name, minScore = 0.80)
            if (fuzzy != null) return fuzzy
        }

        // 3. 卡名被完全遮挡时，用招式短语反查
        for (line in parsed.lines) {
            val clean = line.replace(Regex("""^\d+\s+"""), "").replace(Regex("""\s+\d+$"""), "").trim()
            if (clean.length in 7..28 && clean.contains(" ")) {
                dbHelper.findByAttackPhrase(clean)?.let { return it }
            }
        }
        return null
    }

    fun close() {
        ocrEngine.close()
        offlineTranslator.close()
        dbHelper.close()
    }
}
