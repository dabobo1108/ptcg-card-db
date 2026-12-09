package com.ptcgl.translator.translate

import android.content.Context
import org.json.JSONObject

/**
 * L2 界面 UI 固定词典翻译器（0 延迟、纯离线）
 * 负责将常见按钮、回合提示、选择提示直接替换为官方中文
 */
class UiDictionaryTranslator(context: Context) {

    private val exactPhrases = mutableMapOf<String, String>()
    private val regexRules = mutableListOf<Pair<Regex, String>>()
    private val termReplacements = mutableListOf<Pair<String, String>>()

    init {
        loadUiDictionary(context)
        loadGlossaryTerms(context)
    }

    private fun loadUiDictionary(context: Context) {
        val raw = context.assets.open("ui_dictionary.json").bufferedReader().use { it.readText() }
        val json = JSONObject(raw)
        val exactObj = json.optJSONObject("exact_phrases")
        if (exactObj != null) {
            val keys = exactObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                exactPhrases[k.trim().lowercase()] = exactObj.getString(k)
            }
        }
        val patterns = json.optJSONArray("regex_patterns")
        if (patterns != null) {
            for (i in 0 until patterns.length()) {
                val item = patterns.getJSONObject(i)
                regexRules.add(Regex(item.getString("pattern")) to item.getString("replacement"))
            }
        }
    }

    private fun loadGlossaryTerms(context: Context) {
        val raw = context.assets.open("ptcg_glossary.json").bufferedReader().use { it.readText() }
        val json = JSONObject(raw)
        val terms = json.optJSONObject("en_to_cn_terms") ?: return
        val list = mutableListOf<Pair<String, String>>()
        val keys = terms.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            list.add(k to terms.getString(k))
        }
        // 长词优先匹配
        list.sortByDescending { it.first.length }
        termReplacements.addAll(list)
    }

    /**
     * 尝试按 UI 词典整行或正则翻译；仅当命中率较高时返回结果，否则交给 L3 AI
     */
    fun tryTranslateUi(lines: List<String>): String? {
        if (lines.isEmpty() || lines.size > 12) return null
        val translatedLines = mutableListOf<String>()
        var hitCount = 0

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val exact = exactPhrases[trimmed.lowercase()]
            if (exact != null) {
                translatedLines.add("$trimmed → $exact")
                hitCount++
                continue
            }
            var matchedRegex: String? = null
            for ((regex, replacement) in regexRules) {
                if (regex.containsMatchIn(trimmed)) {
                    matchedRegex = regex.replace(trimmed, replacement)
                    break
                }
            }
            if (matchedRegex != null) {
                translatedLines.add(matchedRegex)
                hitCount++
            }
        }

        // 至少命中 1 条且覆盖一半以上非空行时，视为 UI 界面提示
        val ratio = hitCount.toDouble() / lines.count { it.isNotBlank() }.coerceAtLeast(1)
        return if (hitCount > 0 && ratio >= 0.5) {
            translatedLines.joinToString("\n")
        } else {
            null
        }
    }

    /**
     * 当 L3 不可用时的纯离线术语降级替换，帮助玩家至少看懂关键词
     */
    fun applyGlossaryFallback(rawText: String): String {
        var out = rawText
        for ((en, cn) in termReplacements) {
            out = out.replace(Regex("""(?i)\b${Regex.escape(en)}\b"""), cn)
        }
        return out
    }
}
