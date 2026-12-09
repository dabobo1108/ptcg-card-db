package com.ptcgl.translator.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import com.ptcgl.translator.R
import com.ptcgl.translator.model.TranslationResult
import kotlin.math.abs

class FloatingOverlayManager(
    private val context: Context,
    private val onTriggerCapture: () -> Unit,
    private val onOpenRoiEditor: () -> Unit,
    private val onOpenQuickSearch: () -> Unit,
    private val onAutoFollowChanged: (enabled: Boolean) -> Unit,
    private val onCardExplicitlyClosed: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null

    private var cardView: View? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var isCardTouchThrough = false
    private var isAutoFollowEnabled = true
    private var lastCardShownAtMs = 0L

    private val history = ArrayDeque<TranslationResult>()
    private var historyCursor = 0

    private val dimBallRunnable = Runnable {
        ballView?.animate()?.alpha(0.55f)?.setDuration(250)?.start()
    }

    fun isAutoFollowOn(): Boolean = isAutoFollowEnabled

    fun isCardVisible(): Boolean = cardView?.visibility == View.VISIBLE

    fun setPokeballActiveState(active: Boolean) {
        val iv = ballView?.findViewById<ImageView>(R.id.iv_pokeball) ?: return
        iv.setImageResource(
            if (active) R.drawable.ic_pokeball_fab_active else R.drawable.ic_pokeball_fab
        )
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun showFloatingBall() {
        if (ballView != null) return
        val view = LayoutInflater.from(context).inflate(R.layout.layout_floating_ball, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 18
            y = 240
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                onOpenRoiEditor()
            }
        }

        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(dimBallRunnable)
                    v.alpha = 1.0f
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 14 || abs(dy) > 14) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        params.x = startX + dx
                        params.y = startY + dy
                        windowManager.updateViewLayout(v, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && event.action == MotionEvent.ACTION_UP) {
                        onTriggerCapture()
                    } else if (moved) {
                        snapBallToEdge(v, params)
                    }
                    scheduleBallDim()
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
        ballView = view
        ballParams = params
        scheduleBallDim()
    }

    private fun snapBallToEdge(view: View, params: WindowManager.LayoutParams) {
        val screenW = context.resources.displayMetrics.widthPixels
        val ballW = view.width.coerceAtLeast(160)
        params.x = if (params.x + ballW / 2 < screenW / 2) 12 else (screenW - ballW - 12).coerceAtLeast(12)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun scheduleBallDim() {
        mainHandler.removeCallbacks(dimBallRunnable)
        mainHandler.postDelayed(dimBallRunnable, 3000L)
    }

    private fun computeCardWidthPx(): Int {
        val dm = context.resources.displayMetrics
        val isPortrait = dm.heightPixels >= dm.widthPixels
        return if (isPortrait) {
            (dm.widthPixels * 0.78f).toInt().coerceIn(680, 1080)
        } else {
            (dm.widthPixels * 0.44f).toInt().coerceIn(560, 1000)
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun showTranslationCard(result: TranslationResult, recordInHistory: Boolean = true) {
        lastCardShownAtMs = System.currentTimeMillis()
        if (recordInHistory && result.sourceBadge != "提示") {
            if (history.isEmpty() || history.first().title != result.title) {
                history.addFirst(result)
                while (history.size > 10) history.removeLast()
            }
            historyCursor = 0
        }

        if (cardView == null) {
            val view = LayoutInflater.from(context).inflate(R.layout.layout_translation_card, null)
            val dm = context.resources.displayMetrics
            val widthPx = computeCardWidthPx()
            val params = WindowManager.LayoutParams(
                widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                buildCardFlags(touchThrough = false),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = ((dm.widthPixels - widthPx) / 2).coerceAtLeast(16)
                y = 64
            }

            view.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE &&
                    !isCardTouchThrough &&
                    System.currentTimeMillis() - lastCardShownAtMs > 300L
                ) {
                    hideTranslationCard()
                    true
                } else {
                    false
                }
            }

            val dragTitle = view.findViewById<View>(R.id.tv_card_title)
            var dragDownX = 0f
            var dragDownY = 0f
            var dragStartX = 0
            var dragStartY = 0
            dragTitle.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        dragDownX = event.rawX
                        dragDownY = event.rawY
                        dragStartX = params.x
                        dragStartY = params.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = (dragStartX + (event.rawX - dragDownX).toInt()).coerceAtLeast(0)
                        params.y = (dragStartY + (event.rawY - dragDownY).toInt()).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(view, params) }
                        true
                    }
                    else -> false
                }
            }

            val btnAuto = view.findViewById<TextView>(R.id.btn_auto_follow)
            btnAuto.setOnClickListener {
                isAutoFollowEnabled = !isAutoFollowEnabled
                updateAutoFollowButtonUi(btnAuto)
                onAutoFollowChanged(isAutoFollowEnabled)
            }
            updateAutoFollowButtonUi(btnAuto)

            view.findViewById<View>(R.id.btn_close_card).setOnClickListener {
                hideTranslationCard()
                onCardExplicitlyClosed()
            }
            view.findViewById<View>(R.id.btn_search_card).setOnClickListener {
                hideTranslationCard()
                onOpenQuickSearch()
            }
            view.findViewById<View>(R.id.btn_roi_edit).setOnClickListener {
                hideTranslationCard()
                onOpenRoiEditor()
            }
            view.findViewById<TextView>(R.id.btn_history_card).setOnClickListener {
                if (history.size > 1) {
                    historyCursor = (historyCursor + 1) % history.size
                    val item = history[historyCursor]
                    renderCardContent(item, "(${historyCursor + 1}/${history.size})")
                }
            }
            view.findViewById<TextView>(R.id.btn_lock_card).setOnClickListener { btn ->
                isCardTouchThrough = !isCardTouchThrough
                (btn as TextView).text = if (isCardTouchThrough) "已穿透" else "穿透"
                params.flags = buildCardFlags(isCardTouchThrough)
                windowManager.updateViewLayout(view, params)
            }

            windowManager.addView(view, params)
            cardView = view
            cardParams = params
        } else {
            cardParams?.let { p ->
                val newW = computeCardWidthPx()
                if (p.width != newW) {
                    p.width = newW
                    runCatching { windowManager.updateViewLayout(cardView, p) }
                }
            }
        }

        val suffix = if (history.size > 1) "(1/${history.size})" else ""
        renderCardContent(result, suffix)
    }

    private fun updateAutoFollowButtonUi(btn: TextView) {
        if (isAutoFollowEnabled) {
            btn.text = "自动开"
            btn.setTextColor(Color.parseColor("#38BDF8"))
        } else {
            btn.text = "自动关"
            btn.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    private fun renderCardContent(result: TranslationResult, historySuffix: String) {
        cardView?.let { v ->
            v.visibility = View.VISIBLE
            v.findViewById<TextView>(R.id.tv_card_title).text = result.title
            v.findViewById<TextView>(R.id.tv_source_badge).text =
                "${result.sourceBadge} · ${result.latencyMs}ms · 点外部收起"
            v.findViewById<TextView>(R.id.tv_card_body).text = CardTextHighlighter.format(result.body)
            val histBtn = v.findViewById<TextView>(R.id.btn_history_card)
            histBtn.text = if (historySuffix.isEmpty()) "历史" else "历史$historySuffix"
        }
    }

    fun hideTranslationCard() {
        cardView?.visibility = View.GONE
    }

    fun setOverlayVisible(visible: Boolean) {
        val state = if (visible) View.VISIBLE else View.INVISIBLE
        ballView?.visibility = state
        if (!visible) {
            cardView?.visibility = View.INVISIBLE
        }
    }

    private fun buildCardFlags(touchThrough: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (touchThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    fun destroy() {
        mainHandler.removeCallbacksAndMessages(null)
        ballView?.let { runCatching { windowManager.removeView(it) } }
        cardView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
        cardView = null
    }
}
