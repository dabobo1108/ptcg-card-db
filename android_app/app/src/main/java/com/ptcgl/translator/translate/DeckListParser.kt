package com.ptcgl.translator.translate

/**
 * Pokémon TCG Live 剪贴板卡组代码一键解析器
 * 支持标准导出格式，例如：
 *   Pokémon: 16
 *   4 Charmander MEW 4
 *   3 Charizard ex OBF 125
 *   Trainer: 34
 *   4 Buddy-Buddy Poffin TEF 144
 *   Energy: 10
 *   6 Basic {R} Energy SVE 2
 */
object DeckListParser {

    // 匹配 "<数量> <卡名> <系列码> <卡号>" 或 "<数量> <卡名>"
    private val cardLineWithSetRegex = Regex("""^\s*(\d{1,2})\s+(.+?)\s+([A-Z0-9]{2,6})\s+([A-Z0-9]+)\s*$""")
    private val cardLineSimpleRegex = Regex("""^\s*(\d{1,2})\s+(.+?)\s*$""")

    private val sectionHeaders = mapOf(
        "pokémon" to "【宝可梦】",
        "pokemon" to "【宝可梦】",
        "trainer" to "【训练家】",
        "energy" to "【能量】"
    )

    fun translateDeckList(rawText: String, dbHelper: CardDatabaseHelper): String {
        val lines = rawText.lines()
        val out = mutableListOf<String>()
        var totalCards = 0
        var matchedLines = 0
        var cardLines = 0

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("Total Cards:", ignoreCase = true)) continue

            // 分组标题（Pokémon: 16 / Trainer: 34 / Energy: 10）
            val lower = line.lowercase()
            val matchedHeader = sectionHeaders.entries.firstOrNull { lower.startsWith(it.key) }
            if (matchedHeader != null && line.contains(":")) {
                val countPart = line.substringAfter(":").trim()
                out.add("\n${matchedHeader.value} ($countPart)")
                continue
            }

            // 匹配带系列码与编号的卡行
            val mFull = cardLineWithSetRegex.matchEntire(line)
            if (mFull != null) {
                cardLines++
                val qty = mFull.groupValues[1].toIntOrNull() ?: 1
                val nameEn = mFull.groupValues[2].replace(Regex("""\{[A-Z]\}"""), "").replace(Regex("""\s+"""), " ").trim()
                val setCode = mFull.groupValues[3]
                val localNum = mFull.groupValues[4]
                totalCards += qty

                val card = dbHelper.findByCodeAndNumber(setCode, localNum)
                    ?: dbHelper.findByExactName(nameEn, localNum)
                    ?: dbHelper.findByExactName(nameEn, null)
                    ?: dbHelper.findByFuzzyName(nameEn)

                if (card != null && !card.nameZh.isNullOrBlank()) {
                    matchedLines++
                    out.add("${qty}× ${card.nameZh}  [$nameEn · $setCode $localNum]")
                } else {
                    out.add("${qty}× $nameEn  ($setCode $localNum) [未收录]")
                }
                continue
            }

            // 兼容无系列码的简写卡行
            val mSimple = cardLineSimpleRegex.matchEntire(line)
            if (mSimple != null) {
                cardLines++
                val qty = mSimple.groupValues[1].toIntOrNull() ?: 1
                val nameEn = mSimple.groupValues[2].trim()
                totalCards += qty
                val card = dbHelper.findByExactName(nameEn, null) ?: dbHelper.findByFuzzyName(nameEn)
                if (card != null && !card.nameZh.isNullOrBlank()) {
                    matchedLines++
                    out.add("${qty}× ${card.nameZh}  [$nameEn]")
                } else {
                    out.add("${qty}× $nameEn  [未收录]")
                }
            }
        }

        if (cardLines == 0) {
            return "未在剪贴板检测到有效的 PTCG Live 卡组代码。\n请在游戏 Deck Editor 点击 Export Deck 后再试。"
        }

        val summary = "共解析 $totalCards 张卡（本地官中命中 $matchedLines/$cardLines 种）"
        return (listOf(summary) + out).joinToString("\n").trim()
    }
}
