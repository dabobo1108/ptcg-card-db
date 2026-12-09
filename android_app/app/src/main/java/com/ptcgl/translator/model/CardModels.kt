package com.ptcgl.translator.model

data class CardRecord(
    val cardId: String,
    val setId: String,
    val ptcglCode: String,
    val localId: String,
    val localIdNorm: String,
    val nameEn: String,
    val nameZh: String?,
    val category: String,
    val hp: Int?,
    val types: String,
    val abilitiesEn: String,
    val attacksEn: String,
    val effectEn: String,
    val abilitiesZh: String?,
    val attacksZh: String?,
    val effectZh: String?,
    val zhSource: String
) {
    fun hasChineseText(): Boolean =
        !nameZh.isNullOrBlank() &&
            (!abilitiesZh.isNullOrBlank() || !attacksZh.isNullOrBlank() || !effectZh.isNullOrBlank())

    fun buildChineseBody(): String {
        val parts = mutableListOf<String>()
        val header = buildString {
            append(nameZh ?: nameEn)
            if (hp != null && hp > 0) append("  HP $hp")
            if (types.isNotBlank()) append(" [$types]")
        }
        parts.add(header)
        if (!abilitiesZh.isNullOrBlank()) parts.add(abilitiesZh)
        if (!attacksZh.isNullOrBlank()) parts.add(attacksZh)
        if (!effectZh.isNullOrBlank()) parts.add(effectZh)
        return parts.joinToString("\n\n")
    }
}

data class OcrParseResult(
    val rawText: String,
    val candidateSetCode: String?,
    val candidateLocalNumber: String?,
    val candidateCardNames: List<String>,
    val lines: List<String>,
    val isZoomedCardView: Boolean = false
) {
    val primaryCardName: String? get() = candidateCardNames.firstOrNull()
}

data class TranslationResult(
    val title: String,
    val body: String,
    val sourceBadge: String,
    val latencyMs: Long
)

data class RoiConfig(
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float
) {
    companion object {
        val FULL_SCREEN = RoiConfig(0.0f, 0.0f, 1.0f, 1.0f)
    }
}

data class LlmConfig(
    val enabled: Boolean,
    val baseUrl: String,
    val apiKey: String,
    val model: String
)
