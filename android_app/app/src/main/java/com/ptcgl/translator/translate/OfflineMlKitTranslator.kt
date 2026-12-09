package com.ptcgl.translator.translate

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * L2.5 免费端侧离线英文->中文神经网络翻译器（Google ML Kit Translate）
 * 无需任何 API Key：首次触发时自动静默下载 ~30MB 离线模型，后续完全断网秒译，
 * 彻底解决未配置 L3 AI Key 时新训练家卡或生僻句子只能吐出英文的问题。
 */
class OfflineMlKitTranslator(private val uiTranslator: UiDictionaryTranslator) {

    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.CHINESE)
            .build()
    )

    @Volatile
    private var modelReady = false

    fun predownloadModelAsync() {
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener { modelReady = true }
    }

    suspend fun translateOffline(englishText: String): String? {
        if (englishText.isBlank()) return null
        if (!modelReady) {
            val ok = withTimeoutOrNull(12_000L) { ensureModelDownloaded() } ?: false
            if (!ok) return null
            modelReady = true
        }
        val rawCn = withTimeoutOrNull(5_000L) { translateInternal(englishText) } ?: return null
        return uiTranslator.applyGlossaryFallback(rawCn)
    }

    private suspend fun ensureModelDownloaded(): Boolean = suspendCancellableCoroutine { cont ->
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
            .addOnFailureListener { if (cont.isActive) cont.resume(false) }
    }

    private suspend fun translateInternal(text: String): String? = suspendCancellableCoroutine { cont ->
        translator.translate(text)
            .addOnSuccessListener { out -> if (cont.isActive) cont.resume(out?.trim()) }
            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
    }

    fun close() {
        translator.close()
    }
}
