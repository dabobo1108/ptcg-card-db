package com.ptcgl.translator.translate

import android.content.Context
import com.ptcgl.translator.model.LlmConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * L3 云端大模型兜底客户端（OpenAI Chat Completions 协议兼容）
 * 支持 DeepSeek、通义千问、Gemini OpenAI 兼容端点或任意自建服务。
 * 每次请求自动注入 assets/ptcg_glossary.json 中的官方简中术语 Prompt。
 */
class LlmFallbackClient(context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val systemPrompt: String = run {
        val raw = context.assets.open("ptcg_glossary.json").bufferedReader().use { it.readText() }
        JSONObject(raw).optString(
            "llm_system_prompt",
            "你是 Pokémon TCG 官方简体中文翻译专家，请将输入的英文卡牌或界面文本精准翻译为简体中文，只输出译文。"
        )
    }

    suspend fun translate(englishText: String, config: LlmConfig): String? =
        withContext(Dispatchers.IO) {
            if (!config.enabled || config.apiKey.isBlank() || config.baseUrl.isBlank()) {
                return@withContext null
            }
            val endpoint = config.baseUrl.trimEnd('/') + "/chat/completions"
            val payload = JSONObject().apply {
                put("model", config.model.ifBlank { "deepseek-chat" })
                put("temperature", 0.1)
                put("max_tokens", 512)
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        put(JSONObject().put("role", "user").put("content", englishText))
                    }
                )
            }

            val req = Request.Builder()
                .url(endpoint)
                .addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bodyStr = resp.body?.string() ?: return@withContext null
                    val root = JSONObject(bodyStr)
                    val choices = root.optJSONArray("choices") ?: return@withContext null
                    if (choices.length() == 0) return@withContext null
                    choices.getJSONObject(0)
                        .optJSONObject("message")
                        ?.optString("content")
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
            } catch (_: Exception) {
                null
            }
        }
}
