package com.ptcgl.translator.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ptcgl.translator.model.CardRecord
import com.ptcgl.translator.translate.CardDatabaseHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 游戏内悬浮“中文反查英文卡名”小窗（组卡神器）
 * 无需切出 Pokémon TCG Live 组卡界面：输入中文（如“仲夏宝芬”“喷火龙”），
 * 秒查本地卡库并一键复制官方英文卡名到剪贴板，直接粘贴进游戏搜索框。
 */
class QuickSearchOverlay(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dbHelper: CardDatabaseHelper,
    private val onDismissed: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: View? = null

    fun show() {
        if (rootView != null) return

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#EE111827"))
            cornerRadius = 28f
            setStroke(2, Color.parseColor("#60A5FA"))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(28, 24, 28, 24)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "中文反查英文卡名（点击条目一键复制）"
            setTextColor(Color.WHITE)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = Button(context).apply {
            text = "关闭"
            setOnClickListener { dismiss() }
        }
        header.addView(title)
        header.addView(btnClose)
        root.addView(header)

        val etQuery = EditText(context).apply {
            hint = "输入中文或英文关键词，如：宝芬、喷火龙、奇树"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            textSize = 14f
            setSingleLine(true)
        }
        root.addView(etQuery)

        val resultContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                420
            )
            addView(resultContainer)
        }
        root.addView(scroll)

        etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q.isEmpty()) {
                    resultContainer.removeAllViews()
                    return
                }
                scope.launch {
                    val matches = withContext(Dispatchers.IO) {
                        dbHelper.searchByChineseOrEnglish(q, 20)
                    }
                    renderResults(resultContainer, matches)
                }
            }
        })

        val widthPx = (context.resources.displayMetrics.widthPixels * 0.68f)
            .toInt()
            .coerceIn(640, 1200)

        // 注意：此处不加 FLAG_NOT_FOCUSABLE，确保可以正常唤起软键盘输入中文
        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 70
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        windowManager.addView(root, params)
        rootView = root
    }

    private fun renderResults(container: LinearLayout, items: List<CardRecord>) {
        container.removeAllViews()
        if (items.isEmpty()) {
            container.addView(
                TextView(context).apply {
                    text = "未找到匹配卡牌"
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(8, 16, 8, 16)
                }
            )
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        for (card in items) {
            val row = TextView(context).apply {
                text = "${card.nameZh ?: card.nameEn}  →  ${card.nameEn}  (${card.ptcglCode} #${card.localId})"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 13f
                setPadding(12, 16, 12, 16)
                setOnClickListener {
                    cm.setPrimaryClip(ClipData.newPlainText("PTCG Card", card.nameEn))
                    Toast.makeText(context, "已复制英文卡名：${card.nameEn}", Toast.LENGTH_SHORT).show()
                    dismiss()
                }
            }
            container.addView(row)
        }
    }

    fun dismiss() {
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        onDismissed()
    }
}
