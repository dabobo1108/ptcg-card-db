package com.ptcgl.translator.translate

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.ptcgl.translator.model.CardRecord
import java.io.File
import java.security.MessageDigest

class CardDatabaseHelper(private val context: Context) {

    private val dbFile: File
        get() = context.getDatabasePath(DB_NAME)

    private var db: SQLiteDatabase? = null

    @Synchronized
    fun getDatabase(): SQLiteDatabase {
        db?.let { if (it.isOpen) return it }
        ensureDatabaseUpToDate()
        val opened = SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE
        )
        db = opened
        return opened
    }

    @Synchronized
    fun reloadDatabase() {
        db?.close()
        db = null
        getDatabase()
    }

    @Synchronized
    fun getDbStats(): DbStats {
        val database = getDatabase()
        val ver = database.rawQuery("SELECT value FROM db_meta WHERE key = 'db_version' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0) else "?" }
        val total = database.rawQuery("SELECT COUNT(*) FROM cards", null)
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val zhCount = database.rawQuery("SELECT COUNT(*) FROM cards WHERE name_zh IS NOT NULL", null)
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val cacheCount = database.rawQuery("SELECT COUNT(*) FROM translation_cache", null)
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return DbStats(ver, total, zhCount, cacheCount)
    }

    @Synchronized
    fun replaceDatabaseFromFile(newDbFile: File): DbStats {
        var validCount = 0
        SQLiteDatabase.openDatabase(newDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { testDb ->
            testDb.rawQuery("SELECT COUNT(*) FROM cards", null).use { c ->
                if (c.moveToFirst()) validCount = c.getInt(0)
            }
        }
        require(validCount > 0) { "无效的卡库文件：cards 表为空或格式不匹配" }

        val existingCache = readExistingCache(dbFile)
        db?.close()
        db = null
        dbFile.parentFile?.mkdirs()
        newDbFile.copyTo(dbFile, overwrite = true)

        if (existingCache.isNotEmpty()) {
            restoreCache(dbFile, existingCache)
        }
        return getDbStats()
    }

    fun searchByChineseOrEnglish(query: String, limit: Int = 20): List<CardRecord> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val normEn = FuzzyMatcher.normalizeName(q)
        val database = getDatabase()
        val seenNames = mutableSetOf<String>()
        val results = mutableListOf<CardRecord>()
        val cursor = database.rawQuery(
            """
            SELECT $CARD_COLUMNS FROM cards
            WHERE name_zh LIKE ? OR name_en_norm LIKE ?
            ORDER BY (name_zh IS NOT NULL) DESC, LENGTH(name_en) ASC
            LIMIT 80
            """.trimIndent(),
            arrayOf("%$q%", "%${normEn.ifEmpty { q }}%")
        )
        cursor.use {
            while (it.moveToNext() && results.size < limit) {
                val card = it.toCardRecord()
                if (seenNames.add(card.nameEn.lowercase())) {
                    results.add(card)
                }
            }
        }
        return results
    }

    /**
     * 按英文卡名 + 画面中识别出的招式/特性文本联合消歧：
     * 例如画面同时出现 "Reshiram" + "Burning Flare"，从 10 张莱希拉姆中精准锁定 me02-017 (PFL #017)！
     */
    fun findBestPrintByNameAndContext(cardName: String, fullOcrLower: String, optionalNum: String? = null): CardRecord? {
        val norm = FuzzyMatcher.normalizeName(cardName)
        if (norm.length < 3) return null
        val database = getDatabase()
        val candidates = mutableListOf<CardRecord>()
        val cursor = database.rawQuery(
            "SELECT $CARD_COLUMNS FROM cards WHERE name_en_norm = ? ORDER BY (name_zh IS NOT NULL) DESC LIMIT 20",
            arrayOf(norm)
        )
        cursor.use {
            while (it.moveToNext()) candidates.add(it.toCardRecord())
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()

        // 给每张同名不同印本打分：编号匹配 +5，招式/特性名出现在当前 OCR 画面中 +3
        return candidates.maxByOrNull { c ->
            var score = 0
            if (!optionalNum.isNullOrBlank() && c.localIdNorm == optionalNum) score += 5
            if (c.hasChineseText()) score += 2
            val attackTokens = Regex("""\]\s+([A-Za-z][A-Za-z\s'-]{3,})""")
                .findAll(c.attacksEn)
                .map { it.groupValues[1].trim().lowercase() }
                .toList()
            for (atk in attackTokens) {
                val cleanAtk = atk.substringBefore("(").trim()
                if (cleanAtk.length >= 4 && fullOcrLower.contains(cleanAtk)) {
                    score += 4
                }
            }
            score
        }
    }

    /**
     * 当卡名被遮挡或 OCR 严重误识时，直接用画面中的招式名反查卡牌（如 "Corkscrew Punch" -> Makuhita MEG #072）
     */
    fun findByAttackPhrase(phrase: String): CardRecord? {
        val clean = phrase.trim()
        if (clean.length < 6) return null
        val database = getDatabase()
        val cursor = database.rawQuery(
            """
            SELECT $CARD_COLUMNS FROM cards
            WHERE attacks_en LIKE ? OR abilities_en LIKE ?
            ORDER BY (name_zh IS NOT NULL) DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf("%$clean%", "%$clean%")
        )
        return cursor.use { if (it.moveToFirst()) it.toCardRecord() else null }
    }

    private fun readExistingCache(file: File): List<Array<Any>> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        val list = mutableListOf<Array<Any>>()
        runCatching {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { oldDb ->
                oldDb.rawQuery(
                    "SELECT source_hash, source_text, translated_text, provider, created_at FROM translation_cache",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        list.add(
                            arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))
                        )
                    }
                }
            }
        }
        return list
    }

    private fun restoreCache(file: File, rows: List<Array<Any>>) {
        runCatching {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { newDb ->
                for (row in rows) {
                    newDb.execSQL(
                        "INSERT OR IGNORE INTO translation_cache (source_hash, source_text, translated_text, provider, created_at) VALUES (?, ?, ?, ?, ?)",
                        row
                    )
                }
            }
        }
    }

    private fun ensureDatabaseUpToDate() {
        val target = dbFile
        var needsCopy = !target.exists() || target.length() == 0L

        if (!needsCopy) {
            try {
                SQLiteDatabase.openDatabase(target.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { oldDb ->
                    val ver = oldDb.rawQuery(
                        "SELECT value FROM db_meta WHERE key = 'db_version' LIMIT 1",
                        null
                    ).use { c -> if (c.moveToFirst()) c.getString(0).toIntOrNull() ?: 0 else 0 }
                    if (ver < EXPECTED_DB_VERSION_INT) {
                        needsCopy = true
                    }
                }
            } catch (_: Exception) {
                needsCopy = true
            }
        }

        if (needsCopy) {
            val existingCache = readExistingCache(target)
            target.parentFile?.mkdirs()
            if (target.exists()) target.delete()
            context.assets.open(DB_NAME).use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (existingCache.isNotEmpty()) {
                restoreCache(target, existingCache)
            }
        }
    }

    fun findByCodeAndNumber(ptcglCode: String, localNum: String): CardRecord? {
        val database = getDatabase()
        val cursor = database.rawQuery(
            """
            SELECT $CARD_COLUMNS FROM cards
            WHERE ptcgl_code = ? AND local_id_norm = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(ptcglCode.uppercase(), localNum.trimStart('0').ifEmpty { "0" })
        )
        return cursor.use { if (it.moveToFirst()) it.toCardRecord() else null }
    }

    fun findByExactName(cardName: String, optionalNum: String? = null): CardRecord? {
        val norm = FuzzyMatcher.normalizeName(cardName)
        if (norm.isEmpty()) return null
        val database = getDatabase()
        val sql = if (!optionalNum.isNullOrBlank()) {
            "SELECT $CARD_COLUMNS FROM cards WHERE name_en_norm = ? AND local_id_norm = ? ORDER BY (name_zh IS NOT NULL) DESC LIMIT 1"
        } else {
            "SELECT $CARD_COLUMNS FROM cards WHERE name_en_norm = ? ORDER BY (name_zh IS NOT NULL) DESC LIMIT 1"
        }
        val args = if (!optionalNum.isNullOrBlank()) arrayOf(norm, optionalNum) else arrayOf(norm)
        val cursor = database.rawQuery(sql, args)
        return cursor.use { if (it.moveToFirst()) it.toCardRecord() else null }
    }

    fun findByFuzzyName(cardName: String, minScore: Double = 0.78): CardRecord? {
        val norm = FuzzyMatcher.normalizeName(cardName)
        val tokens = norm.split(" ").filter { it.length >= 4 && it !in setOf("the", "and", "for", "from", "this") }
        val anchorToken = tokens.maxByOrNull { it.length } ?: return null
        val database = getDatabase()
        val candidates = mutableListOf<CardRecord>()
        val cursor = database.rawQuery(
            """
            SELECT $CARD_COLUMNS FROM cards
            WHERE name_en_norm LIKE ?
            ORDER BY (name_zh IS NOT NULL) DESC
            LIMIT 60
            """.trimIndent(),
            arrayOf("%$anchorToken%")
        )
        cursor.use {
            while (it.moveToNext()) {
                candidates.add(it.toCardRecord())
            }
        }
        var best: CardRecord? = null
        var bestScore = minScore
        for (c in candidates) {
            val score = FuzzyMatcher.similarity(cardName, c.nameEn)
            if (score > bestScore || (score == bestScore && c.hasChineseText() && best?.hasChineseText() != true)) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    fun getCachedTranslation(sourceText: String): String? {
        val hash = sha256(sourceText)
        val cursor = getDatabase().rawQuery(
            "SELECT translated_text FROM translation_cache WHERE source_hash = ? LIMIT 1",
            arrayOf(hash)
        )
        return cursor.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    fun putCachedTranslation(sourceText: String, translatedText: String, provider: String) {
        val hash = sha256(sourceText)
        getDatabase().execSQL(
            """
            INSERT OR REPLACE INTO translation_cache
            (source_hash, source_text, translated_text, provider, created_at)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf(hash, sourceText, translatedText, provider, System.currentTimeMillis() / 1000L)
        )
    }

    private fun sha256(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun Cursor.toCardRecord(): CardRecord = CardRecord(
        cardId = getString(0),
        setId = getString(1),
        ptcglCode = getString(2),
        localId = getString(3),
        localIdNorm = getString(4),
        nameEn = getString(5),
        nameZh = getString(6),
        category = getString(7) ?: "",
        hp = if (isNull(8)) null else getInt(8),
        types = getString(9) ?: "",
        abilitiesEn = getString(10) ?: "",
        attacksEn = getString(11) ?: "",
        effectEn = getString(12) ?: "",
        abilitiesZh = getString(13),
        attacksZh = getString(14),
        effectZh = getString(15),
        zhSource = getString(16) ?: ""
    )

    fun close() {
        db?.close()
        db = null
    }

    companion object {
        const val DB_NAME = "ptcg_cards.db"
        const val EXPECTED_DB_VERSION_INT = 6
        private const val CARD_COLUMNS =
            "card_id, set_id, ptcgl_code, local_id, local_id_norm, " +
                "name_en, name_zh, category, hp, types, " +
                "abilities_en, attacks_en, effect_en, " +
                "abilities_zh, attacks_zh, effect_zh, zh_source"
    }
}
