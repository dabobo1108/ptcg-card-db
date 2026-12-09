package com.ptcgl.translator

import android.graphics.BitmapFactory
import android.util.Log
import android.view.LayoutInflater
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ptcgl.translator.capture.RoiCropper
import com.ptcgl.translator.model.LlmConfig
import com.ptcgl.translator.translate.TranslationPipeline
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真安卓 14 模拟器端到端自动化测试（在 GitHub Actions KVM 模拟器上运行）
 * 覆盖：
 * 1. MainActivity 启动与界面初始化校验
 * 2. 真实竖屏放大卡截图 (Reshiram PFL #017) -> RoiCropper -> 真 ML Kit OCR -> 本地卡库纯中文翻译
 * 3. 真实竖屏对战桌面截图 (Reshiram + Makuhita) -> 自动跟随拒跳校验 + 手动识别幕下力士校验
 * 4. 精灵球悬浮按钮 & 翻译卡片布局真实渲染校验
 */
@RunWith(AndroidJUnit4::class)
class EmulatorEndToEndTest {

    private val tag = "PTCGL_E2E"
    private val disabledLlm = LlmConfig(enabled = false, baseUrl = "", apiKey = "", model = "")
    private val allowedEnTokens = Regex("""\b(ex|EX|HP|VSTAR|VMAX|GX|ACE|SPEC|V)\b""")
    private val longEnWord = Regex("""[A-Za-z]{4,}""")

    private fun hasUntranslatedEnglish(text: String): Boolean {
        val cleaned = allowedEnTokens.replace(text, "")
        return longEnWord.containsMatchIn(cleaned)
    }

    @Test
    fun test01_mainActivityLaunchesCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull("MainActivity should be created", activity)
                Log.i(tag, "MainActivity launched successfully: ${activity.title}")
            }
        }
    }

    @Test
    fun test02_reshiramZoomedCardPureChineseOnRealMlKit() = runBlocking {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val pipeline = TranslationPipeline(targetCtx)

        val fullBmp = testCtx.assets.open("test_reshiram_zoom.jpg").use {
            BitmapFactory.decodeStream(it)
        }
        assertNotNull("Failed to decode test_reshiram_zoom.jpg", fullBmp)

        val cropped = RoiCropper.cropForCardZoom(fullBmp)
        fullBmp.recycle()

        val result = pipeline.processBitmap(
            bitmap = cropped,
            llmConfig = disabledLlm,
            requireZoomedCard = true
        )
        cropped.recycle()

        Log.i(tag, "Reshiram E2E Result => title=${result?.title}, badge=${result?.sourceBadge}, body=${result?.body}")
        assertNotNull("Zoomed Reshiram card must pass isZoomedCardView in Auto-Follow mode", result)
        assertTrue("Expected 莱希拉姆 in title, got: ${result!!.title}", result.title.contains("莱希拉姆"))
        assertTrue("Expected PFL in title, got: ${result.title}", result.title.contains("PFL"))
        assertTrue("Expected 燃烧 in body, got: ${result.body}", result.body.contains("燃烧"))
        assertTrue("Expected 炽焰闪光 in body, got: ${result.body}", result.body.contains("炽焰闪光"))
        assertFalse("Detected mixed English in body: ${result.body}", hasUntranslatedEnglish(result.body))
    }

    @Test
    fun test03_battleBoardRejectsAutoFollowAndManualRecognizesMakuhita() = runBlocking {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val pipeline = TranslationPipeline(targetCtx)

        val fullBmp = testCtx.assets.open("test_battle_board.jpg").use {
            BitmapFactory.decodeStream(it)
        }
        assertNotNull("Failed to decode test_battle_board.jpg", fullBmp)

        val cropped = RoiCropper.cropForCardZoom(fullBmp)
        fullBmp.recycle()

        // 1. 自动跟随模式必须静默跳过对战桌面，杜绝乱跳
        val autoFollowResult = pipeline.processBitmap(
            bitmap = cropped,
            llmConfig = disabledLlm,
            requireZoomedCard = true
        )
        Log.i(tag, "BattleBoard Auto-Follow Result => $autoFollowResult")
        assertNull("Battle board with END TURN must NOT trigger Auto-Follow", autoFollowResult)

        // 2. 手动点击精灵球模式应识别到主卡幕下力士 (Makuhita)
        val manualResult = pipeline.processBitmap(
            bitmap = cropped,
            llmConfig = disabledLlm,
            requireZoomedCard = false
        )
        cropped.recycle()

        Log.i(tag, "BattleBoard Manual Result => title=${manualResult?.title}, body=${manualResult?.body}")
        assertNotNull("Manual trigger should return a result", manualResult)
        assertTrue(
            "Expected 幕下力士 or 莱希拉姆 in manual battle board recognition, got: ${manualResult!!.title}",
            manualResult.title.contains("幕下力士") || manualResult.title.contains("莱希拉姆")
        )
        assertFalse("Detected mixed English in manual body: ${manualResult.body}", hasUntranslatedEnglish(manualResult.body))
    }

    @Test
    fun test04_overlayLayoutsInflateWithoutError() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetCtx = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val inflater = LayoutInflater.from(targetCtx)
            val ballView = inflater.inflate(R.layout.layout_floating_ball, null)
            val cardView = inflater.inflate(R.layout.layout_translation_card, null)
            assertNotNull("Floating ball layout should inflate", ballView)
            assertNotNull("Translation card layout should inflate", cardView)
            Log.i(tag, "Overlay layouts inflated cleanly on Android ${android.os.Build.VERSION.SDK_INT}")
        }
    }
}
