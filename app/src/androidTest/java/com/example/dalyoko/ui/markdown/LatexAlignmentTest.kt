package com.example.dalyoko.ui.markdown

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.ui.theme.DalyokoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LatexAlignmentTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun inlineFractionBaselineMatchesTextLayoutWithin3Px() {
        val formula = "\\frac{a}{b}"
        var size: MathContentSize? = null
        val showMarkdown = mutableStateOf(false)
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                if (showMarkdown.value) {
                    MarkdownText("正文 \$$formula\$ 对齐")
                } else {
                    LatexFormula(formula, displayMode = false, onSize = { size = it })
                }
            }
        }

        composeRule.waitUntil(8_000) { size != null }
        val measured = size!!
        assertTrue(measured.baselineDp > 0)
        assertTrue(measured.baselineDp < measured.heightDp)

        composeRule.runOnUiThread { showMarkdown.value = true }
        awaitDescription("数学公式：$formula")
        composeRule.waitForIdle()

        val textNode = composeRule.onNodeWithText("正文", substring = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        textNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val textBaseline = textNode.boundsInRoot.top + layouts.single().multiParagraph.getLineBaseline(0)
        val formulaTop = composeRule.onNodeWithContentDescription(
            "数学公式：$formula",
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot.top
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        val formulaBaseline = formulaTop + measured.baselineDp * density
        assertEquals(textBaseline, formulaBaseline, 3f)
    }

    @Test
    fun commonInlineFormulasRenderWithSurroundingText() {
        val formulas = listOf("x^2", "x_1", "\\frac{a}{b}", "\\sqrt{x}+1")
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                MarkdownText(
                    "中文基线 \$${formulas[0]}\$ 与 English \$${formulas[1]}\$ 对齐。\n\n" +
                        "行内分式 \$${formulas[2]}\$、根式 \$${formulas[3]}\$ 与正文对齐。",
                )
            }
        }

        formulas.forEach { awaitDescription("数学公式：$it") }
        composeRule.onNodeWithText("中文基线", substring = true).assertIsDisplayed()
    }

    @Test
    fun malformedFormulaFallsBackToOriginalLatex() {
        val formula = "\\frac{"
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                LatexFormula(formula, displayMode = true)
            }
        }

        composeRule.waitUntil(8_000) {
            composeRule.onAllNodesWithText(formula).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(formula).assertIsDisplayed()
    }

    @Test
    fun displayFractionMeasuresNaturalWidthAndTallMatrixIsNotClipped() {
        val short = "\\frac{a}{b}"
        val tall = "\\begin{matrix}" + List(20) { "x" }.joinToString("\\\\") + "\\end{matrix}"
        val showTall = mutableStateOf(false)
        val sizes = java.util.concurrent.ConcurrentHashMap<String, MathContentSize>()
        composeRule.setContent {
            val formula = if (showTall.value) tall else short
            LatexFormula(formula, displayMode = true, onSize = { sizes[formula] = it })
        }
        composeRule.waitUntil(8_000) { sizes.containsKey(short) }
        assertTrue(sizes.getValue(short).widthDp in 5..100)
        composeRule.runOnUiThread { showTall.value = true }
        composeRule.waitUntil(8_000) { sizes.containsKey(tall) }
        composeRule.waitForIdle()
        val expected = sizes.getValue(tall).heightDp
        assertTrue(expected > 360)
        val bounds = composeRule.onNodeWithContentDescription("数学公式：$tall", useUnmergedTree = true)
            .fetchSemanticsNode().size
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        assertEquals(expected.toFloat(), bounds.height / density, 1f)
    }

    private fun awaitDescription(description: String) {
        composeRule.waitUntil(8_000) {
            composeRule.onAllNodesWithContentDescription(description, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(description, useUnmergedTree = true).assertIsDisplayed()
    }
}
