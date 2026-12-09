package com.ptcgl.translator

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.ptcgl.translator.capture.ScreenCaptureService
import com.ptcgl.translator.translate.CardDatabaseHelper
import com.ptcgl.translator.translate.CardDbUpdater
import com.ptcgl.translator.translate.DeckListParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var switchRoi: Switch
    private lateinit var switchLlm: Switch
    private lateinit var etBaseUrl: EditText
    private lateinit var etModel: EditText
    private lateinit var etApiKey: EditText
    private lateinit var tvDbStats: TextView
    private lateinit var etDbUrl: EditText
    private lateinit var btnUpdateDbOnline: Button

    private lateinit var etReverseQuery: EditText
    private lateinit var tvReverseResult: TextView
    private lateinit var tvDeckResult: TextView

    private lateinit var dbHelper: CardDatabaseHelper
    private lateinit var dbUpdater: CardDbUpdater

    private var lastMatchedEnglishName: String? = null
    private var lastTranslatedDeck: String? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveSettings()
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "精灵球已启动（轻点查卡，长按调框）", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "未获得录屏授权，无法截取卡牌画面", Toast.LENGTH_SHORT).show()
        }
    }

    private val importDbLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            Toast.makeText(this@MainActivity, "正在校验并导入卡库...", Toast.LENGTH_SHORT).show()
            val res = dbUpdater.importFromUri(uri, dbHelper)
            res.onSuccess { stats ->
                notifyServiceReloadDb()
                renderDbStats(stats.dbVersion, stats.totalCards, stats.matchedZhCards, stats.cachedTranslations)
                Toast.makeText(this@MainActivity, "卡库导入成功，共 ${stats.matchedZhCards} 张简中卡", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        dbHelper = CardDatabaseHelper(this)
        dbUpdater = CardDbUpdater(this)

        switchRoi = findViewById(R.id.switch_roi_mode)
        switchLlm = findViewById(R.id.switch_llm_fallback)
        etBaseUrl = findViewById(R.id.et_llm_base_url)
        etModel = findViewById(R.id.et_llm_model)
        etApiKey = findViewById(R.id.et_llm_api_key)
        tvDbStats = findViewById(R.id.tv_db_stats)
        etDbUrl = findViewById(R.id.et_db_update_url)
        btnUpdateDbOnline = findViewById(R.id.btn_update_db_online)
        etReverseQuery = findViewById(R.id.et_reverse_query)
        tvReverseResult = findViewById(R.id.tv_reverse_result)
        tvDeckResult = findViewById(R.id.tv_deck_result)

        loadSettings()
        refreshDbStats()

        findViewById<Button>(R.id.btn_start_service).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
                return@setOnClickListener
            }
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mgr.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        }

        findViewById<Button>(R.id.btn_stop_service).setOnClickListener {
            startService(
                Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_STOP
                }
            )
            Toast.makeText(this, "悬浮翻译服务已停止", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_reverse_search).setOnClickListener {
            val q = etReverseQuery.text.toString().trim()
            if (q.isEmpty()) return@setOnClickListener
            uiScope.launch {
                val items = withContext(Dispatchers.IO) { dbHelper.searchByChineseOrEnglish(q, 8) }
                if (items.isEmpty()) {
                    lastMatchedEnglishName = null
                    tvReverseResult.text = "未找到「$q」相关卡牌"
                } else {
                    lastMatchedEnglishName = items.first().nameEn
                    tvReverseResult.text = items.joinToString("\n") {
                        "${it.nameZh ?: it.nameEn} → ${it.nameEn} (${it.ptcglCode} #${it.localId})"
                    }
                }
            }
        }

        findViewById<Button>(R.id.btn_copy_reverse).setOnClickListener {
            val name = lastMatchedEnglishName
            if (name.isNullOrBlank()) {
                Toast.makeText(this, "请先搜索卡牌", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyToClipboard("PTCG Card", name)
            Toast.makeText(this, "已复制英文卡名：$name", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_parse_deck).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clipText.isBlank()) {
                Toast.makeText(this, "剪贴板为空，请先在游戏内复制卡组代码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            uiScope.launch {
                val translated = withContext(Dispatchers.IO) {
                    DeckListParser.translateDeckList(clipText, dbHelper)
                }
                lastTranslatedDeck = translated
                tvDeckResult.text = translated
            }
        }

        findViewById<Button>(R.id.btn_copy_deck).setOnClickListener {
            val deck = lastTranslatedDeck
            if (deck.isNullOrBlank()) {
                Toast.makeText(this, "请先解析剪贴板卡组", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyToClipboard("PTCG Deck CN", deck)
            Toast.makeText(this, "已复制中文卡表到剪贴板", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_save_config).setOnClickListener {
            saveSettings()
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        }

        btnUpdateDbOnline.setOnClickListener {
            saveSettings()
            val url = etDbUrl.text.toString().trim().ifBlank { DEFAULT_DB_UPDATE_URL }
            btnUpdateDbOnline.isEnabled = false
            btnUpdateDbOnline.text = "正在下载校验..."
            uiScope.launch {
                val res = dbUpdater.downloadAndApply(url, dbHelper)
                btnUpdateDbOnline.isEnabled = true
                btnUpdateDbOnline.text = "一键在线更新卡库"
                res.onSuccess { stats ->
                    notifyServiceReloadDb()
                    renderDbStats(stats.dbVersion, stats.totalCards, stats.matchedZhCards, stats.cachedTranslations)
                    Toast.makeText(this@MainActivity, "在线更新成功！当前简中卡 ${stats.matchedZhCards} 张", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "更新失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<Button>(R.id.btn_import_db_local).setOnClickListener {
            importDbLauncher.launch(arrayOf("application/octet-stream", "*/*"))
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun refreshDbStats() {
        uiScope.launch {
            val stats = withContext(Dispatchers.IO) { dbHelper.getDbStats() }
            renderDbStats(stats.dbVersion, stats.totalCards, stats.matchedZhCards, stats.cachedTranslations)
        }
    }

    private fun renderDbStats(ver: String, total: Int, zh: Int, cached: Int) {
        tvDbStats.text = "当前卡库 v$ver · 英文索引 $total 张 · 中文卡面 $zh 张 · 已缓存译文 $cached 条"
    }

    private fun notifyServiceReloadDb() {
        runCatching {
            startService(
                Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_RELOAD_DB
                }
            )
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(ScreenCaptureService.PREFS_NAME, Context.MODE_PRIVATE)
        switchRoi.isChecked = prefs.getBoolean(ScreenCaptureService.KEY_USE_ROI, true)
        switchLlm.isChecked = prefs.getBoolean(ScreenCaptureService.KEY_LLM_ENABLED, false)
        etBaseUrl.setText(prefs.getString(ScreenCaptureService.KEY_LLM_BASE_URL, "https://api.deepseek.com/v1"))
        etModel.setText(prefs.getString(ScreenCaptureService.KEY_LLM_MODEL, "deepseek-chat"))
        etApiKey.setText(prefs.getString(ScreenCaptureService.KEY_LLM_API_KEY, ""))
        val savedUrl = prefs.getString(ScreenCaptureService.KEY_DB_UPDATE_URL, "")
        etDbUrl.setText(if (savedUrl.isNullOrBlank()) DEFAULT_DB_UPDATE_URL else savedUrl)
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(ScreenCaptureService.PREFS_NAME, Context.MODE_PRIVATE)
        val urlToSave = etDbUrl.text.toString().trim().ifBlank { DEFAULT_DB_UPDATE_URL }
        prefs.edit()
            .putBoolean(ScreenCaptureService.KEY_USE_ROI, switchRoi.isChecked)
            .putBoolean(ScreenCaptureService.KEY_LLM_ENABLED, switchLlm.isChecked)
            .putString(ScreenCaptureService.KEY_LLM_BASE_URL, etBaseUrl.text.toString().trim())
            .putString(ScreenCaptureService.KEY_LLM_MODEL, etModel.text.toString().trim())
            .putString(ScreenCaptureService.KEY_LLM_API_KEY, etApiKey.text.toString().trim())
            .putString(ScreenCaptureService.KEY_DB_UPDATE_URL, urlToSave)
            .apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
        dbHelper.close()
    }

    companion object {
        const val DEFAULT_DB_UPDATE_URL =
            "https://github.com/dabobo1108/ptcg-card-db/releases/download/latest-db/ptcg_cards.db"
    }
}
