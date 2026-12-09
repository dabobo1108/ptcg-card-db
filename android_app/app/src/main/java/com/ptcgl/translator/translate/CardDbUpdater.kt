package com.ptcgl.translator.translate

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 卡库一键热更新器：
 * 1. 支持从任意 HTTPS 链接（如 GitHub Releases / 自建服务器）下载新版 ptcg_cards.db
 * 2. 支持直接从手机本地文件管理器导入 .db 文件（无需重新编译 APK）
 * 3. 下载/导入后先校验 SQLite 表结构完整性，并自动保留用户历史 AI 译文缓存再原子替换
 */
class CardDbUpdater(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun downloadAndApply(url: String, dbHelper: CardDatabaseHelper): Result<DbStats> =
        withContext(Dispatchers.IO) {
            val trimmed = url.trim()
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                return@withContext Result.failure(IllegalArgumentException("请输入有效的 http/https 卡库下载地址"))
            }
            val tempFile = File(context.cacheDir, "ptcg_cards_download.db")
            try {
                val req = Request.Builder().url(trimmed).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IllegalStateException("下载失败：HTTP ${resp.code}"))
                    }
                    val body = resp.body ?: return@withContext Result.failure(IllegalStateException("空响应体"))
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                val stats = dbHelper.replaceDatabaseFromFile(tempFile)
                Result.success(stats)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                tempFile.delete()
            }
        }

    suspend fun importFromUri(uri: Uri, dbHelper: CardDatabaseHelper): Result<DbStats> =
        withContext(Dispatchers.IO) {
            val tempFile = File(context.cacheDir, "ptcg_cards_import.db")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tempFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                } ?: return@withContext Result.failure(IllegalStateException("无法读取所选文件"))
                val stats = dbHelper.replaceDatabaseFromFile(tempFile)
                Result.success(stats)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                tempFile.delete()
            }
        }
}

data class DbStats(
    val dbVersion: String,
    val totalCards: Int,
    val matchedZhCards: Int,
    val cachedTranslations: Int
)
