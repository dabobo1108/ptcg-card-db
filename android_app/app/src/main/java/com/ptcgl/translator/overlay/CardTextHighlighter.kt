package com.ptcgl.translator.overlay

import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

/**
 * PTCG 关键机制与属性彩色高亮渲染器
 * 让玩家在排位赛倒计时压力下，扫一眼就能锁定特性、能量属性、伤害数值与致命机制词。
 */
object CardTextHighlighter {

    private val abilityRegex = Regex("""【特性】[^：\n]*：?""")
    private val damageRegex = Regex("""\(\d+[+\-×x]?\)""")
    private val dangerRegex = Regex(
        """(昏厥|丢弃|放逐区|不可使用|不能攻击|无法使用|无法撤退|特殊状态|中毒|灼伤|麻痹|睡眠|混乱|奖赏卡|伤害指示物)"""
    )
    private val zoneRegex = Regex(
        """(战斗场|战斗宝可梦|备战区|备战宝可梦|弃牌区|牌库|手牌|互换|撤退|进化|重洗牌库|抽\d+张卡?)"""
    )

    private val energyColorMap = mapOf(
        "[草]" to Color.parseColor("#4ADE80"),
        "[火]" to Color.parseColor("#FB923C"),
        "[水]" to Color.parseColor("#38BDF8"),
        "[雷]" to Color.parseColor("#FACC15"),
        "[超]" to Color.parseColor("#C084FC"),
        "[斗]" to Color.parseColor("#F97316"),
        "[恶]" to Color.parseColor("#94A3B8"),
        "[钢]" to Color.parseColor("#CBD5E1"),
        "[龙]" to Color.parseColor("#FBBF24"),
        "[无]" to Color.parseColor("#E2E8F0")
    )

    fun format(text: String): CharSequence {
        val sb = SpannableStringBuilder(text)

        // 1. 特性标题：金色加粗
        applyRegexStyle(sb, abilityRegex, Color.parseColor("#FBBF24"), bold = true)

        // 2. 伤害数值：亮琥珀黄加粗
        applyRegexStyle(sb, damageRegex, Color.parseColor("#FDE047"), bold = true)

        // 3. 致命/关键机制词：珊瑚红加粗
        applyRegexStyle(sb, dangerRegex, Color.parseColor("#FB7185"), bold = true)

        // 4. 场地与核心动作词：天蓝色
        applyRegexStyle(sb, zoneRegex, Color.parseColor("#60A5FA"), bold = false)

        // 5. 能量属性标签：对应属性色加粗
        for ((token, color) in energyColorMap) {
            var idx = text.indexOf(token)
            while (idx >= 0) {
                sb.setSpan(
                    ForegroundColorSpan(color),
                    idx,
                    idx + token.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    StyleSpan(Typeface.BOLD),
                    idx,
                    idx + token.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                idx = text.indexOf(token, idx + token.length)
            }
        }

        return sb
    }

    private fun applyRegexStyle(
        sb: SpannableStringBuilder,
        regex: Regex,
        color: Int,
        bold: Boolean
    ) {
        val source = sb.toString()
        for (m in regex.findAll(source)) {
            sb.setSpan(
                ForegroundColorSpan(color),
                m.range.first,
                m.range.last + 1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (bold) {
                sb.setSpan(
                    StyleSpan(Typeface.BOLD),
                    m.range.first,
                    m.range.last + 1,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }
}
